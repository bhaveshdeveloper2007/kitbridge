import AppKit
import SwiftUI
import Combine
import Contacts
import ImageIO
import UniformTypeIdentifiers
import CryptoKit
import Network
import UserNotifications
import Security
import LocalAuthentication
import Darwin

// Wire format (same as the phone): u32 big-endian length, then nonce(12) + AES-256-GCM ciphertext + tag(16).
let maxFrame = 32 * 1024 * 1024
let dir: URL = {
    let support = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support")
    let new = support.appendingPathComponent("Kitbridge"), old = support.appendingPathComponent("PhoneBridge")
    // Renamed from PhoneBridge: carry the pairing key and alert memory over, so nothing needs re-pairing.
    if !FileManager.default.fileExists(atPath: new.path), FileManager.default.fileExists(atPath: old.path) {
        try? FileManager.default.moveItem(at: old, to: new)
    }
    return new
}()
let keyFile = dir.appendingPathComponent("key.hex")

func loadKeyHex() -> String {
    // Prefer the permission-restricted recovery copy. Some macOS keychain ACLs can block a
    // background LaunchAgent while prompting for access, before the phone listener starts.
    if let recovery = try? String(contentsOf: keyFile, encoding: .utf8),
       recovery.range(of: #"^[0-9a-f]{64}$"#, options: .regularExpression) != nil {
        return recovery
    }
    let keychainContext = LAContext()
    keychainContext.interactionNotAllowed = true
    let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                kSecAttrService as String: "dev.harshkit.kitbridge.pairing",
                                kSecAttrAccount as String: "shared-key",
                                kSecReturnData as String: true,
                                kSecMatchLimit as String: kSecMatchLimitOne,
                                kSecUseAuthenticationContext as String: keychainContext]
    var result: CFTypeRef?
    let keychainStatus = SecItemCopyMatching(query as CFDictionary, &result)
    if keychainStatus == errSecSuccess,
       let data = result as? Data, let value = String(data: data, encoding: .utf8),
       value.range(of: #"^[0-9a-f]{64}$"#, options: .regularExpression) != nil { return value }

    // Import an existing installation's key before retiring the old private file.
    guard keychainStatus == errSecItemNotFound else {
        log("pairing key unavailable: macOS Keychain denied non-interactive access and no recovery key exists")
        let value = SymmetricKey(size: .bits256).withUnsafeBytes { $0.map { String(format: "%02x", $0) }.joined() }
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? Data(value.utf8).write(to: keyFile, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: keyFile.path)
        return value
    }
    let hex = SymmetricKey(size: .bits256).withUnsafeBytes { $0.map { String(format: "%02x", $0) }.joined() }
    if !saveKeyHexToKeychain(hex) {
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        FileManager.default.createFile(atPath: keyFile.path, contents: Data(hex.utf8), attributes: [.posixPermissions: 0o600])
    }
    return hex
}

@discardableResult
func saveKeyHexToKeychain(_ value: String) -> Bool {
    let item: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                               kSecAttrService as String: "dev.harshkit.kitbridge.pairing",
                               kSecAttrAccount as String: "shared-key",
                               kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
                               kSecValueData as String: Data(value.utf8)]
    let status = SecItemAdd(item as CFDictionary, nil)
    return status == errSecSuccess
}

/// Apple's login framework is private and may change. Check both entry points and the
/// system's lock-enabled setting every time instead of claiming a lock succeeded blindly.
private let loginFramework = dlopen("/System/Library/PrivateFrameworks/login.framework/Versions/A/login", RTLD_LAZY | RTLD_LOCAL)
func requestImmediateMacLock() -> (Bool, String) {
    guard let loginFramework,
          let enabledSymbol = dlsym(loginFramework, "SACScreenLockEnabled"),
          let lockSymbol = dlsym(loginFramework, "SACLockScreenImmediate") else {
        return (false, "This macOS version does not expose the screen-lock service")
    }
    typealias Enabled = @convention(c) () -> UInt8
    typealias Lock = @convention(c) () -> Int32
    guard unsafeBitCast(enabledSymbol, to: Enabled.self)() != 0 else {
        return (false, "Turn on a password for the Mac Lock Screen before using remote lock")
    }
    let result = unsafeBitCast(lockSymbol, to: Lock.self)()
    guard result == 0 else { return (false, "macOS rejected the lock request (\(result))") }
    return (true, "Lock requested")
}

// A notification is treated as an OTP only if it also mentions a code-ish word.
let otpHint = try! NSRegularExpression(pattern: "otp|code|verif|password|passcode|pin|one.?time|2fa|login|sign.?in|कोड", options: .caseInsensitive)
let otpCode = try! NSRegularExpression(pattern: "(?<![\\d₹$])(?<!\\d[.,])(\\d{3}[- ]?\\d{3}|\\d{4,8})(?!\\d|[.,]\\d)")

/// Any image (HEIC/JPEG/PNG/TIFF, HDR or not) → an upright, standard-range PNG that keeps its colour profile.
/// HDR photos (e.g. Samsung/iPhone HEIC with a gain map) otherwise become 16-bit PQ images that most apps show washed out.
func sdrPNG(_ d: Data) -> Data? {
    guard let src = CGImageSourceCreateWithData(d as CFData, nil),
          let p = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any] else { return nil }
    let w = p[kCGImagePropertyPixelWidth] as? Int ?? 0, h = p[kCGImagePropertyPixelHeight] as? Int ?? 0
    // A tiny file can claim gigantic dimensions; refuse before decoding anything (64 MP / 16k px covers any phone photo).
    guard w > 0, h > 0, w * h <= 64_000_000, max(w, h) <= 16_384 else { return nil }
    let side = max(w, h)
    let opts: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                 kCGImageSourceCreateThumbnailWithTransform: true, // apply EXIF rotation
                                 kCGImageSourceThumbnailMaxPixelSize: side]        // full size, no downscale
    guard side > 0, let img = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) else { return nil }
    let out = NSMutableData()
    guard let dst = CGImageDestinationCreateWithData(out, UTType.png.identifier as CFString, 1, nil) else { return nil }
    CGImageDestinationAddImage(dst, img, nil)
    return CGImageDestinationFinalize(dst) ? out as Data : nil
}

/// Tiny diagnostic log at ~/Library/Logs/Kitbridge.log: events and app names only, never message text.
func log(_ msg: String) {
    let url = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Logs/Kitbridge.log")
    let line = Data("\(ISO8601DateFormatter().string(from: Date())) \(msg)\n".utf8)
    if let h = try? FileHandle(forWritingTo: url) { h.seekToEndOfFile(); h.write(line); try? h.close() }
    else { try? line.write(to: url) }
}

/// This Mac's Wi-Fi/Ethernet IPv4 address (en0, then en1), for the "Connect code" shown in the menu.
func localIPv4() -> String? {
    var head: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&head) == 0, let first = head else { return nil }
    defer { freeifaddrs(head) }
    var found = [String: String]()
    for p in sequence(first: first, next: { $0.pointee.ifa_next }) {
        guard let a = p.pointee.ifa_addr, a.pointee.sa_family == UInt8(AF_INET) else { continue }
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        getnameinfo(a, socklen_t(a.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST)
        found[String(cString: p.pointee.ifa_name)] = String(cString: host)
    }
    return found["en0"] ?? found["en1"]
}

func findCode(_ s: String) -> String? {
    let r = NSRange(s.startIndex..., in: s)
    guard otpHint.firstMatch(in: s, range: r) != nil, let m = otpCode.firstMatch(in: s, range: r),
          let g = Range(m.range(at: 1), in: s) else { return nil }
    return s[g].filter(\.isNumber)
}

/// One phone connection. Holds the per-connection session key and the two message counters.
final class Session {
    let c: NWConnection
    var key: SymmetricKey?
    var tx: UInt64 = 0, rx: UInt64 = 0
    var authed = false // true only after the first valid session frame: a replayed handshake never gets here
    init(_ c: NWConnection) { self.c = c }
}

let toMac: UInt8 = 1, toPhone: UInt8 = 2
func nonce(_ dir: UInt8, _ n: UInt64) -> Data { Data([dir, 0, 0, 0]) + withUnsafeBytes(of: n.bigEndian) { Data($0) } }

extension String { func ifEmpty(_ d: String) -> String { isEmpty ? d : self } }

// MARK: - iPhone-style call panel and device card

/// One live call as the phone describes it.
final class CallModel: ObservableObject {
    @Published var id = ""
    @Published var name = ""
    @Published var dialedNumber = ""
    @Published var callerNumber = ""
    @Published var app = ""
    @Published var state = "ringing"
    @Published var photo: NSImage? = nil
    @Published var can: [String] = []
    @Published var held = false
    @Published var advancedControls = false
    @Published var recording = false
    @Published var since: Date? = nil
    @Published var pending = ""
    @Published var audioStatus = ""
    @Published var audioLive = false
    @Published var audioLevel = 0.0
    @Published var macMicMuted = false
}

private struct PhoneContactRecord: Codable {
    var name: String
    var dial: String
    var photo: String? = nil
}

struct PhoneContactEntry: Identifiable {
    var key: String
    var name: String
    var dial: String
    var photo: NSImage?
    var id: String { key }
}

private struct ContactAvatar: View {
    let name: String
    let photo: NSImage?
    var size: CGFloat = 42

    private var initials: String {
        name.split(whereSeparator: \.isWhitespace).prefix(2).compactMap(\.first).map(String.init).joined().uppercased()
    }

    var body: some View {
        ZStack {
            Circle().fill(LinearGradient(colors: [.mint.opacity(0.84), .blue.opacity(0.72), .purple.opacity(0.75)], startPoint: .topLeading, endPoint: .bottomTrailing))
            if let photo {
                Image(nsImage: photo).resizable().scaledToFill().frame(width: size, height: size).clipShape(Circle())
            } else {
                Text(initials.isEmpty ? "?" : initials).font(.system(size: size * 0.34, weight: .bold, design: .rounded)).foregroundStyle(.white)
            }
        }
        .frame(width: size, height: size)
        .overlay(Circle().strokeBorder(.white.opacity(0.18), lineWidth: 1))
        .shadow(color: .mint.opacity(0.14), radius: 7, y: 3)
        .accessibilityLabel(name)
    }
}

private struct KitbridgeNotification: Identifiable, Codable {
    var id: String
    var app: String
    var title: String
    var text: String
    var receivedAt: Date
}

private struct RecentCallEntry: Identifiable, Codable {
    var id: String
    var name: String
    var number: String
    var direction: String
    var date: Date
}

private struct RecentCallGroup: Identifiable {
    var key: String
    var entries: [RecentCallEntry]
    var id: String { key }
    var latest: RecentCallEntry { entries[0] }
}

private struct PhoneContactPicker: View {
    let entries: [PhoneContactEntry]
    let onCall: (PhoneContactEntry) -> Void
    @State private var query = ""

    private var filtered: [PhoneContactEntry] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return entries }
        return entries.filter { $0.name.localizedCaseInsensitiveContains(q) || $0.dial.localizedCaseInsensitiveContains(q) }
    }

    var body: some View {
        VStack(spacing: 0) {
            Text("Call a Contact").font(.title2.weight(.semibold)).padding(.top, 18)
            TextField("Search saved contacts", text: $query)
                .textFieldStyle(.roundedBorder).padding(16)
            if filtered.isEmpty {
                ContentUnavailableView("No matching contacts", systemImage: "person.crop.circle.badge.questionmark")
            } else {
                List(filtered) { entry in
                    Button { onCall(entry) } label: {
                        HStack(spacing: 12) {
                            ContactAvatar(name: entry.name, photo: entry.photo, size: 42)
                            VStack(alignment: .leading, spacing: 3) {
                                Text(entry.name).font(.body.weight(.medium)).foregroundStyle(.primary)
                                Text(entry.dial).font(.subheadline).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Image(systemName: "phone.fill").foregroundStyle(.green)
                        }.padding(.vertical, 3)
                    }.buttonStyle(.plain)
                }.listStyle(.inset)
            }
        }
        .frame(minWidth: 400, minHeight: 480)
    }
}

/// Main, normal Mac app window for Kitbridge. The menu bar remains a quick-action surface.
private struct SignalLines: View {
    let connected: Bool
    @Environment(\.accessibilityReduceMotion) private var reduce
    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 30, paused: reduce || !connected)) { tick in
            Canvas { ctx, size in
                let phase = reduce || !connected ? 0 : tick.date.timeIntervalSinceReferenceDate * 1.4
                let w = size.width, y = size.height * 0.5
                let colors: [Color] = [.clear, .mint, .cyan, .indigo, .purple, .clear]
                let ink = GraphicsContext.Shading.linearGradient(Gradient(colors: colors), startPoint: .zero, endPoint: CGPoint(x: w, y: 0))
                for i in -12...12 {
                    let n = CGFloat(i)
                    let rise = CGFloat(sin(phase + Double(i) * 0.14)) * y
                    var line = Path()
                    line.move(to: CGPoint(x: 0, y: y))
                    line.addCurve(to: CGPoint(x: w, y: y),
                                  control1: CGPoint(x: w * 0.36, y: y + n * 4 + rise),
                                  control2: CGPoint(x: w * 0.64, y: y - n * 6 - rise))
                    ctx.opacity = (connected ? 0.82 : 0.32) - Double(abs(i)) * 0.025
                    ctx.stroke(line, with: ink, lineWidth: i == 0 ? 1.7 : 0.8)
                }
            }
        }.allowsHitTesting(false).accessibilityHidden(true)
    }
}

private struct KitbridgeDashboard: View {
    @ObservedObject var model: DashboardModel
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Namespace private var navigationSelection
    @State private var callSearch = ""
    @State private var callFilter = "All"
    @State private var selectedContactKey: String?
    @State private var hoveredSection: AppSection?
    let call: CallModel
    let onSync: () -> Void
    let onAudio: () -> Void
    let onRoute: (String) -> Void
    let onClipboard: () -> Void
    let onNumber: (String, Bool) -> Void
    let onContactCall: (PhoneContactEntry) -> Void
    let onCallAction: (String) -> Void
    let onClearNotifications: () -> Void
    let onClearRecents: () -> Void
    let onCallRecent: (String) -> Void
    let onTogglePhoneMic: () -> Void
    let onSetupWirelessCallAudio: () -> Void
    @State private var query = ""
    @State private var section: AppSection = .calls
    @State private var timeNow = Date()
    private let clock = Timer.publish(every: 1, on: .main, in: .common).autoconnect()
    @State private var dialDigits = ""
    @State private var dialPulse = false
    @State private var addingCall = false
    @State private var expandedRecentGroups: Set<String> = []

    private let keypad: [[(String, String)]] = [
        [("1", ""), ("2", "ABC"), ("3", "DEF")],
        [("4", "GHI"), ("5", "JKL"), ("6", "MNO")],
        [("7", "PQRS"), ("8", "TUV"), ("9", "WXYZ")],
        [("*", ""), ("0", "+"), ("#", "")]
    ]

    private var filteredContacts: [PhoneContactEntry] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let sorted = model.contacts.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        guard !q.isEmpty else { return sorted }
        return sorted.filter { $0.name.localizedCaseInsensitiveContains(q) || $0.dial.localizedCaseInsensitiveContains(q) }
    }

    private var groupedRecentCalls: [RecentCallGroup] {
        let groups = Dictionary(grouping: model.recentCalls) { entry -> String in
            let digits = entry.number.filter(\.isNumber)
            if !digits.isEmpty { return "number:\(digits)" }
            let name = entry.name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            return name.isEmpty || name == "unknown caller" ? "entry:\(entry.id)" : "name:\(name)"
        }
        return groups.map { key, entries in
            RecentCallGroup(key: key, entries: entries.sorted { $0.date > $1.date })
        }.sorted { $0.latest.date > $1.latest.date }
    }

    var body: some View {
        HStack(spacing: 0) {
            sidebar
            ZStack {
            Group {
                if !call.id.isEmpty && section == .calls {
                    activeCallScreen
                } else {
                    switch section {
                    case .calls: callsScreen
                    case .keypad: keypadScreen
                    case .contacts: contactsScreen
                    case .notifications: notificationsScreen
                    case .camera: cameraScreen
                    case .settings: settingsScreen
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .id(section)
            .transition(reduceMotion ? .identity : .opacity)
            }
            .clipped()
            .background(LinearGradient(colors: [Color(red: 0.075, green: 0.15, blue: 0.21), Color(red: 0.04, green: 0.061, blue: 0.12), Color(red: 0.11, green: 0.09, blue: 0.21)], startPoint: .topLeading, endPoint: .bottomTrailing))
        }
        .frame(minWidth: 780, minHeight: 600)
        .preferredColorScheme(.dark)
        // Keep navigation immediate: the glass surface should stay stable while
        // the content changes underneath it.
        .background(KeyboardInputHandler(isEnabled: section == .keypad, onKey: handleKeyboard).frame(width: 0, height: 0))
        .onReceive(NotificationCenter.default.publisher(for: Notification.Name("KitbridgeShowKeypad"))) { _ in addingCall = false; section = .keypad }
        .onReceive(NotificationCenter.default.publisher(for: Notification.Name("KitbridgeAddCall"))) { _ in addingCall = true; dialDigits = ""; section = .keypad }
    }

    private enum AppSection: String, CaseIterable {
        case calls = "Calls", keypad = "Keypad", contacts = "Contacts", notifications = "Notifications", camera = "Camera & Mic", settings = "Settings"
        var icon: String {
            switch self { case .calls: "phone"; case .keypad: "circle.grid.3x3"; case .contacts: "person"; case .notifications: "bell"; case .camera: "video"; case .settings: "gearshape" }
        }
    }

    private var sidebar: some View {
        VStack(alignment: .leading, spacing: 18) {
            HStack(spacing: 8) {
                Image(nsImage: NSApp.applicationIconImage).resizable().frame(width: 42, height: 42)
                Text("LumaLink").font(.system(size: 20, weight: .bold, design: .rounded))
            }.padding(.top, 18).padding(.horizontal, 18)
            HStack(spacing: 10) {
                Circle().fill(model.connected ? .mint : .orange).frame(width: 8, height: 8)
                VStack(alignment: .leading, spacing: 3) {
                    Text(model.phone.ifEmpty("Phone")).font(.subheadline.weight(.semibold)).lineLimit(1)
                    Text(model.connected ? "Connected · \(model.battery.map { "\($0)% battery" } ?? "Ready")" : "Not connected")
                        .font(.caption).foregroundStyle(.secondary).lineLimit(1)
                }
                Spacer(minLength: 0)
            }.padding(12).background(.black.opacity(0.18), in: RoundedRectangle(cornerRadius: 12)).padding(.horizontal, 10)
            VStack(spacing: 5) {
                ForEach(AppSection.allCases, id: \.self) { item in
                    Button {
                        if item == .keypad { dialDigits = "" }
                        withAnimation(reduceMotion ? nil : .spring(response: 0.34, dampingFraction: 0.88)) { section = item }
                    } label: {
                        HStack(spacing: 10) {
                            Label(item.rawValue, systemImage: item.icon)
                                .font(.system(size: 13, weight: .medium))
                                .symbolEffect(.bounce, options: .speed(1.3), value: !reduceMotion && section == item)
                            Spacer(minLength: 0)
                        }
                        .frame(maxWidth: .infinity, minHeight: 42, alignment: .leading)
                        .padding(.horizontal, 13)
                        .background {
                            if section == item {
                                RoundedRectangle(cornerRadius: 10)
                                    .fill(.ultraThinMaterial.opacity(0.78))
                                    .overlay {
                                        RoundedRectangle(cornerRadius: 10)
                                            .fill(LinearGradient(colors: [.white.opacity(0.16), .clear, .cyan.opacity(0.06)], startPoint: .topLeading, endPoint: .bottomTrailing))
                                    }
                                    .matchedGeometryEffect(id: "selected-navigation", in: navigationSelection)
                            }
                            if hoveredSection == item && section != item && !reduceMotion {
                                RoundedRectangle(cornerRadius: 10)
                                    .fill(.ultraThinMaterial.opacity(0.42))
                                    .overlay(RoundedRectangle(cornerRadius: 10).stroke(LinearGradient(colors: [.cyan.opacity(0.48), .white.opacity(0.22), .purple.opacity(0.42)], startPoint: .leading, endPoint: .trailing), lineWidth: 1))
                                    .matchedGeometryEffect(id: "hover-navigation", in: navigationSelection, isSource: true)
                            }
                        }
                        .overlay {
                            if section == item {
                                RoundedRectangle(cornerRadius: 10).strokeBorder(LinearGradient(colors: [.white.opacity(0.52), .cyan.opacity(0.46), .purple.opacity(0.38)], startPoint: .topLeading, endPoint: .bottomTrailing), lineWidth: 1)
                            }
                        }
                        .foregroundStyle(section == item ? Color.mint : Color.white.opacity(0.68))
                        .contentShape(Rectangle())
                        .onHover { inside in
                            withAnimation(reduceMotion ? nil : .spring(response: 0.22, dampingFraction: 0.86)) {
                                hoveredSection = inside ? item : nil
                            }
                        }
                    }.buttonStyle(.plain)
                }
            }.padding(.horizontal, 10)
            Spacer()
            Label(model.connected ? routeTitle(model.audioRoute) : "Offline", systemImage: routeIcon(model.audioRoute)).font(.caption2).foregroundStyle(.secondary)
                .padding(.horizontal, 14).padding(.bottom, 14)
        }
        .frame(width: 210)
        .background(.ultraThinMaterial.opacity(0.42))
        .overlay(alignment: .trailing) { Rectangle().fill(.white.opacity(0.07)).frame(width: 1) }
    }

    private var callsScreen: some View {
        VStack(alignment: .leading, spacing: 18) {
            HStack {
                VStack(alignment: .leading, spacing: 5) {
                    Text("Calls").font(.system(size: 32, weight: .bold, design: .rounded))
                    Text(model.connected ? "Ready to call from \(model.phone.ifEmpty("your phone"))" : "Connect your phone to get started")
                        .foregroundStyle(.secondary)
                }
                SignalLines(connected: model.connected).frame(minWidth: 20, maxWidth: .infinity, maxHeight: 76).layoutPriority(-1)
                Button { section = .keypad } label: { Label("New call", systemImage: "phone.fill") }
                    .disabled(!model.connected || !call.id.isEmpty).buttonStyle(KitbridgeActionStyle(tint: .mint))
            }
            .padding(.horizontal, 20).frame(height: 98)
            .background(LinearGradient(colors: [Color.mint.opacity(0.11), Color.indigo.opacity(0.22)], startPoint: .leading, endPoint: .trailing), in: RoundedRectangle(cornerRadius: 22))
            .overlay(RoundedRectangle(cornerRadius: 22).strokeBorder(.white.opacity(0.1)))
            HStack(spacing: 10) {
                Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                TextField("Search calls", text: $callSearch).textFieldStyle(.plain)
                Button { section = .keypad } label: { Label("New call", systemImage: "plus") }
                    .buttonStyle(KitbridgeActionStyle(tint: .mint)).disabled(!model.connected || !call.id.isEmpty)
            }
            .padding(10).background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
            HStack(spacing: 8) {
                ForEach(["All", "Missed", "Incoming", "Outgoing"], id: \.self) { filter in
                    Button(filter) { callFilter = filter }.buttonStyle(KitbridgeActionStyle(tint: callFilter == filter ? .mint : .secondary))
                }
                Spacer()
            }
            HStack(spacing: 8) {
                Text("FAVORITES").font(.caption.weight(.bold)).foregroundStyle(.secondary)
                ForEach(Array(groupedRecentCalls.prefix(5))) { group in
                    Text(String(group.latest.name.prefix(2)).uppercased()).font(.caption.weight(.bold)).frame(width: 34, height: 34)
                        .background(.mint.opacity(0.16), in: Circle()).overlay(Circle().stroke(.mint.opacity(0.5)))
                }
            }
            HStack {
                Text("Recent calls").font(.title2.weight(.semibold))
                Spacer()
                if !model.recentCalls.isEmpty {
                    Button("Clear") { onClearRecents() }.buttonStyle(.plain).foregroundStyle(.secondary)
                }
            }
            if model.recentCalls.isEmpty {
                ContentUnavailableView("No recent calls", systemImage: "phone.arrow.up.right", description: Text("Allow recent-call access in Kitbridge on your phone to sync your phone's call history here."))
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                ScrollView {
                    LazyVStack(spacing: 8) {
                        ForEach(groupedRecentCalls.filter { group in
                            let query = callSearch.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                            let matchesSearch = query.isEmpty || group.latest.name.lowercased().contains(query) || group.latest.number.contains(query)
                            let matchesFilter = callFilter == "All" || group.entries.contains { entry in
                                callFilter == "Missed" ? entry.direction == "missed" : callFilter == "Incoming" ? entry.direction == "incoming" : entry.direction == "outgoing"
                            }
                            return matchesSearch && matchesFilter
                        }) { group in
                            VStack(spacing: 0) {
                                HStack(spacing: 12) {
                                    Button {
                                        withAnimation(.easeInOut(duration: 0.18)) {
                                            if expandedRecentGroups.contains(group.key) { expandedRecentGroups.remove(group.key) }
                                            else { expandedRecentGroups.insert(group.key) }
                                        }
                                    } label: {
                                        HStack(spacing: 12) {
                                            Image(systemName: group.latest.direction == "incoming" ? "phone.arrow.down.left" : "phone.arrow.up.right")
                                                .foregroundStyle(group.latest.direction == "missed" ? .red : .mint).frame(width: 38, height: 38)
                                                .background(.white.opacity(0.06), in: Circle())
                                            VStack(alignment: .leading, spacing: 3) {
                                                Text(group.latest.name).fontWeight(.semibold)
                                                HStack(spacing: 7) {
                                                    Text(group.latest.number).font(.caption).foregroundStyle(.secondary)
                                                    if group.entries.count > 1 {
                                                        Text("\(group.entries.count) calls")
                                                            .font(.caption2.weight(.semibold)).foregroundStyle(.mint)
                                                            .padding(.horizontal, 7).padding(.vertical, 3)
                                                            .background(.mint.opacity(0.12), in: Capsule())
                                                    }
                                                }
                                            }
                                            Spacer(minLength: 8)
                                            Text(group.latest.date, style: .time).font(.caption).foregroundStyle(.secondary)
                                            if group.entries.count > 1 {
                                                Image(systemName: expandedRecentGroups.contains(group.key) ? "chevron.up" : "chevron.down")
                                                    .font(.caption.weight(.semibold)).foregroundStyle(.tertiary)
                                            }
                                        }
                                        .contentShape(Rectangle())
                                    }
                                    .buttonStyle(.plain)
                                    Button { onCallRecent(group.latest.number) } label: { Image(systemName: "phone.fill").frame(width: 36, height: 34) }
                                        .buttonStyle(KitbridgeActionStyle(tint: .mint)).disabled(!model.connected || !call.id.isEmpty)
                                }.padding(10)
                                if expandedRecentGroups.contains(group.key) && group.entries.count > 1 {
                                    Divider().overlay(.white.opacity(0.06)).padding(.leading, 60)
                                    ForEach(group.entries) { entry in
                                        HStack(spacing: 10) {
                                            Image(systemName: entry.direction == "missed" ? "phone.arrow.down.left" : entry.direction == "incoming" ? "phone.arrow.down.left" : "phone.arrow.up.right")
                                                .font(.caption).foregroundStyle(entry.direction == "missed" ? .red : .secondary).frame(width: 38)
                                            Text(entry.direction == "missed" ? "Missed" : entry.direction == "incoming" ? "Incoming" : "Outgoing")
                                                .font(.caption).foregroundStyle(.secondary)
                                            Spacer()
                                            Text(entry.date.formatted(date: .abbreviated, time: .shortened)).font(.caption).foregroundStyle(.secondary)
                                            Button { onCallRecent(entry.number) } label: { Image(systemName: "phone.fill").frame(width: 32, height: 28) }
                                                .buttonStyle(KitbridgeActionStyle(tint: .mint)).disabled(!model.connected || !call.id.isEmpty)
                                        }.padding(.horizontal, 10).padding(.vertical, 7)
                                    }
                                }
                            }
                            .background(.white.opacity(0.049), in: RoundedRectangle(cornerRadius: 16))
                            .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(.white.opacity(0.06)).allowsHitTesting(false))
                        }
                    }
                }
            }
        }.padding(26)
    }

    private var notificationsScreen: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Notifications").font(.largeTitle.bold())
                    Text("Mirrored from your phone").foregroundStyle(.secondary)
                }
                Spacer()
                if !model.notifications.isEmpty {
                    Button("Clear all") { onClearNotifications() }.buttonStyle(.plain).foregroundStyle(.secondary)
                }
            }
            if model.notifications.isEmpty {
                ContentUnavailableView("No notifications yet", systemImage: "bell", description: Text("Notifications shared by your phone will appear here."))
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                ScrollView {
                    LazyVStack(spacing: 8) {
                        ForEach(model.notifications) { item in
                            HStack(alignment: .top, spacing: 12) {
                                Image(systemName: "app.badge").foregroundStyle(.mint).frame(width: 38, height: 38)
                                    .background(LinearGradient(colors: [.mint.opacity(0.24), .blue.opacity(0.15)], startPoint: .topLeading, endPoint: .bottomTrailing), in: Circle())
                                VStack(alignment: .leading, spacing: 4) {
                                    HStack {
                                        Text(item.title.isEmpty ? item.app : item.title).fontWeight(.semibold).lineLimit(2)
                                        Spacer()
                                        Text(item.receivedAt, style: .relative).font(.caption2).foregroundStyle(.secondary)
                                    }
                                    if !item.title.isEmpty { Text(item.app).font(.caption).foregroundStyle(.mint) }
                                    if !item.text.isEmpty { Text(item.text).font(.subheadline).foregroundStyle(.secondary).lineLimit(4) }
                                }
                            }.padding(12).frame(maxWidth: .infinity, alignment: .leading)
                                .background(.white.opacity(0.035), in: RoundedRectangle(cornerRadius: 12))
                        }
                    }
                }
            }
        }.padding(26)
    }

    private var cameraScreen: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Camera & Mic").font(.largeTitle.bold())
                    Text(model.phoneCameraActive ? "Streaming from \(model.phone.ifEmpty("your phone"))" : "Phone camera and microphone")
                        .foregroundStyle(.secondary)
                }
                Spacer()
                if model.phoneCameraActive {
                    Label("Live · \(model.phoneCameraQuality)", systemImage: "dot.radiowaves.left.and.right")
                        .foregroundStyle(.mint).padding(.horizontal, 12).padding(.vertical, 8)
                        .background(.mint.opacity(0.10), in: Capsule())
                }
            }
            ZStack {
                RoundedRectangle(cornerRadius: 16).fill(Color.black.opacity(0.35))
                if let frame = model.phoneCameraFrame {
                    Image(nsImage: frame).resizable().scaledToFit()
                        .rotationEffect(.degrees(Double(model.phoneCameraRotation)))
                        .scaleEffect(x: model.phoneCameraFacing == "front" ? -1 : 1, y: 1)
                        .clipShape(RoundedRectangle(cornerRadius: 14)).padding(2)
                } else {
                    ContentUnavailableView(model.phoneCameraActive ? "Waiting for camera frames" : "Start on your phone",
                        systemImage: "video",
                        description: Text(model.connected ? "Open Camera & Mic in Kitbridge on Android and tap Start streaming." : "Connect your phone to Kitbridge first."))
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .frame(minHeight: 250)
            HStack(spacing: 12) {
                Label(model.phoneCameraFacing == "front" ? "Front camera" : "Rear camera", systemImage: "camera")
                Spacer()
                Label(model.phoneMicLevel > 0.012 ? "Microphone receiving" : "Microphone ready", systemImage: "mic.fill")
                AudioWaveform(level: CGFloat(model.phoneMicLevel)).frame(width: 120, height: 30)
            }.font(.subheadline).foregroundStyle(.secondary)
            Text("This live preview and mic meter are inside Kitbridge. Selecting the phone in FaceTime or Zoom as a camera or Mac system microphone requires Kitbridge's system camera and audio extensions to be installed and approved.")
                .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }.padding(26)
    }

    private var keypadScreen: some View {
        HStack(spacing: 22) {
        VStack(spacing: 14) {
            HStack { Text("Keypad").font(.system(size: 32, weight: .bold, design: .rounded)); Spacer() }
            HStack(spacing: 0) {
                Text(dialDigits.isEmpty ? "Enter number" : dialDigits).font(.system(size: 34, weight: .medium, design: .rounded))
                Spacer()
                if !dialDigits.isEmpty { Button { dialDigits.removeLast() } label: { Image(systemName: "delete.left").foregroundStyle(.secondary) }.buttonStyle(.plain) }
            }
                .lineLimit(1).minimumScaleFactor(0.65).frame(height: 48)
            Text(addingCall ? "Enter a second number, then merge the calls" : !call.id.isEmpty ? (call.advancedControls && call.can.contains("dtmf") ? "Call in progress · tones sent to phone" : "Enable advanced call controls on phone for tones") : model.connected ? "Calling from \(model.phone.ifEmpty("your phone"))" : "Phone disconnected")
                .font(.caption).foregroundStyle(.secondary)
            let matches = model.contacts.filter { contact in
                let typed = dialDigits.filter(\.isNumber)
                return typed.count >= 3 && contact.dial.filter(\.isNumber).contains(typed)
            }.prefix(3)
            VStack(spacing: 6) {
                ForEach(Array(matches)) { match in
                    HStack(spacing: 10) {
                        ContactAvatar(name: match.name, photo: match.photo, size: 30)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(match.name).font(.subheadline.weight(.semibold))
                            Text(match.dial).font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Image(systemName: "arrow.up.left.and.arrow.down.right").font(.caption).foregroundStyle(.mint)
                    }.padding(.horizontal, 12).padding(.vertical, 6)
                        .background(.mint.opacity(0.08), in: Capsule())
                        .overlay(Capsule().stroke(.mint.opacity(0.20)))
                        .contentShape(Capsule())
                        .onTapGesture { dialDigits = match.dial.filter(\.isNumber) }
                }
            }.frame(width: 360, height: 124, alignment: .top)
            VStack(spacing: 9) {
                ForEach(Array(keypad.enumerated()), id: \.offset) { _, row in
                    HStack(spacing: 9) {
                        ForEach(row, id: \.0) { digit, letters in
                            Button { appendDigit(digit) } label: {
                                VStack(spacing: 0) {
                                    Text(digit).font(.system(size: 21, weight: .semibold, design: .rounded))
                                    Text(letters.isEmpty ? " " : letters).font(.system(size: 7, weight: .bold)).tracking(1.3).foregroundStyle(.secondary)
                                }.frame(width: 82, height: 66).background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 17)).overlay(RoundedRectangle(cornerRadius: 17).stroke(.white.opacity(0.1)))
                            }.buttonStyle(LumaKeyStyle()).disabled(!addingCall && !call.id.isEmpty && !(call.advancedControls && call.can.contains("dtmf"))).scaleEffect(dialPulse && digit == dialDigits.last.map(String.init) ? 1.05 : 1)
                        }
                    }
                }
            }
            HStack(spacing: 22) {
                Button { let n = dialDigits; onNumber(n, addingCall); dialDigits = ""; addingCall = false } label: {
                    Image(systemName: "phone.fill").font(.title3).foregroundStyle(.black).frame(width: 54, height: 54).background(.mint, in: Circle())
                }.buttonStyle(.plain).disabled(!model.connected || (!call.id.isEmpty && !addingCall) || dialDigits.filter(\.isNumber).count < 3).opacity(model.connected && (call.id.isEmpty || addingCall) ? 1 : 0.45)
                Color.clear.frame(width: 40, height: 40)
            }.padding(.top, 4)
            Spacer(minLength: 0)
        }.padding(.top, 30).padding(.horizontal, 28).frame(maxWidth: .infinity, maxHeight: .infinity)
        VStack(alignment: .leading, spacing: 12) {
            Text("RECENT").font(.caption.weight(.bold)).foregroundStyle(.secondary)
            ForEach(Array(groupedRecentCalls.prefix(6))) { group in
                HStack(spacing: 8) {
                    Text(String(group.latest.name.prefix(2)).uppercased()).font(.caption.weight(.bold)).frame(width: 32, height: 32).background(.mint.opacity(0.16), in: Circle())
                    VStack(alignment: .leading) { Text(group.latest.name).font(.caption.weight(.semibold)); Text(group.latest.number).font(.caption2).foregroundStyle(.secondary) }
                    Spacer(); Button { onCallRecent(group.latest.number) } label: { Image(systemName: "phone.fill") }.buttonStyle(KitbridgeActionStyle(tint: .mint))
                }.padding(8).background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
            }
            Spacer()
        }.frame(width: 250).padding(18)
        }
    }

    private var contactsScreen: some View {
        HStack(spacing: 0) {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Contacts").font(.largeTitle.bold())
                    Text("\(model.contacts.count) saved contacts").foregroundStyle(.secondary)
                }
                Spacer()
                Button(action: onSync) { Label("Sync contacts", systemImage: "arrow.triangle.2.circlepath") }
                    .disabled(!model.connected).buttonStyle(KitbridgeActionStyle(tint: .mint))
            }
            TextField("Search by name or number", text: $query).textFieldStyle(.roundedBorder)
            ScrollView {
                LazyVStack(spacing: 7) {
                    ForEach(filteredContacts) { entry in
                        HStack(spacing: 12) {
                            ContactAvatar(name: entry.name, photo: entry.photo, size: 44)
                            VStack(alignment: .leading, spacing: 3) {
                                Text(entry.name).fontWeight(.semibold)
                                Text(entry.dial).font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button { onContactCall(entry) } label: { Image(systemName: "phone.fill").frame(width: 36, height: 34) }
                                .buttonStyle(KitbridgeActionStyle(tint: .mint)).disabled(!model.connected || !call.id.isEmpty)
                        }.padding(9).background(selectedContactKey == entry.key ? .mint.opacity(0.10) : .white.opacity(0.035), in: RoundedRectangle(cornerRadius: 12))
                            .overlay(RoundedRectangle(cornerRadius: 12).stroke(selectedContactKey == entry.key ? .mint.opacity(0.55) : .white.opacity(0.06)))
                            .contentShape(Rectangle()).onTapGesture { selectedContactKey = entry.key }
                    }
                }
            }
        }.padding(26).frame(maxWidth: .infinity, maxHeight: .infinity)
        Divider().overlay(.white.opacity(0.08))
        contactDetailPanel
        }
    }

    private var contactDetailPanel: some View {
        let selected = filteredContacts.first(where: { $0.key == selectedContactKey }) ?? filteredContacts.first
        return VStack(spacing: 14) {
            if let selected {
                ContactAvatar(name: selected.name, photo: selected.photo, size: 86)
                Text(selected.name).font(.title2.bold())
                Text("+91 · (selected.dial.suffix(8)) · Mobile").font(.caption).foregroundStyle(.secondary)
                Button { onContactCall(selected) } label: { Label("Call", systemImage: "phone.fill").frame(width: 150) }
                    .buttonStyle(KitbridgeActionStyle(tint: .mint)).disabled(!model.connected || !call.id.isEmpty)
                HStack { Text("Mobile"); Spacer(); Text(selected.dial).foregroundStyle(.secondary) }
                    .font(.caption).padding(12).background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 12))
                Spacer()
                Label(model.connected ? "Synced · \(model.contacts.count) contacts" : "Phone offline", systemImage: model.connected ? "checkmark" : "wifi.slash")
                    .font(.caption).foregroundStyle(model.connected ? .mint : .secondary)
            } else {
                ContentUnavailableView("Select a contact", systemImage: "person.crop.circle")
            }
        }.padding(22).frame(minWidth: 250, idealWidth: 250, maxWidth: 250, maxHeight: .infinity)
    }

    private var settingsScreen: some View {
        HStack(alignment: .top, spacing: 16) {
            VStack(alignment: .leading, spacing: 16) {
                Text("Settings").font(.largeTitle.bold())
                Text("Call audio, sharing and connection").font(.subheadline).foregroundStyle(.secondary)
                Text("CALL AUDIO AND SHARING").font(.caption.weight(.bold)).foregroundStyle(.secondary).padding(.top, 2)
                VStack(spacing: 0) {
                    Text("Call audio route").font(.subheadline.weight(.semibold)).frame(maxWidth: .infinity, alignment: .leading)
                    Text("Use this Mac’s microphone and speakers, or switch audio back to the phone while a call is active.").font(.caption).foregroundStyle(.secondary).frame(maxWidth: .infinity, alignment: .leading)
                    HStack(spacing: 4) {
                        ForEach([(String("earpiece"), "Phone earpiece"), ("speaker", "Phone speaker"), ("mac", "LumaLink / Mac")], id: \.0) { route, title in
                            Button(title) { onRoute(route) }.buttonStyle(.plain).font(.caption.weight(.medium)).foregroundStyle(model.audioRoute == route ? .black : .secondary).frame(maxWidth: .infinity).padding(8).background(model.audioRoute == route ? .mint : .clear, in: RoundedRectangle(cornerRadius: 8))
                        }
                    }.padding(4).background(.white.opacity(0.08), in: RoundedRectangle(cornerRadius: 10)).padding(.top, 10)
                }.padding(14).background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                settingsToggle("Mac microphone and speakers enabled", "Call audio plays through this Mac", "waveform", .mint, model.audioEnabled, onAudio)
                settingsToggle("Clipboard sharing enabled", "Copy on the phone, paste on the Mac", "doc.on.clipboard", .blue, model.clipboardEnabled, onClipboard)
                settingsToggle("Phone mic muted while Mac audio is active", "Keeps the phone from picking up echo", "mic.slash", .orange, model.mutePhoneMicForMacAudio, onTogglePhoneMic)
                Text("WI-FI CALL AUDIO").font(.caption.weight(.bold)).foregroundStyle(.secondary).padding(.top, 4)
                HStack(spacing: 12) {
                    Image(systemName: "wifi").foregroundStyle(.purple).frame(width: 30, height: 30).background(.purple.opacity(0.18), in: RoundedRectangle(cornerRadius: 8))
                    VStack(alignment: .leading, spacing: 4) { Text("Set up Wi-Fi fallback using USB").font(.subheadline.weight(.semibold)); Text("Connect the phone by USB, enable USB debugging and allow this Mac.").font(.caption).foregroundStyle(.secondary) }
                    Spacer(); Button("Set up", action: onSetupWirelessCallAudio).buttonStyle(KitbridgeActionStyle(tint: .purple))
                }.padding(14).background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                if !model.callAudioSetupStatus.isEmpty { Text(model.callAudioSetupStatus).font(.caption).foregroundStyle(.secondary).textSelection(.enabled) }
                Spacer()
            }
            VStack(alignment: .leading, spacing: 12) {
                Text("DEVICE").font(.caption.weight(.bold)).foregroundStyle(.secondary)
                VStack(alignment: .leading, spacing: 14) {
                    Label(model.phone.ifEmpty("Phone"), systemImage: "iphone").font(.headline)
                    Label(model.connected ? "Connected" : "Offline", systemImage: model.connected ? "checkmark.circle.fill" : "wifi.slash").font(.caption).foregroundStyle(model.connected ? .mint : .secondary)
                    Divider()
                    HStack { Text("Battery"); Spacer(); Text(model.battery.map { "\($0)%" } ?? "—") }
                    HStack { Text("Audio"); Spacer(); Text(routeTitle(model.audioRoute)).fontWeight(.semibold) }
                    HStack { Text("Clipboard"); Spacer(); Text(model.clipboardEnabled ? "Shared" : "Off").fontWeight(.semibold) }
                    HStack { Text("Phone mic"); Spacer(); Text(model.mutePhoneMicForMacAudio ? "Muted" : "On").fontWeight(.semibold) }
                }.font(.caption).padding(16).background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 16)).overlay(RoundedRectangle(cornerRadius: 16).stroke(.mint.opacity(0.28)))
                Spacer()
            }.frame(width: 210)
        }.padding(26).frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func settingsToggle(_ title: String, _ detail: String, _ icon: String, _ tint: Color, _ enabled: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) { HStack(spacing: 12) { Image(systemName: icon).foregroundStyle(tint).frame(width: 30, height: 30).background(tint.opacity(0.16), in: RoundedRectangle(cornerRadius: 8)); VStack(alignment: .leading, spacing: 3) { Text(title).font(.subheadline.weight(.semibold)).foregroundStyle(tint); Text(detail).font(.caption).foregroundStyle(.secondary) }; Spacer(); Image(systemName: enabled ? "checkmark.circle.fill" : "circle").font(.title3).foregroundStyle(enabled ? tint : .secondary) }.padding(12).background(tint.opacity(0.08), in: RoundedRectangle(cornerRadius: 14)).overlay(RoundedRectangle(cornerRadius: 14).stroke(tint.opacity(0.35))) }.buttonStyle(.plain)
    }

    private var activeCallScreen: some View {
        VStack(spacing: 18) {
            Spacer()
            ContactAvatar(name: call.name, photo: call.photo, size: 100)
                .background {
                    Circle().stroke(AngularGradient(colors: [.mint,.cyan,.indigo,.purple,.mint], center: .center), lineWidth: 2)
                        .padding(-6).scaleEffect(reduceMotion ? 1 : 1 + min(1, CGFloat(call.audioLevel)) * 0.12)
                        .animation(reduceMotion ? nil : .easeOut(duration: 0.1), value: call.audioLevel)
                }.shadow(color: .cyan.opacity(0.22), radius: 24)
            Text(call.name.ifEmpty("Unknown caller")).font(.title.weight(.semibold))
            Text(call.state == "ringing" ? "Incoming call · \(call.callerNumber)" : call.state == "dialing" ? "Calling… · Connected via \(model.phone.ifEmpty("phone"))" : call.held ? "On hold · Connected via \(model.phone.ifEmpty("phone"))" : "\(call.audioLive ? call.since.map { callDuration($0, now: timeNow) } ?? "00:00" : "Connecting audio…") · Connected via \(model.phone.ifEmpty("phone"))")
                .font(.subheadline).foregroundStyle(.secondary)
            // Keep the waveform mounted for the whole call. Audio may briefly go quiet
            // or the helper can reconnect; the view settles to its quiet baseline then.
            AudioWaveform(level: CGFloat(call.audioLive ? call.audioLevel : 0)).frame(width: 240, height: 48)
            if call.state != "ringing" {
                HStack(spacing: 16) {
                    callControl("circle.grid.3x3.fill", title: "Keypad", selected: false) { NotificationCenter.default.post(name: Notification.Name("KitbridgeShowKeypad"), object: nil) }
                    if call.advancedControls { callControl("phone.badge.plus", title: "Add call", selected: false) { onCallAction("addcall") } }
                    if call.advancedControls && call.can.contains(call.held ? "unhold" : "hold") {
                        callControl(call.held ? "play.fill" : "pause.fill", title: call.held ? "Resume" : "Hold", selected: call.held) { onCallAction(call.held ? "unhold" : "hold") }
                    }
                    if call.advancedControls && call.can.contains("merge") {
                        callControl("person.2.fill", title: "Merge", selected: false) { onCallAction("merge") }
                    }
                    callControl(call.recording ? "record.circle.fill" : "record.circle", title: call.recording ? "Stop" : "Record", selected: call.recording) { onCallAction("record") }
                }
            }
            Menu {
                routeItem("mac", title: "LumaLink / Mac", icon: "laptopcomputer.and.iphone")
                routeItem("earpiece", title: "Phone earpiece", icon: "iphone.gen3")
                routeItem("speaker", title: "Phone speaker", icon: "speaker.wave.2")
            } label: {
                Label(routeTitle(model.audioRoute), systemImage: routeIcon(model.audioRoute))
                    .frame(minWidth: 170).padding(.horizontal, 14).padding(.vertical, 10)
                    .background(.white.opacity(0.09), in: Capsule())
            }.menuStyle(.borderlessButton).padding(.top, 8)
            if call.state == "ringing" && call.pending != "Waiting for the phone to answer…" {
                HStack(spacing: 30) {
                    Button { onCallAction("decline") } label: { Image(systemName: "phone.down.fill").frame(width: 58, height: 58).foregroundStyle(.white).background(.red, in: Circle()) }
                        .buttonStyle(.plain)
                    Button { onCallAction("answer") } label: { Image(systemName: "phone.fill").frame(width: 58, height: 58).foregroundStyle(.black).background(.mint, in: Circle()) }
                        .buttonStyle(.plain)
                }
            } else if call.state == "ringing" {
                ProgressView("Waiting for the phone to answer…")
                    .controlSize(.small)
            } else {
                Button { onCallAction("hangup") } label: { Image(systemName: "phone.down.fill").frame(width: 58, height: 58).foregroundStyle(.white).background(.red, in: Circle()) }
                    .buttonStyle(.plain).padding(.top, 6)
            }
            if !call.audioStatus.isEmpty { Text(call.audioStatus).font(.caption).foregroundStyle(.secondary) }
            Spacer()
        }.frame(maxWidth: .infinity, maxHeight: .infinity).padding(25)
            .onReceive(clock) { timeNow = $0 }
    }

    private func routeItem(_ route: String, title: String, icon: String) -> some View {
        Button { onRoute(route) } label: {
            if model.audioRoute == route { Label(title, systemImage: "checkmark") }
            else { Label(title, systemImage: icon) }
        }
    }

    private func routeTitle(_ route: String) -> String {
        switch route { case "speaker": return "Phone speaker"; case "earpiece": return "Phone earpiece"; default: return "LumaLink / Mac" }
    }

    private func routeIcon(_ route: String) -> String {
        switch route { case "speaker": return "speaker.wave.2"; case "earpiece": return "iphone.gen3"; default: return "laptopcomputer.and.iphone" }
    }

    private func callControl(_ icon: String, title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 6) {
                Image(systemName: icon).font(.system(size: 16, weight: .semibold)).frame(width: 44, height: 44)
                    .foregroundStyle(selected ? .black : .primary).background(selected ? Color.white : Color.white.opacity(0.10), in: Circle())
                Text(title).font(.caption2).foregroundStyle(.secondary)
            }
        }.buttonStyle(.plain).scaleEffect(1).animation(.spring(response: 0.2, dampingFraction: 0.55), value: selected)
    }

    private func appendDigit(_ digit: String) {
        if !call.id.isEmpty && !addingCall {
            guard call.advancedControls, call.can.contains("dtmf") else { return }
            onCallAction("dtmf:" + digit)
            return
        }
        withAnimation(.spring(response: 0.18, dampingFraction: 0.55)) { dialDigits.append(digit); dialPulse.toggle() }
    }

    private func handleKeyboard(_ event: NSEvent) {
        guard section == .keypad,
              let chars = event.charactersIgnoringModifiers, !chars.isEmpty else { return }
        if chars == "\u{7f}" || chars == "\u{8}" {
            if !dialDigits.isEmpty { dialDigits.removeLast() }
        } else if chars.count == 1, let char = chars.first, "0123456789*#".contains(char) {
            appendDigit(String(char))
        } else if chars == "+", dialDigits.isEmpty {
            appendDigit("+")
        }
    }

    private func callDuration(_ start: Date, now: Date) -> String {
        let elapsed = max(0, Int(now.timeIntervalSince(start)))
        return String(format: "%02d:%02d", elapsed / 60, elapsed % 60)
    }
}

private struct AudioWaveform: View {
    let level: CGFloat
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var smoother = WaveLevelSmoother()

    private struct Ribbon {
        let color: Color
        let amplitude: Double
        let frequency: Double
        let speed: Double
        let phase: Double
        let fill: Double
        let width: Double
        var isCore = false
    }

    private let ribbons: [Ribbon] = [
        Ribbon(color: Color(red: 70.0/255, green: 225.0/255, blue: 255.0/255), amplitude: 1, frequency: 3.4, speed: 2.3, phase: 0, fill: 0.30, width: 1.1),
        Ribbon(color: Color(red: 100.0/255, green: 150.0/255, blue: 255.0/255), amplitude: 0.90, frequency: 4.5, speed: -2, phase: 1.9, fill: 0.28, width: 1),
        Ribbon(color: Color(red: 195.0/255, green: 135.0/255, blue: 255.0/255), amplitude: 0.76, frequency: 5.7, speed: 2.9, phase: 3.6, fill: 0.26, width: 0.9),
        Ribbon(color: Color(red: 255.0/255, green: 140.0/255, blue: 195.0/255), amplitude: 0.60, frequency: 7, speed: -3.4, phase: 5, fill: 0.22, width: 0.8),
        Ribbon(color: .white, amplitude: 0.46, frequency: 4, speed: 1.7, phase: 0.6, fill: 0, width: 0.9, isCore: true)
    ]

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 60.0, paused: reduceMotion)) { timeline in
            Canvas(opaque: false, colorMode: .linear) { context, size in
                guard size.width > 1, size.height > 1 else { return }
                let time = reduceMotion ? 0 : timeline.date.timeIntervalSinceReferenceDate
                let signal = smoother.step(min(1, max(0, Double(level))))
                let w = Double(size.width), h = Double(size.height), cy = Double(size.height / 2)
                let amplitude = h * 0.5, lineWidth = max(1, h / 22), limit = h * 0.46
                let sampleCount = max(2, Int(ceil(w / 1.5)))
                context.blendMode = .plusLighter

                func shading(_ color: Color, _ opacity: Double) -> GraphicsContext.Shading {
                    .linearGradient(Gradient(stops: [
                        .init(color: color.opacity(0), location: 0),
                        .init(color: color.opacity(opacity * 0.8), location: 0.2),
                        .init(color: color.opacity(opacity), location: 0.5),
                        .init(color: color.opacity(opacity * 0.8), location: 0.8),
                        .init(color: color.opacity(0), location: 1)
                    ]), startPoint: CGPoint(x: 0, y: 0), endPoint: CGPoint(x: size.width, y: 0))
                }

                for ribbon in ribbons {
                    var top: [CGPoint] = [], bottom: [CGPoint] = []
                    top.reserveCapacity(sampleCount + 1); bottom.reserveCapacity(sampleCount + 1)
                    for index in 0...sampleCount {
                        let x = min(w, Double(index) * 1.5), nx = x / w * 2 - 1
                        let env = pow(max(0, cos(nx * Double.pi / 2)), 1.05)
                        let k = amplitude * ribbon.amplitude * (0.22 + signal * 1.15) * env
                        let a1 = sin(nx * ribbon.frequency * Double.pi + time * ribbon.speed + ribbon.phase)
                        let finePhase = nx * ribbon.frequency * 2.1 * Double.pi - time * ribbon.speed * 1.2 + ribbon.phase * 2
                        let detailPhase = nx * 2.3 * Double.pi - time * 0.8 + ribbon.phase
                        let lowerPhase = nx * ribbon.frequency * 0.85 * Double.pi - time * ribbon.speed * 0.8 + ribbon.phase + 1.4
                        let envelopePhase = nx * 1.7 * Double.pi + time * 0.6
                        let a2: Double = 0.3 * sin(finePhase)
                        let m1: Double = 0.75 + 0.25 * sin(detailPhase)
                        let s1: Double = (a1 + a2) * 0.85 * m1
                        let b1: Double = sin(lowerPhase)
                        let m2: Double = 0.7 + 0.3 * sin(envelopePhase)
                        top.append(CGPoint(x: x, y: cy - tanh(s1 * k / limit) * limit))
                        bottom.append(CGPoint(x: x, y: cy + tanh(b1 * m2 * k * 0.8 / limit) * limit))
                    }
                    var topPath = Path(), bottomPath = Path()
                    if let first = top.first { topPath.move(to: first) }
                    if let first = bottom.first { bottomPath.move(to: first) }
                    for point in top.dropFirst() { topPath.addLine(to: point) }
                    for point in bottom.dropFirst() { bottomPath.addLine(to: point) }

                    if ribbon.fill > 0 {
                        var area = topPath
                        for point in bottom.reversed() { area.addLine(to: point) }
                        area.closeSubpath()
                        context.fill(area, with: shading(ribbon.color, ribbon.fill * (0.6 + signal)))
                    }
                    let style = StrokeStyle(lineWidth: lineWidth * ribbon.width, lineCap: .round, lineJoin: .round)
                    // Keep the Canvas fully transparent: draw only ribbon geometry
                    // and fills, without a layer shadow that can appear as a tile.
                    context.stroke(topPath, with: shading(ribbon.color, ribbon.isCore ? 0.95 : 0.9), style: style)
                    if !ribbon.isCore {
                        let thin = StrokeStyle(lineWidth: lineWidth * ribbon.width * 0.8, lineCap: .round, lineJoin: .round)
                        context.stroke(bottomPath, with: shading(ribbon.color, 0.55), style: thin)
                    }
                }
            }
        }
        .accessibilityHidden(true)
    }
}

private final class WaveLevelSmoother {
    private var value = 0.0
    func step(_ target: Double) -> Double {
        value += (target - value) * (target > value ? 0.22 : 0.08)
        return value
    }
}

private struct KeyboardInputHandler: NSViewRepresentable {
    let isEnabled: Bool
    let onKey: (NSEvent) -> Void

    func makeNSView(context: Context) -> KeyboardView {
        let view = KeyboardView()
        view.onKey = onKey
        view.isEnabled = isEnabled
        DispatchQueue.main.async { view.window?.makeFirstResponder(view) }
        return view
    }

    func updateNSView(_ view: KeyboardView, context: Context) {
        view.onKey = onKey
        view.isEnabled = isEnabled
        if isEnabled { DispatchQueue.main.async { view.window?.makeFirstResponder(view) } }
    }

    final class KeyboardView: NSView {
        var isEnabled = false
        var onKey: ((NSEvent) -> Void)?
        override var acceptsFirstResponder: Bool { isEnabled }
        override func keyDown(with event: NSEvent) {
            if isEnabled { onKey?(event) } else { super.keyDown(with: event) }
        }
    }
}

private struct KitbridgeActionStyle: ButtonStyle {
    let tint: Color
    @Environment(\.accessibilityReduceMotion) private var reduce
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .padding(.horizontal, 13).padding(.vertical, 10)
            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 16))
            .background(tint.opacity(configuration.isPressed ? 0.30 : 0.12), in: RoundedRectangle(cornerRadius: 16))
            .overlay(RoundedRectangle(cornerRadius: 16).stroke(LinearGradient(colors: [.white.opacity(configuration.isPressed ? 0.65 : 0.38), tint.opacity(0.12), .white.opacity(0.18)], startPoint: .topLeading, endPoint: .bottomTrailing), lineWidth: 1))
            .shadow(color: tint.opacity(configuration.isPressed ? 0.24 : 0.08), radius: 10, y: 4)
            .foregroundStyle(tint)
            .scaleEffect(configuration.isPressed && !reduce ? 0.92 : 1)
            .brightness(configuration.isPressed ? 0.12 : 0)
            .animation(.spring(response: 0.2, dampingFraction: 0.58), value: configuration.isPressed)
    }
}

private struct LumaKeyStyle: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduce
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 17))
            .background(Color.mint.opacity(configuration.isPressed ? 0.28 : 0.05), in: RoundedRectangle(cornerRadius: 17))
            .overlay(RoundedRectangle(cornerRadius: 17).stroke(configuration.isPressed ? Color.mint.opacity(0.85) : .white.opacity(0.11), lineWidth: configuration.isPressed ? 1.5 : 1))
            .shadow(color: .mint.opacity(configuration.isPressed ? 0.45 : 0), radius: 16)
            .scaleEffect(configuration.isPressed && !reduce ? 0.92 : 1)
            .brightness(configuration.isPressed ? 0.10 : 0)
            .animation(.spring(response: 0.16, dampingFraction: 0.62), value: configuration.isPressed)
    }
}

private final class DashboardModel: ObservableObject {
    @Published var connected = false
    @Published var phone = ""
    @Published var battery: Int?
    @Published var charging = false
    @Published var contacts: [PhoneContactEntry] = []
    @Published var audioEnabled = true
    @Published var audioRoute = "mac"
    @Published var macMicMuted = false
    @Published var clipboardEnabled = true
    @Published var mutePhoneMicForMacAudio = true
    @Published var callAudioSetupStatus = ""
    @Published var notifications: [KitbridgeNotification] = []
    @Published var recentCalls: [RecentCallEntry] = []
    @Published var phoneCameraActive = false
    @Published var phoneCameraFrame: NSImage?
    @Published var phoneCameraQuality = "720p"
    @Published var phoneCameraFacing = "rear"
    @Published var phoneCameraRotation = 0
    @Published var phoneMicLevel = 0.0
}

private let macOutgoingCallID = "kitbridge-mac-outgoing-call"

/// Floating dark-glass card in the top-right corner, modelled on how a Mac shows an iPhone call.
private struct CallView: View {
    @ObservedObject var m: CallModel
    @ObservedObject var dashboard: DashboardModel
    var act: (String) -> Void
    var toggleMic: () -> Void
    @State private var now = Date()
    @State private var pulse = false
    private let tick = Timer.publish(every: 1, on: .main, in: .common).autoconnect()

    var body: some View {
        HStack(spacing: 12) {
            ZStack {
                if m.state == "ringing" {
                    Circle().stroke(Color.green.opacity(0.55), lineWidth: 2)
                        .frame(width: 52, height: 52).scaleEffect(pulse ? 1.25 : 1).opacity(pulse ? 0 : 1)
                        .animation(.easeOut(duration: 1.4).repeatForever(autoreverses: false), value: pulse)
                }
                Group {
                    if let p = m.photo { Image(nsImage: p).resizable().scaledToFill() }
                    else {
                        ZStack {
                            Circle().fill(LinearGradient(colors: [Color(white: 0.62), Color(white: 0.42)], startPoint: .top, endPoint: .bottom))
                            Text(initials).font(.system(size: 19, weight: .semibold, design: .rounded)).foregroundStyle(.white)
                        }
                    }
                }
                .frame(width: 48, height: 48).clipShape(Circle())
            }
            .frame(width: 56, height: 56)
            VStack(alignment: .leading, spacing: 3) {
                Text(m.name).font(.system(size: 15, weight: .semibold)).lineLimit(1)
                Text(subtitle).font(.system(size: 12)).foregroundStyle(.secondary).monospacedDigit().lineLimit(1)
            }
            .frame(maxWidth: 150, alignment: .leading)
            Spacer(minLength: 6)
            if m.state == "active" || m.state == "holding" {
                AudioWaveform(level: CGFloat(m.audioLive ? m.audioLevel : 0)).frame(width: 68, height: 32)
                if dashboard.audioRoute == "mac" {
                    round(m.macMicMuted ? "mic.slash.fill" : "mic.fill", m.macMicMuted ? .gray : .white,
                          m.macMicMuted ? "Unmute Mac microphone" : "Mute Mac microphone") { toggleMic() }
                }
            }
            if m.state == "ringing" && m.pending.isEmpty {
                if m.can.contains("decline") { round("phone.down.fill", .red, "Decline") { act("decline") } }
                if m.can.contains("answer") { round("phone.fill", .green, "Accept") { act("answer") } }
            } else if m.can.contains("hangup") {
                round("phone.down.fill", .red, "End") { act("hangup") }
            }
        }
        .padding(.horizontal, 12).padding(.vertical, 10)
        .frame(width: 480)
        .background(RoundedRectangle(cornerRadius: 22, style: .continuous).fill(Color.black.opacity(0.86)))
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: 22, style: .continuous)
                .strokeBorder(LinearGradient(colors: [.white.opacity(0.26), .white.opacity(0.08), Color(red: 0.94, green: 0.72, blue: 0.43).opacity(0.18)], startPoint: .topLeading, endPoint: .bottomTrailing), lineWidth: 1)
        }
        .environment(\.colorScheme, .dark)
        .contentShape(RoundedRectangle(cornerRadius: 22, style: .continuous))
        // Give the caller identity a real AppKit drag surface. SwiftUI Text and image
        // views otherwise occupy the whole card and can swallow borderless-window drags.
        // NSWindow performs the drag natively, so movement stays on AppKit's event loop.
        .overlay(alignment: .leading) {
            CallPanelDragHandle().frame(width: 252).frame(maxHeight: .infinity)
        }
        .onReceive(tick) { now = $0 }
        .onAppear { pulse = true }
    }

    private var initials: String {
        let parts = m.name.split(separator: " ").filter { $0.first?.isLetter == true }
        return parts.prefix(2).compactMap { $0.first.map(String.init) }.joined().uppercased().ifEmpty("#")
    }

    private var subtitle: String {
        if !m.pending.isEmpty { return m.pending }
        switch m.state {
        case "ringing": return m.app == "Phone" || m.app.isEmpty ? "Incoming call · mobile" : "\(m.app) audio · incoming"
        case "dialing": return "Calling…"
        case "holding": return "On hold · connected via phone"
        case "active" where m.held: return "On hold · connected via phone"
        case "active" where !m.audioLive:
            let status = m.audioStatus.trimmingCharacters(in: .whitespacesAndNewlines)
            if status.isEmpty || status == "Connecting Mac audio…" { return "Connecting audio…" }
            if status == "Finding the phone…" { return "Finding your phone…" }
            return status
        default:
            guard let s = m.since else { return m.app == "Phone" ? "On call" : "On \(m.app) call" }
            let t = max(0, Int(now.timeIntervalSince(s)))
            return String(format: "%d:%02d · Talking through this Mac", t / 60, t % 60)
        }
    }

    private func round(_ symbol: String, _ color: Color, _ label: String, _ action: @escaping () -> Void) -> some View {
        let foreground: Color = color == .white ? Color.black.opacity(0.84) : .white
        return Button(action: action) {
            Image(systemName: symbol).font(.system(size: 16, weight: .bold)).foregroundStyle(foreground)
                .frame(width: 42, height: 42).background(Circle().fill(color.gradient))
        }
        .buttonStyle(.plain).help(label).accessibilityLabel(label)
    }
}

/// The phone shown as a connected device at the top of the menu, like AirPods or an iPhone.
struct DeviceCard: View {
    let name: String, connected: Bool, battery: Int?, charging: Bool, onCall: Bool, version: String
    var body: some View {
        HStack(spacing: 12) {
            ZStack {
                Circle().fill(connected ? (onCall ? Color.green : Color.accentColor) : Color.gray.opacity(0.5)).frame(width: 34, height: 34)
                Image(systemName: onCall ? "phone.fill" : "smartphone").font(.system(size: 15, weight: .semibold)).foregroundStyle(.white)
            }
            VStack(alignment: .leading, spacing: 1) {
                Text(connected ? name : "Phone not connected").font(.system(size: 13, weight: .semibold))
                Text(onCall ? "On a call" : connected ? "Connected · Kitbridge \(version)" : "Same Wi-Fi needed")
                    .font(.system(size: 11)).foregroundStyle(.secondary)
            }
            Spacer()
            if connected, let b = battery {
                HStack(spacing: 3) {
                    if charging { Image(systemName: "bolt.fill").font(.system(size: 9)).foregroundStyle(.green) }
                    Text("\(b)%").font(.system(size: 12)).monospacedDigit().foregroundStyle(.secondary)
                    Image(systemName: b > 87 ? "battery.100percent" : b > 62 ? "battery.75percent" : b > 37 ? "battery.50percent" : b > 12 ? "battery.25percent" : "battery.0percent")
                        .foregroundStyle(b <= 12 && !charging ? .red : .secondary)
                }
            }
        }
        .padding(.horizontal, 14).padding(.vertical, 8).frame(width: 300)
    }
}

final class Bridge: NSObject, NSApplicationDelegate, NSWindowDelegate, UNUserNotificationCenterDelegate {
    let keyHex = loadKeyHex()
    lazy var key = SymmetricKey(data: Data((0..<32).map { i in
        UInt8(keyHex.dropFirst(i * 2).prefix(2), radix: 16)!
    }))
    var item: NSStatusItem!
    var mainWindow: NSWindow?
    fileprivate let dashboard = DashboardModel()
    var listener: NWListener!
    var finder: NWListener? // answers the phone's "where's my Mac?" broadcast
    var pending = [Session]() // strangers still inside their 5-second handshake window, oldest first
    var conn: Session? // the live phone; set only once it has sent a valid session frame
    var phone = ""
    var phoneVersion = ""
    private var observedMacLockState: String?
    var battery: Int? = nil, charging = false
    let call = CallModel()
    private let phoneContactsFile = dir.appendingPathComponent("phone-contacts.json")
    private let notificationsFile = dir.appendingPathComponent("notifications.json")
    private let recentCallsFile = dir.appendingPathComponent("recent-calls.json")
    private var phoneContactsByDigits: [String: PhoneContactRecord] = [:]
    private var phoneContactsSyncBuffer: [String: PhoneContactRecord] = [:]
    private var receivingPhoneContacts = false
    var callPanel: NSPanel?   // non-nil while a call is showing
    var shownPanel: NSPanel?  // the single panel, created once and reused
    var contactPickerWindow: NSWindow?
    var ring: NSSound?
    var audioProcess: Process?
    private var audioFailureReason: String?
    private var audioRetryCount = 0
    private var audioRetryWorkItem: DispatchWorkItem?
    private var phoneADBAddress: String?
    /// Only these calls may route voice to the Mac: the user accepted on the Mac,
    /// started the call from the Mac, or explicitly chose Mac audio mid-call.
    private var macAudioCallID: String?
    private var macAnswerRequestID: String?
    private var macAnswerAcceptedAt: Date?
    private var macAnswerAcceptedNumber = ""
    private let cameraDecodeLock = NSLock()
    private var cameraDecodeInFlight = false
    private let cameraDecodeQueue = DispatchQueue(label: "kitbridge.phone-camera.decode", qos: .userInteractive)
    private var lastPhoneMicLevelAt = Date.distantPast
    private var macContactsByDigits: [String: String] = [:]
    var audioInput: Pipe?
    var alertsOff = false // macOS notifications for Kitbridge are turned off
    // Alerts already shown, kept across restarts so a reconnect's catch-up never re-shows ones you cleared.
    // Stored as id → "HMAC-SHA256(pairing key, content)|time": keyed fingerprints, never text, and not guessable without the key.
    let seenFile = dir.appendingPathComponent("seen.json")
    lazy var seen: [String: String] = (try? JSONDecoder().decode([String: String].self, from: Data(contentsOf: seenFile))) ?? [:]
    func fingerprint(_ s: String) -> String { HMAC<SHA256>.authenticationCode(for: Data(s.utf8), using: key).map { String(format: "%02x", $0) }.joined() }
    func remember(_ id: String, _ content: String?) {
        seen[id] = content.map { "\(fingerprint($0))|\(Int(Date().timeIntervalSince1970))" }
        if seen.count > 1000 { // keep the newest 500
            let keep = seen.sorted { ($0.value.split(separator: "|").last ?? "") > ($1.value.split(separator: "|").last ?? "") }.prefix(500)
            seen = Dictionary(uniqueKeysWithValues: keep.map { ($0.key, $0.value) })
        }
        try? JSONEncoder().encode(seen).write(to: seenFile, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: seenFile.path) // owner-only, like key.hex
    }
    let pb = NSPasteboard.general
    lazy var lastChange = pb.changeCount
    var syncClipboard = UserDefaults.standard.object(forKey: "clip") as? Bool ?? true

    func dashboardEntries() -> [PhoneContactEntry] {
        phoneContactsByDigits.map { key, value in
            PhoneContactEntry(key: key, name: value.name, dial: value.dial,
                              photo: value.photo.flatMap { Data(base64Encoded: $0) }.flatMap(NSImage.init(data:)))
        }
    }

    func applicationDidFinishLaunching(_ n: Notification) {
        item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        loadMacContacts()
        loadPhoneContactsCache()
        loadDashboardHistory()
        updateDashboard()
        let center = UNUserNotificationCenter.current()
        center.delegate = self
        center.getDeliveredNotifications { [weak self] delivered in
            let items = delivered.compactMap { notification -> KitbridgeNotification? in
                let c = notification.request.content
                let app = c.subtitle
                guard !app.isEmpty else { return nil }
                return KitbridgeNotification(id: notification.request.identifier, app: app, title: c.title, text: c.body, receivedAt: notification.date)
            }
            DispatchQueue.main.async { self?.dashboard.notifications = Array(items.sorted { $0.receivedAt > $1.receivedAt }.prefix(100)) }
        }
        // "Reply" text field on message notifications that the phone says can be answered.
        let reply = UNTextInputNotificationAction(identifier: "REPLY", title: "Reply", options: [],
                                                  textInputButtonTitle: "Send", textInputPlaceholder: "Message")
        center.setNotificationCategories([UNNotificationCategory(identifier: "reply", actions: [reply], intentIdentifiers: [], options: [])])
        center.requestAuthorization(options: [.alert, .sound]) { [weak self] _, _ in self?.checkAlerts() }

        let distributed = DistributedNotificationCenter.default()
        distributed.addObserver(self, selector: #selector(macScreenLocked(_:)),
                                name: Notification.Name("com.apple.screenIsLocked"), object: nil,
                                suspensionBehavior: .deliverImmediately)
        distributed.addObserver(self, selector: #selector(macScreenUnlocked(_:)),
                                name: Notification.Name("com.apple.screenIsUnlocked"), object: nil,
                                suspensionBehavior: .deliverImmediately)

        let p = NWParameters.tcp
        (p.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options)?.noDelay = true
        listener = try! NWListener(using: p, on: 47811) // fixed port: the phone can reconnect without discovery
        listener.service = NWListener.Service(name: Host.current().localizedName ?? "Mac", type: "_phonebridge._tcp")
        listener.newConnectionHandler = { [unowned self] c in
            // At most 8 strangers at once. When full, the oldest is evicted rather than the newcomer
            // refused, so a flood can't lock the real phone out.
            if pending.count >= 8 { drop(pending[0]) }
            let s = Session(c)
            log("TCP connection from \(c.endpoint)")
            pending.append(s)
            c.start(queue: .main); read(s)
            // Strangers get 5 s to complete the handshake, then they're gone.
            DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [unowned self] in if !s.authed { drop(s) } }
        }
        listener.start(queue: .main)

        // The phone broadcasts "KB?1" when it can't reach its remembered address; we answer "KB!1".
        // Bonjour stays on too, but Samsung phones often filter its multicast. Pairing is still
        // checked by the encrypted handshake, so answering reveals nothing.
        finder = try? NWListener(using: .udp, on: 47811)
        finder?.newConnectionHandler = { [unowned self] c in
            c.start(queue: .main)
            c.receiveMessage { [unowned self] d, _, _, _ in
                // "KB?1" + 16-byte challenge → "KB!1" + HMAC(pairing key, "kb-discover" + challenge), first 16 bytes.
                // Only the paired Mac can answer correctly, so nobody else on the Wi-Fi can pose as it.
                guard let d, d.count == 20, d.starts(with: Data("KB?1".utf8)) else {
                    log("discovery: ignored \(d?.count ?? 0)-byte message"); return c.cancel()
                }
                let proof = Data(HMAC<SHA256>.authenticationCode(for: Data("kb-discover".utf8) + d.dropFirst(4), using: key)).prefix(16)
                log("discovery request from \(c.endpoint)")
                c.send(content: Data("KB!1".utf8) + proof, completion: .contentProcessed { _ in c.cancel() })
            }
        }
        finder?.start(queue: .main)

        Timer.scheduledTimer(withTimeInterval: 0.25, repeats: true) { [unowned self] _ in pollClipboard() }
        Timer.scheduledTimer(withTimeInterval: 10, repeats: true) { [unowned self] _ in send(["t": "ping"]) } // keeps a locked phone's link alive (it gives up after 25 s of silence)
        Timer.scheduledTimer(withTimeInterval: 30, repeats: true) { [weak self] _ in
            self?.ensureUSBReverseTunnel()
        }
        ensureUSBReverseTunnel()
        Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { [unowned self] _ in checkAlerts() } // notices when you turn alerts on
        refresh()
        DispatchQueue.main.async { [weak self] in self?.showMainWindow() }
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        if flag { return false }
        DispatchQueue.main.async { [weak self] in self?.showMainWindow() }
        return true
    }

    @objc private func macScreenLocked(_ notification: Notification) {
        observedMacLockState = "locked"
        UserDefaults.standard.set("locked", forKey: "lastObservedMacLockState")
        log("Mac screen locked")
        send(["t": "mac.state", "state": "locked", "at": Date().timeIntervalSince1970])
    }

    @objc private func macScreenUnlocked(_ notification: Notification) {
        observedMacLockState = "unlocked"
        UserDefaults.standard.set("unlocked", forKey: "lastObservedMacLockState")
        let at = Date().timeIntervalSince1970
        log("Mac screen unlocked")
        send(["t": "mac.unlocked", "at": at, "method": "unknown"])
    }

    private func handleMacLockRequest() {
        let (ok, message) = requestImmediateMacLock()
        log("remote Mac lock request: \(message)")
        send(["t": "mac.lockResult", "ok": ok, "message": message])
    }

    func windowWillClose(_ notification: Notification) {
        guard let window = notification.object as? NSWindow, window === mainWindow else { return }
        log("main window closed by AppKit")
        mainWindow = nil
    }

    /// The red close control hides the dashboard but leaves its SwiftUI tree alive. This app is
    /// menu-bar resident, so closing its only document window should not tear down and recreate
    /// the hosting view or ask macOS to restore it after a crash.
    func windowShouldClose(_ sender: NSWindow) -> Bool {
        guard sender === mainWindow else { return true }
        sender.orderOut(nil)
        NSApp.setActivationPolicy(.accessory)
        return false
    }

    func showMainWindow() {
        // Show a Dock icon while the dashboard is open. Once it is closed, keep the
        // menu-bar service running without leaving a Dock icon or running indicator.
        NSApp.setActivationPolicy(.regular)
        if let mainWindow {
            mainWindow.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 960, height: 700),
                              styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
        window.title = "LumaLink"
        window.appearance = NSAppearance(named: .darkAqua)
        window.titlebarAppearsTransparent = true
        window.backgroundColor = NSColor(srgbRed: 0.052, green: 0.077, blue: 0.14, alpha: 1)
        window.identifier = NSUserInterfaceItemIdentifier("kitbridge.main")
        window.isRestorable = false
        window.isReleasedWhenClosed = false
        window.delegate = self
        window.minSize = NSSize(width: 780, height: 600)
        window.contentView = NSHostingView(rootView: KitbridgeDashboard(
            model: dashboard, call: call,
            onSync: { [weak self] in self?.syncPhoneContacts() },
            onAudio: { [weak self] in self?.toggleCallAudio() },
            onRoute: { [weak self] route in self?.setCallAudioRoute(route) },
            onClipboard: { [weak self] in self?.toggleClip() },
            onNumber: { [weak self] number, addingCall in self?.placeNumberFromPad(number, addingToCall: addingCall) },
            onContactCall: { [weak self] entry in self?.confirmContactDial(entry.dial, name: entry.name) },
            onCallAction: { [weak self] action in self?.callAct(action) },
            onClearNotifications: { [weak self] in self?.clearNotifications() },
            onClearRecents: { [weak self] in self?.clearRecents() },
            onCallRecent: { [weak self] number in self?.placeNumberFromPad(number) },
            onTogglePhoneMic: { [weak self] in self?.toggleMutePhoneMic() },
            onSetupWirelessCallAudio: { [weak self] in self?.setupWirelessCallAudio() }
        ))
        window.center(); mainWindow = window
        NSApp.activate(ignoringOtherApps: true); window.makeKeyAndOrderFront(nil)
    }

    // MARK: menu

    func refresh() {
        updateDashboard()
        let onCall = callPanel != nil
        item.button?.image = NSImage(systemSymbolName: onCall ? "phone.fill" : conn == nil ? "iphone.slash" : "iphone.radiowaves.left.and.right",
                                     accessibilityDescription: "LumaLink")
        item.button?.contentTintColor = onCall ? .systemGreen : nil
        let m = NSMenu()
        // Avoid a default keyboard-selected row: it creates the large blue
        // focus wash as soon as the menu opens.
        let open = m.addItem(withTitle: "Open LumaLink", action: #selector(openMainWindow), keyEquivalent: "")
        open.image = NSImage(systemSymbolName: "macwindow", accessibilityDescription: nil)
        open.attributedTitle = NSAttributedString(string: "Open LumaLink", attributes: [.font: NSFont.systemFont(ofSize: 14, weight: .semibold), .foregroundColor: NSColor.labelColor])
        let card = NSMenuItem()
        let host = NSHostingView(rootView: DeviceCard(name: phone.isEmpty ? "Phone" : phone, connected: conn != nil,
                                                      battery: battery, charging: charging, onCall: callPanel != nil, version: phoneVersion))
        host.frame = NSRect(x: 0, y: 0, width: 300, height: 52)
        card.view = host
        m.addItem(card)
        m.addItem(.separator())
        let contactCall = m.addItem(withTitle: "Call a Contact…", action: #selector(showContactPicker), keyEquivalent: "")
        contactCall.image = NSImage(systemSymbolName: "person.crop.circle", accessibilityDescription: nil)
        contactCall.isEnabled = conn != nil && !phoneContactsByDigits.isEmpty
        let dial = m.addItem(withTitle: "Call a Number…", action: #selector(askNumber), keyEquivalent: "")
        dial.image = NSImage(systemSymbolName: "phone", accessibilityDescription: nil)
        dial.isEnabled = conn != nil
        let def = m.addItem(withTitle: "Use LumaLink for Phone Links", action: #selector(claimTel), keyEquivalent: "")
        def.state = NSWorkspace.shared.urlForApplication(toOpen: URL(string: "tel:1")!)?.lastPathComponent == "Kitbridge.app" ? .on : .off
        m.addItem(.separator())
        if let ip = localIPv4() {
            let code = m.addItem(withTitle: "Connect code: \(ip.split(separator: ".").last ?? "")   (\(ip))", action: nil, keyEquivalent: "")
            code.toolTip = "If your phone can't find this Mac, open Kitbridge on the phone → Enter Mac code."
        }
        let macAudio = m.addItem(withTitle: "Use Mac microphone and speakers for calls", action: #selector(toggleCallAudio), keyEquivalent: "")
        macAudio.state = callAudioEnabled ? .on : .off
        m.addItem(withTitle: "Sync contacts from phone now", action: #selector(syncPhoneContacts), keyEquivalent: "").isEnabled = conn != nil
        if alertsOff { m.addItem(withTitle: "⚠ Turn on notifications…", action: #selector(openAlertSettings), keyEquivalent: "") }
        m.addItem(.separator())
        m.addItem(withTitle: "Quit", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        // Give the native menu a more intentional glass hierarchy: accent the
        // primary action, soften utility rows, and keep status text legible.
        for row in m.items where row.isSeparatorItem == false {
            if row.attributedTitle == nil {
                row.attributedTitle = NSAttributedString(string: row.title, attributes: [.font: NSFont.systemFont(ofSize: 14, weight: .medium), .foregroundColor: NSColor.labelColor])
            }
        }
        m.appearance = NSAppearance(named: .darkAqua)
        m.items.forEach { if $0.action != #selector(NSApplication.terminate(_:)) { $0.target = self } }
        item.menu = m
    }

    private func updateDashboard() {
        dashboard.connected = conn != nil
        dashboard.phone = phone
        dashboard.battery = battery
        dashboard.charging = charging
        dashboard.contacts = dashboardEntries()
        dashboard.audioRoute = callAudioRoute
        dashboard.audioEnabled = callAudioEnabled
        dashboard.macMicMuted = macMicMuted
        dashboard.clipboardEnabled = syncClipboard
        dashboard.mutePhoneMicForMacAudio = UserDefaults.standard.object(forKey: "mutePhoneMicForMacAudio") as? Bool ?? true
    }

    private func receivePhoneCameraFrame(_ message: [String: Any]) {
        guard let encoded = message["jpg"] as? String else { return }
        cameraDecodeLock.lock()
        guard !cameraDecodeInFlight else { cameraDecodeLock.unlock(); return }
        cameraDecodeInFlight = true
        cameraDecodeLock.unlock()
        let rotation = (message["rotation"] as? Int ?? 0) % 360
        let facing = message["facing"] as? String ?? "rear"
        let quality = message["quality"] as? String ?? "720p"
        cameraDecodeQueue.async { [weak self] in
            let image = Data(base64Encoded: encoded).flatMap(NSImage.init(data:))
            DispatchQueue.main.async {
                guard let self else { return }
                self.cameraDecodeLock.lock(); self.cameraDecodeInFlight = false; self.cameraDecodeLock.unlock()
                guard let image else { return }
                self.dashboard.phoneCameraFrame = image
                self.dashboard.phoneCameraRotation = rotation
                self.dashboard.phoneCameraFacing = facing
                self.dashboard.phoneCameraQuality = quality
                self.dashboard.phoneCameraActive = true
            }
        }
    }

    private func receivePhoneMicrophone(_ message: [String: Any]) {
        guard let encoded = message["pcm"] as? String,
              let pcm = Data(base64Encoded: encoded), pcm.count >= 2 else { return }
        let now = Date()
        guard now.timeIntervalSince(lastPhoneMicLevelAt) >= 0.04 else { return }
        lastPhoneMicLevelAt = now
        let bytes = [UInt8](pcm)
        var sum = 0.0, count = 0
        for i in stride(from: 0, to: bytes.count - 1, by: 2) {
            let raw = UInt16(bytes[i]) | (UInt16(bytes[i + 1]) << 8)
            let sample = Double(Int16(bitPattern: raw)) / 32768.0
            sum += sample * sample; count += 1
        }
        dashboard.phoneMicLevel = count > 0 ? min(1, (sum / Double(count)).squareRoot()) : 0
    }

    private func loadDashboardHistory() {
        if let data = try? Data(contentsOf: notificationsFile), let items = try? JSONDecoder().decode([KitbridgeNotification].self, from: data) {
            dashboard.notifications = items
        }
        if let data = try? Data(contentsOf: recentCallsFile), let items = try? JSONDecoder().decode([RecentCallEntry].self, from: data) {
            dashboard.recentCalls = items
        }
    }

    private func saveDashboardHistory() {
        if let data = try? JSONEncoder().encode(dashboard.notifications) { try? data.write(to: notificationsFile, options: .atomic) }
        if let data = try? JSONEncoder().encode(dashboard.recentCalls) { try? data.write(to: recentCallsFile, options: .atomic) }
    }

    func clearNotifications() {
        UNUserNotificationCenter.current().removeAllDeliveredNotifications()
        dashboard.notifications = []
        saveDashboardHistory()
    }

    func clearRecents() {
        dashboard.recentCalls = []
        saveDashboardHistory()
        send(["t": "history_clear", "kind": "calls"])
    }

    private func recordRecentCall(number: String, direction: String, name: String? = nil) {
        let digits = number.filter(\.isNumber)
        let resolvedName = name ?? phoneContactName(for: number) ?? macContactName(for: number) ?? number
        guard !digits.isEmpty else { return }
        let item = RecentCallEntry(id: UUID().uuidString, name: resolvedName, number: number, direction: direction, date: Date())
        dashboard.recentCalls.insert(item, at: 0)
        dashboard.recentCalls = Array(dashboard.recentCalls.prefix(50))
        saveDashboardHistory()
    }

    private func receiveRecentCalls(_ raw: Any?, source: String? = nil) {
        guard let array = raw as? [[String: Any]] else { return }
        let items: [RecentCallEntry] = array.compactMap { item in
            guard let timestamp = item["t"] as? Double else { return nil }
            let number = item["number"] as? String ?? ""
            let name = item["name"] as? String ?? item["title"] as? String ?? item["app"] as? String ?? number
            let date = Date(timeIntervalSince1970: timestamp / 1000)
            let id = "phone-\(Int(timestamp))-\(number)"
            return RecentCallEntry(id: id, name: phoneContactName(for: number) ?? name, number: number, direction: item["direction"] as? String ?? "incoming", date: date)
        }
        if source == "phone" {
            dashboard.recentCalls = Array(items.sorted { $0.date > $1.date }.prefix(50))
        } else {
            dashboard.recentCalls = Array((dashboard.recentCalls.filter { $0.direction == "outgoing" } + items)
                .sorted { $0.date > $1.date }.prefix(50))
        }
        saveDashboardHistory()
    }

    private func storeNotification(_ item: KitbridgeNotification) {
        // Link frames arrive on the session's background queue. Keep all
        // ObservableObject mutations on the main queue so SwiftUI reliably
        // refreshes the Notifications screen (and avoid publishing from a
        // background thread, which can be dropped or crash in debug builds).
        let update = { [weak self] in
            guard let self else { return }
            self.dashboard.notifications.removeAll { $0.id == item.id }
            self.dashboard.notifications.insert(item, at: 0)
            self.dashboard.notifications = Array(self.dashboard.notifications.prefix(100))
            self.saveDashboardHistory()
        }
        if Thread.isMainThread { update() } else { DispatchQueue.main.async(execute: update) }
    }

    private func removeStoredNotification(_ id: String) {
        let update = { [weak self] in
            guard let self else { return }
            self.dashboard.notifications.removeAll { $0.id == id }
            self.saveDashboardHistory()
        }
        if Thread.isMainThread { update() } else { DispatchQueue.main.async(execute: update) }
    }

    @objc func openMainWindow() { showMainWindow() }

    func checkAlerts() {
        UNUserNotificationCenter.current().getNotificationSettings { s in
            DispatchQueue.main.async { [self] in
                let off = s.authorizationStatus != .authorized
                guard off != alertsOff || item.menu == nil else { return }
                log("macOS notifications " + (off ? "NOT allowed (status \(s.authorizationStatus.rawValue))" : "allowed"))
                alertsOff = off; refresh()
            }
        }
    }

    /// Load names and phone digits from the Mac's Contacts database into a private local cache.
    /// Contact contents are not written to Kitbridge logs or synced to the phone.
    func loadMacContacts() {
        let store = CNContactStore()
        let status = CNContactStore.authorizationStatus(for: .contacts)
        if status == .notDetermined {
            store.requestAccess(for: .contacts) { [weak self] granted, _ in
                guard granted else { return }
                self?.readMacContacts(store)
            }
        } else if status == .authorized {
            readMacContacts(store)
        }
    }

    private func readMacContacts(_ store: CNContactStore) {
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let keys = [CNContactGivenNameKey, CNContactFamilyNameKey, CNContactOrganizationNameKey,
                        CNContactPhoneNumbersKey] as [CNKeyDescriptor]
            let request = CNContactFetchRequest(keysToFetch: keys)
            var cache: [String: String] = [:]
            do {
                try store.enumerateContacts(with: request) { contact, _ in
                    // CNContactFormatter can inspect fields that were not requested and throw
                    // CNPropertyNotFetchedException. Compose from the fetched fields directly.
                    let parts = [contact.givenName, contact.familyName].filter { !$0.isEmpty }
                    let fullName = parts.joined(separator: " ")
                    let name = fullName.isEmpty ? contact.organizationName : fullName
                    guard !name.isEmpty else { return }
                    for phone in contact.phoneNumbers {
                        let digits = phone.value.stringValue.filter(\.isNumber)
                        if digits.count >= 7 { cache[digits] = name }
                    }
                }
                DispatchQueue.main.async {
                    guard let self else { return }
                    self.macContactsByDigits = cache
                    log("Mac Contacts loaded: \(cache.count) phone entries")
                    if !self.call.dialedNumber.isEmpty { self.applyCachedContactName(for: self.call.dialedNumber) }
                }
            } catch {
                log("Mac Contacts load failed: \(error.localizedDescription)")
            }
        }
    }

    private func applyCachedContactName(for number: String) {
        let digits = number.filter(\.isNumber)
        guard !digits.isEmpty else { return }
        let name = macContactsByDigits[digits] ?? macContactsByDigits.first(where: { key, _ in
            min(key.count, digits.count) >= 7 && (key.hasSuffix(digits) || digits.hasSuffix(key))
        })?.value
        if let name { call.name = name }
    }

    private func phoneContactName(for number: String) -> String? {
        phoneContactRecord(for: number)?.name
    }

    private func phoneContactRecord(for number: String) -> PhoneContactRecord? {
        let digits = number.filter(\.isNumber)
        guard !digits.isEmpty else { return nil }
        return phoneContactsByDigits[digits] ?? phoneContactsByDigits.first(where: { key, _ in
            min(key.count, digits.count) >= 7 && (key.hasSuffix(digits) || digits.hasSuffix(key))
        })?.value
    }

    private func phoneContactPhoto(for number: String) -> NSImage? {
        guard let encoded = phoneContactRecord(for: number)?.photo,
              let data = Data(base64Encoded: encoded) else { return nil }
        return NSImage(data: data)
    }

    private func macContactName(for number: String) -> String? {
        let digits = number.filter(\.isNumber)
        guard !digits.isEmpty else { return nil }
        return macContactsByDigits[digits] ?? macContactsByDigits.first(where: { key, _ in
            min(key.count, digits.count) >= 7 && (key.hasSuffix(digits) || digits.hasSuffix(key))
        })?.value
    }

    private func loadPhoneContactsCache() {
        guard let data = try? Data(contentsOf: phoneContactsFile) else { return }
        if let cache = try? JSONDecoder().decode([String: PhoneContactRecord].self, from: data) {
            phoneContactsByDigits = cache
        } else if let oldCache = try? JSONDecoder().decode([String: String].self, from: data) {
            phoneContactsByDigits = oldCache.mapValues { PhoneContactRecord(name: $0, dial: "") }
        }
        log("Phone contact cache loaded: \(phoneContactsByDigits.count) phone entries")
    }

    private func savePhoneContactsCache() {
        guard let data = try? JSONEncoder().encode(phoneContactsByDigits) else { return }
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try? data.write(to: phoneContactsFile, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: phoneContactsFile.path)
    }

    private func receivePhoneContacts(_ j: [String: Any]) {
        if j["reset"] as? Bool == true { phoneContactsSyncBuffer = [:]; receivingPhoneContacts = true }
        guard receivingPhoneContacts else { return }
        for item in j["items"] as? [[String: String]] ?? [] {
            let digits = (item["number"] ?? "").filter(\.isNumber)
            let name = (item["name"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let dial = (item["dial"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let photo = item["photo"]
            if digits.count >= 7 && !name.isEmpty {
                phoneContactsSyncBuffer[digits] = PhoneContactRecord(name: name, dial: dial.isEmpty ? digits : dial, photo: photo)
            }
        }
        guard j["done"] as? Bool == true else { return }
        receivingPhoneContacts = false
        phoneContactsByDigits = phoneContactsSyncBuffer
        phoneContactsSyncBuffer = [:]
        savePhoneContactsCache()
        log("Phone contacts synced: \(phoneContactsByDigits.count) phone entries")
        if !call.callerNumber.isEmpty, let name = phoneContactName(for: call.callerNumber) { call.name = name }
        if call.photo == nil { call.photo = phoneContactPhoto(for: call.callerNumber) }
        refresh()
    }

    @objc func syncPhoneContacts() { send(["t": "sync_contacts"]) }

    @objc func clearPhoneContacts() {
        phoneContactsByDigits = [:]; phoneContactsSyncBuffer = [:]; receivingPhoneContacts = false
        try? FileManager.default.removeItem(at: phoneContactsFile)
        log("Phone contact cache cleared")
        refresh()
    }

    @objc func showContactPicker() {
        // Menu actions run inside AppKit's menu tracking loop. Creating and
        // activating a second window from that callback can corrupt the
        // autorelease pool on newer macOS releases. Leave the menu callback
        // before presenting the picker.
        DispatchQueue.main.async { [weak self] in
            self?.presentContactPicker()
        }
    }

    private func presentContactPicker() {
        guard conn != nil else { return notice("Your phone isn't connected", "Connect Kitbridge to your phone before placing a call.") }
        let entries = dashboardEntries()
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
        guard !entries.isEmpty else { return notice("Contacts aren't synced yet", "Open the Kitbridge phone app and turn on Sync contacts to Mac.") }
        if let contactPickerWindow { contactPickerWindow.makeKeyAndOrderFront(nil); NSApp.activate(ignoringOtherApps: true); return }
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 460, height: 580),
                              styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
        window.title = "Kitbridge Contacts"
        window.contentView = NSHostingView(rootView: PhoneContactPicker(entries: entries) { [weak self] entry in
            // Don't close and release the hosting window while SwiftUI is still
            // dispatching this button action. AppKit may otherwise tear down the
            // active view tree before its event callback has unwound.
            let number = entry.dial
            let name = entry.name
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                guard let picker = self.contactPickerWindow else { return }
                picker.orderOut(nil)
                self.contactPickerWindow = nil
                picker.contentView = nil
                self.confirmContactDial(number, name: name)
            }
        })
        window.center(); contactPickerWindow = window
        NSApp.activate(ignoringOtherApps: true); window.makeKeyAndOrderFront(nil)
    }

    /// Saved contacts share the same dialing implementation as direct number calls.
    func confirmContactDial(_ number: String, name: String) {
        guard conn != nil else { return notice("Your phone isn't connected", "Reconnect Kitbridge before placing a call.") }
        guard number.range(of: #"^\+?[0-9 ().\-]{3,32}$"#, options: .regularExpression) != nil else {
            return notice("This contact has an invalid number", "Choose another number saved for this contact.")
        }
        log("contact call requested: \(name)")
        placeCall(number)
    }
    @objc func openAlertSettings() {
        NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.Notifications-Settings.extension")!)
    }

    // MARK: calls

    func showCall(_ j: [String: Any]) {
        guard let id = j["id"] as? String else { return }
        let state = j["state"] as? String ?? "ringing"
        if state == "ended" {
            if id == call.id || call.app == "Phone" { closeCall() }
            return
        }
        let incomingApp = j["app"] as? String ?? "Phone"
        let incomingNumber = j["number"] as? String ?? ""
        let acceptedAnswerMatches = state == "active" && incomingApp == "Phone" &&
            macAnswerAcceptedAt.map { Date().timeIntervalSince($0) < 30 } == true &&
            (macAnswerAcceptedNumber.isEmpty || incomingNumber.isEmpty ||
             macAnswerAcceptedNumber.filter(\.isNumber) == incomingNumber.filter(\.isNumber))
        let previousID = call.id
        let previousState = call.state
        let wasStartedFromMac = previousID == macOutgoingCallID ||
            macAudioCallID == macOutgoingCallID || macAudioCallID == id
        let becameActive = state == "active" && (previousID != id || previousState != "active")
        let dialedNumber = previousID == macOutgoingCallID ? call.dialedNumber : ""
        if previousID == macOutgoingCallID, macAudioCallID == macOutgoingCallID {
            macAudioCallID = id
        }
        if call.id != id { call.pending = ""; call.audioLevel = 0 }
        call.id = id; call.state = state
        call.dialedNumber = dialedNumber
        call.app = incomingApp
        let reportedName = j["name"] as? String ?? "Unknown"
        call.callerNumber = j["number"] as? String ?? ""
        let reportedDigits = reportedName.filter(\.isNumber)
        let inferredNumber = call.callerNumber.isEmpty && (7...15).contains(reportedDigits.count) ? reportedName : call.callerNumber
        let normalizedNameNumber = reportedName.replacingOccurrences(of: "[^0-9]", with: "", options: .regularExpression)
        let normalizedDialedNumber = dialedNumber.replacingOccurrences(of: "[^0-9]", with: "", options: .regularExpression)
        let genericName = ["phone", "unknown", "unknown caller", "incoming call", call.app.lowercased()].contains(reportedName.lowercased()) ||
            (!normalizedDialedNumber.isEmpty && normalizedNameNumber == normalizedDialedNumber)
        if let contactName = phoneContactName(for: inferredNumber) ?? macContactName(for: inferredNumber) { call.name = contactName }
        else if !genericName && normalizedNameNumber.count < 7 { call.name = reportedName }
        else if !inferredNumber.isEmpty { call.name = inferredNumber }
        else if genericName && dialedNumber.isEmpty { call.name = call.app }
        call.can = j["can"] as? [String] ?? []
        call.advancedControls = j["advanced"] as? Bool ?? false
        call.held = j["held"] as? Bool ?? (state == "holding")
        if call.held { call.audioLive = false; call.audioLevel = 0 }
        if let b = j["photo"] as? String, let d = Data(base64Encoded: b) { call.photo = NSImage(data: d) }
        else if call.photo == nil { call.photo = phoneContactPhoto(for: inferredNumber) }
        if call.state == "active" || call.state == "holding" {
            call.pending = ""
            if call.since == nil, let ms = j["since"] as? Double, ms > 0 { call.since = Date(timeIntervalSince1970: ms / 1000) }
            else if call.since == nil { call.since = Date() }
        } else { call.since = nil }
        log("call \(state) from \(call.app); shape \((j["shape"] as? [String: Any]).flatMap { try? JSONSerialization.data(withJSONObject: $0) }.map { String(decoding: $0, as: UTF8.self) } ?? "-")")
        if call.state == "ringing" { startRing() } else { stopRing() }
        // Android may report the notification's ringing call ID, then report
        // the active SIM call under its Telecom ID. Correlate the acknowledged
        // Mac answer by caller number and only start Mac audio after Android
        // confirms that the call is actually active.
        if acceptedAnswerMatches {
            macAnswerAcceptedAt = nil
            macAnswerAcceptedNumber = ""
            macAudioCallID = id
            call.audioStatus = "Connecting Mac audio…"
        }
        // Choose the audio destination once as the call becomes active. Keep a
        // Mac-placed call on the Mac; calls started on the handset stay on its
        // normal earpiece unless the user changes the route during the call.
        if becameActive {
            setCallAudioRoute((wasStartedFromMac || acceptedAnswerMatches) ? "mac" : "earpiece")
        }
        if call.state == "active", macAudioCallID == id, callAudioRoute == "mac" {
            if audioProcess == nil {
                audioRetryCount = 0
                audioRetryWorkItem?.cancel()
                startCallAudio()
            }
            send(["t": "call_audio_route", "route": callAudioRoute])
        } else if call.state == "active", macAudioCallID != id {
            call.audioLive = false
            call.audioLevel = 0
            call.audioStatus = "Call audio stays on your phone"
        }
        presentCallPanel()
    }

    private func presentCallPanel() {
        if callPanel != nil { return }
        if let old = shownPanel {
            old.alphaValue = 1; old.orderFrontRegardless(); callPanel = old; refresh(); return
        }
        let p = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 620, height: 92), styleMask: [.borderless, .nonactivatingPanel],
                        backing: .buffered, defer: false)
        p.isOpaque = false; p.backgroundColor = .clear; p.hasShadow = false
        p.identifier = NSUserInterfaceItemIdentifier("kitbridge-call-panel")
        p.level = .statusBar; p.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        p.isMovable = true
        p.isMovableByWindowBackground = true
        let v = MovableHostingView(rootView: CallView(m: call, dashboard: dashboard,
                                                 act: { [weak self] a in self?.callAct(a) },
                                                 toggleMic: { [weak self] in self?.toggleMacMic() }))
        v.movesWindowWithMouseDown = true
        p.contentView = v
        let size = v.fittingSize
        if let f = NSScreen.main?.visibleFrame {
            p.setFrame(NSRect(x: f.maxX - size.width - 14, y: f.maxY - size.height - 10, width: size.width, height: size.height), display: true)
        }
        // Keep the call panel visible even when Kitbridge is running as a background
        // accessory. Window alpha animations can remain at zero until the app is
        // activated, which makes an otherwise live call panel appear missing.
        p.alphaValue = 1
        p.orderFrontRegardless()
        callPanel = p; shownPanel = p; refresh()
    }

    func callAct(_ a: String) {
        if a == "addcall" {
            NSApp.activate(ignoringOtherApps: true)
            NSApp.windows.first(where: { $0.identifier?.rawValue != "kitbridge-call-panel" })?.makeKeyAndOrderFront(nil)
            NotificationCenter.default.post(name: Notification.Name("KitbridgeAddCall"), object: nil)
            return
        }
        if a == "keypad" {
            NSApp.activate(ignoringOtherApps: true)
            NSApp.windows.first(where: { $0.identifier?.rawValue != "kitbridge-call-panel" })?.makeKeyAndOrderFront(nil)
            NotificationCenter.default.post(name: Notification.Name("KitbridgeShowKeypad"), object: nil)
            return
        }
        if a == "record" {
            toggleCallRecording()
            return
        }
        if a == "answer" { macAnswerRequestID = call.id }
        stopRing()
        if a.hasPrefix("dtmf:") {
            let digit = String(a.dropFirst(5))
            send(["t": "callact", "id": call.id, "act": "dtmf", "digit": digit])
            return
        }
        call.pending = a == "answer" ? "Answering on your phone…" : a == "decline" ? "Declining…" : a == "hold" ? "Putting call on hold…" : a == "unhold" ? "Resuming call…" : a == "merge" ? "Merging calls…" : "Ending…"
        if call.id == macOutgoingCallID && a == "hangup" {
            endCurrentPhoneCallOverADB { [weak self] ok in
                guard let self else { return }
                if ok { self.closeCall() }
                else { self.call.pending = "Couldn't reach the phone to end the call" }
            }
            return
        }
        send(["t": "callact", "id": call.id, "act": a])
        if ["hangup", "decline"].contains(a) { DispatchQueue.main.asyncAfter(deadline: .now() + 2) { [weak self] in self?.closeCall() } }
    }

    private func toggleCallRecording() {
        guard let input = audioInput, call.audioLive, callAudioRoute == "mac" else {
            call.audioStatus = "Recording needs an active call routed to this Mac"
            return
        }
        if call.recording {
            try? input.fileHandleForWriting.write(contentsOf: Data("record-stop\n".utf8))
            call.audioStatus = "Finishing recording…"
            return
        }
        let consent = NSAlert()
        consent.messageText = "Record this call?"
        consent.informativeText = "Kitbridge will save both sides of the call as a WAV file on this Mac. Tell everyone on the call and get their consent before recording."
        consent.addButton(withTitle: "Continue")
        consent.addButton(withTitle: "Cancel")
        guard consent.runModal() == .alertFirstButtonReturn else { return }
        let panel = NSSavePanel()
        panel.allowedContentTypes = [.wav]
        panel.nameFieldStringValue = "Kitbridge Call \(Date().formatted(date: .numeric, time: .shortened)).wav"
        panel.directoryURL = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
        guard panel.runModal() == .OK, let url = panel.url else { return }
        try? input.fileHandleForWriting.write(contentsOf: Data("record-start \(url.path)\n".utf8))
        call.audioStatus = "Starting call recording…"
    }

    /// End a Mac-initiated call without requiring a new phone app build. ADB's end-call key
    /// is sent only when exactly one authorized Android device is connected.
    private func runADBOnConnectedPhone(_ args: [String], completion: @escaping (Bool, String) -> Void) {
        let preferredSerial = phoneADBAddress
        DispatchQueue.global(qos: .userInitiated).async {
            let candidates = ["/opt/homebrew/bin/adb", "/usr/local/bin/adb", "/opt/homebrew/share/android-commandlinetools/platform-tools/adb"]
            guard let adb = candidates.first(where: { FileManager.default.isExecutableFile(atPath: $0) }) else {
                return DispatchQueue.main.async { completion(false, "") }
            }
            func run(_ args: [String]) -> (Int32, String) {
                let p = Process(), out = Pipe()
                p.executableURL = URL(fileURLWithPath: adb); p.arguments = args
                p.standardOutput = out; p.standardError = out
                do { try p.run(); p.waitUntilExit() } catch { return (-1, "") }
                return (p.terminationStatus, String(data: out.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? "")
            }
            let (status, list) = run(["devices"])
            let devices = list.split(whereSeparator: \.isNewline).compactMap { line -> String? in
                let fields = line.split(whereSeparator: \.isWhitespace)
                return fields.count > 1 && fields[1] == "device" ? String(fields[0]) : nil
            }
            let serial: String?
            if let preferred = preferredSerial, devices.contains(preferred) { serial = preferred }
            else if devices.count == 1 { serial = devices[0] }
            else { serial = nil }
            guard status == 0, let serial else { return DispatchQueue.main.async { completion(false, "") } }
            let (result, output) = run(["-s", serial] + args)
            DispatchQueue.main.async { completion(result == 0, output) }
        }
    }

    /// Keep call audio's ADB reverse tunnel available when a USB-connected phone reconnects.
    /// The encrypted phone-to-Mac link still prefers Wi-Fi and is unaffected by ADB routing.
    private func ensureUSBReverseTunnel() {
        let preferredSerial = phoneADBAddress
        DispatchQueue.global(qos: .utility).async {
            let candidates = ["/opt/homebrew/bin/adb", "/usr/local/bin/adb", "/opt/homebrew/share/android-commandlinetools/platform-tools/adb"]
            guard let adb = candidates.first(where: { FileManager.default.isExecutableFile(atPath: $0) }) else { return }
            func run(_ args: [String]) -> (Int32, String) {
                let p = Process(), out = Pipe()
                p.executableURL = URL(fileURLWithPath: adb); p.arguments = args
                p.standardOutput = out; p.standardError = out
                do { try p.run(); p.waitUntilExit() } catch { return (-1, "") }
                return (p.terminationStatus, String(data: out.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? "")
            }
            let (status, list) = run(["devices"])
            guard status == 0 else { return }
            let devices = list.split(whereSeparator: \.isNewline).compactMap { line -> String? in
                let fields = line.split(whereSeparator: \.isWhitespace)
                return fields.count > 1 && fields[1] == "device" ? String(fields[0]) : nil
            }
            let serial: String?
            if let preferred = preferredSerial, devices.contains(preferred) { serial = preferred }
            else {
                let usbDevices = devices.filter { !$0.contains(":") }
                serial = usbDevices.count == 1 ? usbDevices[0] : nil
            }
            guard let serial else { return }
            let (_, reverseList) = run(["-s", serial, "reverse", "--list"])
            guard !reverseList.split(whereSeparator: \.isNewline).contains(where: { $0.contains("tcp:47812") && $0.contains("tcp:47811") }) else { return }
            if run(["-s", serial, "reverse", "tcp:47812", "tcp:47811"]).0 == 0 {
                log("USB call-audio tunnel restored for connected phone")
            }
        }
    }

    private func endCurrentPhoneCallOverADB(completion: @escaping (Bool) -> Void) {
        runADBOnConnectedPhone(["shell", "input", "keyevent", "KEYCODE_ENDCALL"]) { ok, _ in completion(ok) }
    }

    /// Uses the cached Mac Contacts list; refreshes it when no match is found.
    private func lookupMacContact(_ number: String) {
        applyCachedContactName(for: number)
        if macContactsByDigits.isEmpty { loadMacContacts() }
    }

    func closeCall() {
        stopRing()
        macAudioCallID = nil
        macAnswerRequestID = nil
        macAnswerAcceptedAt = nil
        macAnswerAcceptedNumber = ""
        audioRetryWorkItem?.cancel()
        audioRetryWorkItem = nil
        audioRetryCount = 0
        stopCallAudio()
        guard let p = callPanel else { return }
        callPanel = nil; call.id = ""; call.dialedNumber = ""; call.callerNumber = ""; call.since = nil; call.audioLive = false; call.audioLevel = 0; call.recording = false; call.held = false; call.advancedControls = false
        // A finished call must not leave its name on the panel: the next caller may be unknown.
        call.name = ""; call.app = ""; call.photo = nil; call.can = []; call.state = "ringing"; refresh()
        NSAnimationContext.runAnimationGroup({ $0.duration = 0.2; p.animator().alphaValue = 0 },
                                             completionHandler: { [weak self] in if self?.callPanel == nil { p.orderOut(nil) } })
    }

    var callAudioRoute: String {
        if let route = UserDefaults.standard.string(forKey: "callAudioRoute"), ["mac", "earpiece", "speaker"].contains(route) { return route }
        return (UserDefaults.standard.object(forKey: "macCallAudio") as? Bool ?? true) ? "mac" : "earpiece"
    }
    var callAudioEnabled: Bool { callAudioRoute == "mac" }
    var macMicMuted: Bool { UserDefaults.standard.object(forKey: "macMicMuted") as? Bool ?? false }

    @objc func toggleCallAudio() {
        setCallAudioRoute(callAudioEnabled ? "earpiece" : "mac")
    }

    func setCallAudioRoute(_ route: String) {
        guard ["mac", "earpiece", "speaker"].contains(route) else { return }
        if route == "mac", call.state == "active" { macAudioCallID = call.id }
        else if route != "mac" { macAudioCallID = nil }
        UserDefaults.standard.set(route, forKey: "callAudioRoute")
        UserDefaults.standard.set(route == "mac", forKey: "macCallAudio")
        dashboard.audioRoute = route
        dashboard.audioEnabled = route == "mac"
        if route == "mac" {
            audioRetryCount = 0
            audioRetryWorkItem?.cancel()
        } else {
            audioRetryWorkItem?.cancel()
        }
        if call.state == "active" {
            if audioProcess == nil { startCallAudio() }
            if let input = audioInput {
                try? input.fileHandleForWriting.write(contentsOf: Data("route \(route)\n".utf8))
            }
        }
        if route == "mac" {
            send(["t": "call_audio_route", "route": "mac"])
            call.audioStatus = call.state == "active" ? "Connecting Mac audio…" : "Mac audio selected"
            refresh()
            return
        }
        call.audioLive = false
        call.audioLevel = 0
        send(["t": "call_audio_route", "route": route])
        call.audioStatus = route == "speaker" ? "Phone audio · speaker" : "Phone audio · earpiece"
        refresh()
    }

    func setupWirelessCallAudio() {
        guard let executable = Bundle.main.executableURL?.deletingLastPathComponent().appendingPathComponent("KitbridgeAudio"),
              FileManager.default.isExecutableFile(atPath: executable.path) else {
            dashboard.callAudioSetupStatus = "Audio helper missing; rebuild Kitbridge."
            return
        }
        dashboard.callAudioSetupStatus = "Setting up wireless call audio… Connect the phone by USB if it isn’t already."
        let process = Process(), output = Pipe()
        process.executableURL = executable
        process.arguments = ["--setup-wireless"]
        process.environment = ProcessInfo.processInfo.environment.merging(["ADB_MDNS": "1"]) { _, new in new }
        process.standardOutput = output
        process.standardError = output
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let result: String
            do {
                try process.run()
                process.waitUntilExit()
                let text = String(data: output.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
                var message = text.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "SETUP ", with: "")
                if process.terminationStatus != 0 && message.isEmpty { message = "USB debugging setup failed. Connect the phone by USB and allow this Mac in the debugging prompt." }
                result = message
            } catch {
                result = "Couldn't start wireless setup: \(error.localizedDescription)"
            }
            DispatchQueue.main.async { self?.dashboard.callAudioSetupStatus = result }
        }
    }

    func startCallAudio() {
        guard audioProcess == nil else { return }
        guard let executable = Bundle.main.executableURL?.deletingLastPathComponent().appendingPathComponent("KitbridgeAudio"),
              FileManager.default.isExecutableFile(atPath: executable.path) else {
            call.audioStatus = "Audio helper missing; rebuild Kitbridge"
            return
        }
        let process = Process(), input = Pipe(), output = Pipe()
        process.executableURL = executable
        var environment = ProcessInfo.processInfo.environment
        environment["KITBRIDGE_MUTE_PHONE_MIC"] = (UserDefaults.standard.object(forKey: "mutePhoneMicForMacAudio") as? Bool ?? true) ? "1" : "0"
        environment["KITBRIDGE_MUTE_MAC_MIC"] = macMicMuted ? "1" : "0"
        environment["KITBRIDGE_CALL_ROUTE"] = callAudioRoute
        if let phoneADBAddress { environment["KITBRIDGE_PHONE_ADDRESS"] = phoneADBAddress }
        audioFailureReason = nil
        process.environment = environment
        process.standardInput = input
        process.standardOutput = output
        process.standardError = output
        output.fileHandleForReading.readabilityHandler = { [weak self, weak process] handle in
            let data = handle.availableData
            guard !data.isEmpty, let text = String(data: data, encoding: .utf8), let process else { return }
            let lines = text.split(whereSeparator: \.isNewline).map(String.init)
            DispatchQueue.main.async {
                guard self?.audioProcess === process else { return }
                for line in lines {
                    if line.hasPrefix("STATUS ") {
                        self?.call.audioStatus = String(line.dropFirst(7))
                        if line.hasPrefix("STATUS Talking through this Mac") {
                            self?.call.audioLive = true
                            self?.audioRetryCount = 0
                        } else if line.hasPrefix("STATUS Mac audio ready") {
                            self?.call.audioLive = false
                            self?.call.audioLevel = 0
                        }
                    }
                    else if line == "RECORDING STARTED" { self?.call.recording = true; self?.call.audioStatus = "Recording call locally" }
                    else if line == "RECORDING STOPPED" { self?.call.recording = false; self?.call.audioStatus = "Call recording saved on this Mac" }
                    else if line.hasPrefix("RECORDING ERROR ") { self?.call.recording = false; self?.call.audioStatus = String(line.dropFirst(16)) }
                    else if line.hasPrefix("WARNING ") {
                        self?.call.audioStatus = String(line.dropFirst(8))
                        self?.call.audioLive = false
                        self?.call.audioLevel = 0
                    }
                    else if line.hasPrefix("ERROR ") {
                        let reason = String(line.dropFirst(6))
                        self?.audioFailureReason = reason
                        self?.call.audioStatus = reason
                    }
                    else if line.hasPrefix("LEVEL ") {
                        let levels = line.split(separator: " ").dropFirst().compactMap { Double($0) }
                        if levels.count >= 2 { self?.call.audioLevel = max(levels[0], levels[1]) }
                    }
                    if !line.hasPrefix("LEVEL ") { log("call audio: \(line.prefix(240))") }
                }
            }
        }
        process.terminationHandler = { [weak self, weak process] ended in
            DispatchQueue.main.async {
                guard let self, let process, self.audioProcess === process else { return }
                self.audioProcess = nil; self.audioInput = nil
                self.call.recording = false
                if ended.terminationStatus != 0 {
                    self.call.audioStatus = self.audioFailureReason ?? "Mac call audio stopped; check Wi-Fi debugging and the phone connection"
                    log("call audio helper exited with status \(ended.terminationStatus): \(self.call.audioStatus)")
                    self.retryCallAudioIfNeeded()
                } else if self.call.state == "active" && self.callAudioRoute == "mac" {
                    self.call.audioStatus = "Call audio ended; reconnecting…"
                    self.retryCallAudioIfNeeded()
                }
                self.refresh()
            }
        }
        do {
            try process.run()
            audioProcess = process; audioInput = input
            call.audioStatus = "Connecting Mac audio…"
        } catch {
            call.audioStatus = "Couldn't start Mac call audio"
            log("call audio launch failed: \(error.localizedDescription)")
        }
    }

    private func retryCallAudioIfNeeded() {
        guard call.state == "active", callAudioRoute == "mac", audioProcess == nil else { return }
        audioRetryCount += 1
        call.audioStatus = "Audio link lost · reconnecting…"
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.call.state == "active", self.callAudioRoute == "mac", self.audioProcess == nil else { return }
            self.startCallAudio()
        }
        audioRetryWorkItem = item
        // Keep trying for the rest of the call, but retry quickly at first and
        // back off if the phone or network stays unavailable.
        let delay = min(0.5 + Double(min(audioRetryCount - 1, 5)) * 0.5, 3.0)
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: item)
    }

    func toggleMutePhoneMic() {
        let value = !(UserDefaults.standard.object(forKey: "mutePhoneMicForMacAudio") as? Bool ?? true)
        UserDefaults.standard.set(value, forKey: "mutePhoneMicForMacAudio")
        refresh()
    }

    func toggleMacMic() {
        let muted = !macMicMuted
        UserDefaults.standard.set(muted, forKey: "macMicMuted")
        call.macMicMuted = muted
        dashboard.macMicMuted = muted
        refresh()
    }

    func stopCallAudio(completion: (() -> Void)? = nil) {
        guard let process = audioProcess else { completion?(); return }
        audioProcess = nil
        call.audioStatus = ""
        if let input = audioInput {
            try? input.fileHandleForWriting.write(contentsOf: Data("stop\n".utf8))
            try? input.fileHandleForWriting.close()
        }
        audioInput = nil
        DispatchQueue.global(qos: .utility).async {
            let limit = Date().addingTimeInterval(3)
            while process.isRunning && Date() < limit { Thread.sleep(forTimeInterval: 0.05) }
            if process.isRunning { process.terminate() }
            DispatchQueue.main.async { completion?() }
        }
    }

    func startRing() {
        guard ring == nil else { return }
        let url = URL(fileURLWithPath: "/System/Library/PrivateFrameworks/ToneLibrary.framework/Versions/A/Resources/Ringtones/Opening.m4r")
        ring = NSSound(contentsOf: url, byReference: true) ?? NSSound(named: "Glass")
        ring?.loops = true; ring?.play()
    }
    func stopRing() { ring?.stop(); ring = nil }

    func notice(_ title: String, _ body: String) {
        let c = UNMutableNotificationContent(); c.title = title; c.body = body
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: c, trigger: nil))
    }

    /// Dial on the phone, always after you confirm on the Mac (phone links can come from any app or web page).
    func confirmDial(_ raw: String) {
        // Only plain phone numbers: no * or #, which would make a link a USSD/MMI code (e.g. call forwarding).
        var number = raw.hasPrefix("tel:") ? String(raw.dropFirst(4)) : raw
        number = (number.removingPercentEncoding ?? number).components(separatedBy: CharacterSet(charactersIn: ";?")).first ?? ""
        guard number.range(of: #"^\+?[0-9 ().\-]{3,32}$"#, options: .regularExpression) != nil else {
            return notice("That link isn't a phone number", "Kitbridge only calls plain numbers, not codes with * or #.")
        }
        guard conn != nil else { return notice("Your phone isn't connected", "Kitbridge needs your phone on the same Wi-Fi.") }
        NSApp.activate(ignoringOtherApps: true)
        let a = NSAlert()
        a.messageText = "Call \(number)?"
        a.informativeText = "Your phone (\(phone)) will place the call. Talk on your phone or its earbuds."
        a.addButton(withTitle: "Call"); a.addButton(withTitle: "Cancel")
        // Return means Cancel here: a link fired while you're typing must never turn Enter into a call.
        a.buttons[0].keyEquivalent = ""; a.buttons[1].keyEquivalent = "\r"
        if a.runModal() == .alertFirstButtonReturn { placeCall(number) }
    }

    func placeCall(_ n: String) {
        macAudioCallID = macOutgoingCallID
        macAnswerRequestID = nil
        call.id = macOutgoingCallID; call.dialedNumber = n; call.callerNumber = n; call.name = phoneContactName(for: n) ?? macContactName(for: n) ?? n; call.app = "Phone"
        call.state = "dialing"; call.can = []; call.photo = phoneContactPhoto(for: n); call.since = nil; call.audioLive = false; call.pending = ""
        setCallAudioRoute("mac")
        recordRecentCall(number: n, direction: "outgoing")
        presentCallPanel()
        lookupMacContact(n)
        log("dial sent"); send(["t": "dial", "number": n])
    }

    @objc func askDiag() { log("diagnostics requested"); send(["t": "diag"]) }

    @objc func askNumber() {
        showMainWindow()
    }

    func placeNumberFromPad(_ raw: String, addingToCall: Bool = false) {
        let number = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard conn != nil else { return notice("Your phone isn't connected", "Reconnect Kitbridge to place a call.") }
        guard number.range(of: #"^\+?[0-9*# ().\-]{3,32}$"#, options: .regularExpression) != nil,
              number.filter(\.isNumber).count >= 3 else {
            return notice("Enter a valid phone number", "Use the keypad to enter the number, then tap Call.")
        }
        if addingToCall, call.advancedControls {
            call.pending = "Calling a second number…"
            recordRecentCall(number: number, direction: "outgoing")
            send(["t": "dial", "number": number])
        } else { placeCall(number) }
    }

    /// Makes Kitbridge open tel: links (macOS asks you to confirm).
    @objc func claimTel() {
        NSWorkspace.shared.setDefaultApplication(at: Bundle.main.bundleURL, toOpenURLsWithScheme: "tel") { [weak self] _ in
            DispatchQueue.main.async { self?.refresh() }
        }
    }

    func application(_ app: NSApplication, open urls: [URL]) {
        urls.filter { $0.scheme == "tel" }.forEach { confirmDial($0.absoluteString) }
    }

    @objc func toggleClip() { syncClipboard.toggle(); UserDefaults.standard.set(syncClipboard, forKey: "clip"); refresh() }
    @objc func copyPair() {
        // Contains the secret: marked concealed so clipboard managers (and our own sync) skip it.
        pb.clearContents()
        pb.setString("adb shell am start -n com.harshkit.phonebridge/.PairActivity --es key \(keyHex)", forType: .string)
        pb.setString("", forType: .init("org.nspasteboard.ConcealedType"))
        lastChange = pb.changeCount
    }

    // MARK: network

    // Protocol v2 — see Bridge.kt for the full description. The paired key only authenticates
    // a fresh X25519 exchange; messages use a per-connection key and strict counters (no replays).
    func read(_ s: Session) {
        s.c.receive(minimumIncompleteLength: 4, maximumLength: 4) { [unowned self] d, _, _, _ in
            guard let d, d.count == 4 else { return drop(s) }
            let n = Int(d.withUnsafeBytes { $0.load(as: UInt32.self).bigEndian })
            guard (28...(s.authed ? maxFrame : 1024)).contains(n) else { return drop(s) } // unauthenticated: tiny frames only
            s.c.receive(minimumIncompleteLength: n, maximumLength: n) { [unowned self] body, _, _, _ in
                guard let body, body.count == n else { log("incomplete TCP frame"); return drop(s) }
                guard frame(s, body) else { log("rejected encrypted frame from \(s.c.endpoint)"); return drop(s) }
                read(s)
            }
        }
    }

    /// Returns false to drop the connection: wrong key, tampering, replay or reordering.
    func frame(_ s: Session, _ body: Data) -> Bool {
        guard let sk = s.key else {
            // Handshake: the phone's ephemeral key, sealed with the paired key.
            guard let box = try? AES.GCM.SealedBox(combined: body) else { log("phone handshake rejected: malformed AES-GCM envelope (\(body.count) bytes)"); return false }
            guard let phonePub = try? AES.GCM.open(box, using: key) else { log("phone handshake rejected: pairing-key authentication failed"); return false }
            guard let peer = try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: phonePub) else { log("phone handshake rejected: invalid X25519 public key (\(phonePub.count) bytes)"); return false }
            let eph = Curve25519.KeyAgreement.PrivateKey()
            let macPub = eph.publicKey.rawRepresentation
            guard let reply = try? AES.GCM.seal(macPub, using: key).combined,
                  let secret = try? eph.sharedSecretFromKeyAgreement(with: peer) else { return false }
            s.key = secret.hkdfDerivedSymmetricKey(using: SHA256.self, salt: key.withUnsafeBytes { Data($0) },
                                                   sharedInfo: Data("phonebridge-v2".utf8) + phonePub + macPub, outputByteCount: 32)
            write(s, reply)
            return true
        }
        guard body.prefix(12) == nonce(toMac, s.rx), // only the next message in order is accepted
              let box = try? AES.GCM.SealedBox(combined: body),
              let plain = try? AES.GCM.open(box, using: sk),
              let j = try? JSONSerialization.jsonObject(with: plain) as? [String: Any] else { return false }
        s.rx += 1
        if !s.authed { s.authed = true; pending.removeAll { $0 === s } }
        if conn !== s {
            conn?.c.cancel(); conn = s
            phoneADBAddress = adbAddress(for: s.c.endpoint)
            refresh(); send(["t": "hello", "name": Host.current().localizedName ?? "Mac"])
        }
        handle(j)
        return true
    }

    func drop(_ s: Session) {
        s.c.cancel()
        pending.removeAll { $0 === s }
        if conn === s {
            conn = nil
            phone = ""
            dashboard.phoneCameraActive = false
            dashboard.phoneCameraFrame = nil
            dashboard.phoneMicLevel = 0
            battery = nil; charging = false
            if call.id == macOutgoingCallID { closeCall() }
            refresh()
        }
    }

    func write(_ s: Session, _ f: Data) {
        var len = UInt32(f.count).bigEndian
        s.c.send(content: Data(bytes: &len, count: 4) + f, completion: .contentProcessed { [unowned self] e in
            if e != nil { drop(s) }
        })
    }

    func send(_ j: [String: Any]) {
        guard let s = conn, let sk = s.key, let plain = try? JSONSerialization.data(withJSONObject: j),
              let n = try? AES.GCM.Nonce(data: nonce(toPhone, s.tx)),
              let sealed = try? AES.GCM.seal(plain, using: sk, nonce: n).combined else { return }
        s.tx += 1
        write(s, sealed)
    }

    private func adbAddress(for endpoint: NWEndpoint) -> String? {
        guard case .hostPort(let host, _) = endpoint else { return nil }
        let address = String(describing: host).trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        guard !address.isEmpty, address != "localhost", address != "127.0.0.1" else { return nil }
        return address.contains(":") ? "[\(address)]:5555" : "\(address):5555"
    }

    func handle(_ j: [String: Any]) {
        switch j["t"] as? String {
        case "ping":
            send(["t": "pong", "ts": j["ts"] ?? 0])
        case "battery":
            battery = j["level"] as? Int; charging = j["charging"] as? Bool ?? false; refresh()
        case "phonecam.status":
            dashboard.phoneCameraActive = j["active"] as? Bool ?? false
            dashboard.phoneCameraFacing = j["front"] as? Bool == true ? "front" : "rear"
            dashboard.phoneCameraQuality = j["quality"] as? String ?? dashboard.phoneCameraQuality
            if j["mic"] as? Bool != true { dashboard.phoneMicLevel = 0 }
            if !dashboard.phoneCameraActive { dashboard.phoneCameraFrame = nil; dashboard.phoneMicLevel = 0 }
        case "phonecam.video":
            receivePhoneCameraFrame(j)
        case "phonecam.audio":
            receivePhoneMicrophone(j)
        case "phonecam.error":
            log("phone camera/microphone stream reported an error")
            dashboard.phoneCameraActive = false
        case "call":
            showCall(j)
        case "call.removed":
            if (j["id"] as? String) == call.id {
                if j["remaining"] as? Bool == true {
                    call.pending = "Updating call…"
                } else { closeCall() }
            }
        case "contacts":
            receivePhoneContacts(j)
        case "history":
            if j["kind"] as? String == "calls" { receiveRecentCalls(j["items"], source: j["source"] as? String) }
        case "callacted":
            let id = j["id"] as? String ?? ""
            let action = j["act"] as? String ?? ""
            let ok = j["ok"] as? Bool == true
            if action == "answer", macAnswerRequestID == id {
                macAnswerRequestID = nil
                if ok {
                    stopRing()
                    if call.state == "active" {
                        macAudioCallID = call.id
                        setCallAudioRoute("mac")
                    } else {
                        let acceptedAt = Date()
                        macAnswerAcceptedAt = acceptedAt
                        macAnswerAcceptedNumber = call.callerNumber
                        call.pending = "Waiting for the phone to answer…"
                        refresh()
                        DispatchQueue.main.asyncAfter(deadline: .now() + 30) { [weak self] in
                            guard let self, self.macAnswerAcceptedAt == acceptedAt else { return }
                            self.macAnswerAcceptedAt = nil
                            self.macAnswerAcceptedNumber = ""
                            if self.call.pending == "Waiting for the phone to answer…" {
                                self.call.pending = ""
                                self.refresh()
                            }
                        }
                    }
                } else if call.id == id {
                    call.pending = "Couldn't reach the phone's call buttons"
                    refresh()
                }
            } else if id == call.id {
                if !ok { call.pending = "Couldn't reach the phone's call buttons" }
                refresh()
            }
        case "call_audio_route":
            if let route = j["route"] as? String { setCallAudioRoute(route) }
        case "dialed":
            let how = j["how"] as? String ?? (j["ok"] as? Bool == true ? "placed" : "error")
            log("dial result: \(how)")
            if how == "placed" && call.id == macOutgoingCallID {
                call.can = ["hangup"]
            }
            if how == "notified" { notice("Tap the notification on your phone to call",
                "For one-click calling, open Kitbridge on your phone and tap Allow next to \"Call from your Mac\".") }
            if how == "error" { notice("Couldn't start the call", "Check that Kitbridge is running on your phone.") }
            if (how == "notified" || how == "error") && call.id == macOutgoingCallID { closeCall() }
        case "hello":
            phone = j["name"] as? String ?? "Phone"; phoneVersion = j["version"] as? String ?? "older than 1.4"
            log("phone hello: \(phone), Kitbridge \(phoneVersion)")
            if let observedMacLockState { send(["t": "mac.state", "state": observedMacLockState, "at": Date().timeIntervalSince1970]) }
            refresh()
        case "mac.lockRequest":
            handleMacLockRequest()
        case "mac.unlockConfirm":
            log("phone confirmed Mac unlock was expected")
        case "diag":
            let f = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Logs/Kitbridge-phone.log")
            let state = (j["state"] as? [String: Any]).flatMap { try? JSONSerialization.data(withJSONObject: $0, options: [.sortedKeys, .prettyPrinted]) }
            let text = "Phone diagnostics \(Date())\n" + (state.map { String(decoding: $0, as: UTF8.self) } ?? "") + "\n\n" + (j["log"] as? String ?? "")
            try? text.write(to: f, atomically: true, encoding: .utf8)
            log("phone diagnostics saved to Kitbridge-phone.log")
        case "notif":
            guard let id = j["id"] as? String else { return }
            log("notification received from phone: \(j["app"] as? String ?? "?")")
            let app = j["app"] as? String ?? "", title = j["title"] as? String ?? "", text = j["text"] as? String ?? ""
            // Android re-posts the same notification often, and every reconnect re-sends recent ones.
            guard seen[id]?.hasPrefix(fingerprint(title + text)) != true else { return }
            remember(id, title + text)
            storeNotification(KitbridgeNotification(id: id, app: app, title: title, text: text, receivedAt: Date()))
            let content = UNMutableNotificationContent()
            content.title = title.isEmpty ? app : title
            content.subtitle = title.isEmpty ? "" : app
            content.body = text
            content.sound = .default
            if j["cat"] as? String == "call" { content.interruptionLevel = .timeSensitive }
            if j["reply"] as? Bool == true { content.categoryIdentifier = "reply"; content.userInfo = ["id": id] }
            content.threadIdentifier = j["pkg"] as? String ?? app // group alerts per app, like the phone does
            // The phone draws the picture: sender's photo with the app badge, or the app's icon.
            if let b = j["photo"] as? String, let d = Data(base64Encoded: b) {
                let f = FileManager.default.temporaryDirectory.appendingPathComponent("pb-\(UUID().uuidString).png")
                if (try? d.write(to: f)) != nil, let a = try? UNNotificationAttachment(identifier: "photo", url: f) { content.attachments = [a] }
                else { try? FileManager.default.removeItem(at: f) }
            }
            if let code = findCode(title + " " + text) {
                setClip(code)
                pb.setString("", forType: .init("org.nspasteboard.TransientType")) // clipboard managers: don't keep codes in history
                lastChange = pb.changeCount
                content.subtitle = "Code \(code) copied — press ⌘V"
            }
            let tmp = content.attachments.first?.url
            UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: id, content: content, trigger: nil)) { e in
                if e != nil, let tmp { try? FileManager.default.removeItem(at: tmp) } // on success macOS has moved it
                log("showing notification from \(app)" + (e.map { " — failed: \($0.localizedDescription)" } ?? ""))
            }
        case "otp": // full SMS text, sent only so codes Android hides from listeners can still be copied
            let text = j["text"] as? String ?? ""
            guard let code = findCode(text) else { return }
            setClip(code)
            pb.setString("", forType: .init("org.nspasteboard.TransientType"))
            lastChange = pb.changeCount
            let content = UNMutableNotificationContent()
            content.title = "Code \(code) copied — press ⌘V"
            content.subtitle = j["from"] as? String ?? ""
            content.body = text
            content.sound = .default
            UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "otp-\(code)", content: content, trigger: nil))
        case "replied":
            guard j["ok"] as? Bool != true else { return } // success is silent, like Messages on a Mac
            let content = UNMutableNotificationContent()
            content.title = "Couldn't send your reply"
            content.body = "Open the app on your phone to reply."
            UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil))
        case "notif_rm":
            guard let id = j["id"] as? String else { return }
            if id == call.id { closeCall() }
            removeStoredNotification(id)
            removeStoredNotification(id)
            // Keep the fingerprint: apps often remove and re-post the same notification when refreshing it.
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [id])
        case "clip":
            log("clipboard from phone: " + (j["text"] != nil ? "text" : "image"))
            guard syncClipboard else { return }
            if let t = j["text"] as? String { setClip(t) }
            else if let b = j["img"] as? String, let d = Data(base64Encoded: b), let png = sdrPNG(d) {
                let item = NSPasteboardItem()
                item.setData(png, forType: .png) // what most apps paste: true colours, upright
                if let src = CGImageSourceCreateWithData(d as CFData, nil), let t = CGImageSourceGetType(src) as String?,
                   t != UTType.png.identifier { item.setData(d, forType: .init(t)) } // untouched original (keeps HDR) for apps that want it
                pb.clearContents(); pb.writeObjects([item]); lastChange = pb.changeCount
            }
        default: break
        }
    }

    // MARK: clipboard

    func setClip(_ s: String) {
        pb.clearContents(); pb.setString(s, forType: .string); lastChange = pb.changeCount
    }

    func pollClipboard() {
        guard pb.changeCount != lastChange else { return }
        lastChange = pb.changeCount
        guard syncClipboard, conn != nil else { return }
        let types = pb.types ?? []
        // Password managers mark secrets; those never leave the Mac.
        if types.contains(where: { ["org.nspasteboard.ConcealedType", "org.nspasteboard.TransientType"].contains($0.rawValue) }) { return }
        if let s = pb.string(forType: .string) {
            send(["t": "clip", "text": s])
        } else if let d = pb.data(forType: .png) ?? pb.data(forType: .init(UTType.jpeg.identifier))
                    ?? pb.data(forType: .init(UTType.heic.identifier)).flatMap(sdrPNG)
                    ?? pb.data(forType: .tiff).flatMap(sdrPNG), d.count < 20_000_000 {
            // The original PNG/JPEG bytes when the clipboard has them (no re-encode); otherwise a standard-range PNG.
            send(["t": "clip", "img": d.base64EncodedString()])
        }
    }

    func userNotificationCenter(_ c: UNUserNotificationCenter, didReceive r: UNNotificationResponse,
                                withCompletionHandler done: @escaping () -> Void) {
        if let t = r as? UNTextInputNotificationResponse, let id = t.notification.request.content.userInfo["id"] as? String,
           !t.userText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            DispatchQueue.main.async { [self] in
                guard conn != nil else {
                    let content = UNMutableNotificationContent()
                    content.title = "Your reply wasn't sent"
                    content.body = "Your phone isn't connected right now."
                    return UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil))
                }
                send(["t": "reply", "id": id, "text": t.userText])
            }
        }
        done()
    }

    func userNotificationCenter(_ c: UNUserNotificationCenter, willPresent n: UNNotification,
                                withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        done([.banner, .sound, .list])
    }
}

/// A borderless NSPanel does not reliably honor isMovableByWindowBackground when
/// hosted SwiftUI controls cover its content. Native AppKit dragging keeps movement
/// smooth and leaves button hit testing intact.
private final class MovableHostingView<Content: View>: NSHostingView<Content> {
    var movesWindowWithMouseDown = false
    override var mouseDownCanMoveWindow: Bool { movesWindowWithMouseDown }
}

private struct CallPanelDragHandle: NSViewRepresentable {
    func makeNSView(context: Context) -> CallPanelDragView { CallPanelDragView() }
    func updateNSView(_ view: CallPanelDragView, context: Context) {}
}

/// Native drag handling over the non-interactive caller identity area. The answer,
/// decline, mute and hang-up buttons sit outside this view and keep normal clicks.
private final class CallPanelDragView: NSView {
    override init(frame frameRect: NSRect) {
        super.init(frame: frameRect)
        toolTip = "Drag the caller photo or name to move this panel"
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        toolTip = "Drag the caller photo or name to move this panel"
    }

    override func resetCursorRects() {
        addCursorRect(bounds, cursor: .openHand)
    }

    override func mouseDown(with event: NSEvent) {
        // Let AppKit own the drag loop so the panel follows native pointer events
        // smoothly without SwiftUI layout work. This view only covers the identity
        // area; buttons remain ordinary controls.
        window?.performDrag(with: event)
    }
}

if CommandLine.arguments.dropFirst().first == "--test" {
    assert(findCode("Your OTP is 482913. Do not share") == "482913")
    assert(findCode("G-123456 is your Google verification code") == "123456")
    assert(findCode("Use 734 821 to sign in") == "734821")
    assert(findCode("Paid ₹1500 at Swiggy") == nil)
    assert(findCode("Meeting at 1030") == nil)
    print("ok"); exit(0)
}

let app = NSApplication.shared
let bridge = Bridge()
app.delegate = bridge
app.setActivationPolicy(.regular)
app.run()
