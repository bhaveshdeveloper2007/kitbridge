package com.harshkit.phonebridge

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.ContentObserver
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.provider.ContactsContract
import android.provider.CallLog
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

const val SERVICE = "_phonebridge._tcp"
const val MAX_FRAME = 32 * 1024 * 1024

/** One persistent encrypted TCP link to the Mac. Frame = u32 length + nonce(12) + AES-256-GCM(ciphertext+tag). */
object Link {
    lateinit var ctx: Context
    @Volatile var status = "Starting…"
        set(v) { if (v != field) android.util.Log.i("Kitbridge", v.replace(Regex("""\(\d{1,3}(\.\d{1,3}){3}\)"""), "(Mac)")); field = v }
    @Volatile private var out: DataOutputStream? = null
    @Volatile private var sock: Socket? = null
    @Volatile var lastClip: String? = null
    @Volatile var clipMime = "image/png" // echo guard: what the Mac last sent us
    private val sendQ = Executors.newSingleThreadExecutor()
    private val rnd = SecureRandom()
    private var started = false
    private val main = Handler(Looper.getMainLooper())

    @Volatile var rttMs = -1L
    @Volatile var macName = ""
    val connected get() = out != null

    val prefs get() = ctx.getSharedPreferences("bridge", 0)
    private fun today() = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
    /** Today's count per ring: calls, msgs, apps, clip. Resets at midnight. */
    fun count(k: String) = if (prefs.getString("day", "") == today()) prefs.getInt("n_$k", 0) else 0
    @Synchronized fun bump(k: String) {
        val e = prefs.edit()
        if (prefs.getString("day", "") != today()) { e.putString("day", today()); listOf("calls", "msgs", "apps", "clip").forEach { e.remove("n_$it") } }
        e.putInt("n_$k", count(k) + 1).apply()
    }
    fun on(k: String) = prefs.getBoolean("master", true) && prefs.getBoolean(k, true)
    /** Keep the pairing secret encrypted at rest with a non-exportable Android Keystore key. */
    @Synchronized fun storePairingKey(value: String): Boolean = runCatching {
        require(value.matches(Regex("[0-9a-f]{64}")))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, pairingWrappingKey())
        val encrypted = cipher.iv + cipher.doFinal(hex(value))
        check(prefs.edit().putString("key_enc", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .remove("key").commit()) { "pairing key could not be saved" }
    }.isSuccess

    @Synchronized private fun key(): SecretKeySpec? {
        val stored = prefs.getString("key_enc", null)
        if (stored != null) {
            return runCatching {
                val blob = Base64.decode(stored, Base64.NO_WRAP)
                require(blob.size > 12)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, pairingWrappingKey(), GCMParameterSpec(128, blob, 0, 12))
                SecretKeySpec(cipher.doFinal(blob, 12, blob.size - 12), "AES")
            }.getOrNull()
        }
        // One-time migration for existing installations. Leave the old preference intact if
        // Keystore encryption fails so an upgrade never silently unpairs the phone.
        val legacy = prefs.getString("key", null) ?: return null
        val migrated = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, pairingWrappingKey())
            val encrypted = cipher.iv + cipher.doFinal(hex(legacy))
            prefs.edit().putString("key_enc", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .remove("key").apply()
            SecretKeySpec(hex(legacy), "AES")
        }
        if (migrated.isFailure) android.util.Log.w("Kitbridge", "Pairing key migration to Android Keystore failed; retaining the existing app-private key")
        return migrated.getOrElse { SecretKeySpec(hex(legacy), "AES") }
    }

    private fun pairingWrappingKey(): SecretKey {
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("kitbridge-pairing-wrap", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("kitbridge-pairing-wrap",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
    }

    fun start(c: Context) {
        synchronized(this) { if (started) return; started = true }
        ctx = c.applicationContext
        // Round-trip ping: feeds the latency tile and spots a dead link sooner.
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay(
            { if (connected) send(JSONObject().put("t", "ping").put("ts", System.nanoTime())) }, 1, 10, TimeUnit.SECONDS)
        watchNetwork()
        thread(name = "link") {
            var wait = 2000L
            while (true) {
                out = null; session = null // never look connected while a new attempt is under way
                try {
                    if (key() == null) { status = "Not paired — run setup.sh on the Mac"; nap(3000); continue }
                    if (!prefs.getBoolean("master", true)) { status = "Bridge off"; nap(2000); continue }
                    val h = prefs.getString("host", null)
                    if (h != null) try {
                        connect(h, PORT); wait = 2000L // returns when the link ends
                    } catch (e: Exception) {
                        android.util.Log.w("Kitbridge", "Mac connection to $h failed: ${e.javaClass.simpleName}: ${e.message}")
                    }
                    // Optional ADB reverse tunnel: USB debugging maps this loopback port to the Mac listener.
                    try {
                        connect("127.0.0.1", USB_PORT); wait = 2000L
                    } catch (e: Exception) {
                        android.util.Log.d("Kitbridge", "USB tunnel unavailable: ${e.javaClass.simpleName}")
                    }
                    status = "Looking for Mac…"
                    // Ask the Wi-Fi "where's my Mac?" (answers in milliseconds), then Bonjour as a fallback.
                    val found = findByBroadcast() ?: runCatching { discover().first }.getOrNull()
                    if (found != null) android.util.Log.i("Kitbridge", "Verified Mac discovery at $found")
                    if (found != null && found != h) { prefs.edit().putString("host", found).apply(); continue }
                    status = "Looking for Mac… (not on this Wi-Fi?)"
                } catch (e: Exception) {
                    status = "Looking for Mac… (${e.message})"
                }
                out = null; session = null; rttMs = -1
                nap(wait); wait = minOf(wait * 2, 10_000L)
            }
        }
    }

    const val PORT = 47811
    private const val USB_PORT = 47812

    /** "Phone Diagnostics" from the Mac menu: Kitbridge's own log lines plus permission states. Never other apps' logs. */
    private fun diagnostics(): JSONObject {
        val lines = runCatching {
            Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "400", "--pid=${android.os.Process.myPid()}", "-s", "Kitbridge:V")).inputStream.bufferedReader().readText()
        }.getOrDefault("(logcat unavailable)").takeLast(60_000)
        fun has(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        val perms = JSONObject()
            .put("version", runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull())
            .put("android", Build.VERSION.RELEASE)
            .put("CALL_PHONE", has(Manifest.permission.CALL_PHONE)).put("READ_LOGS", has(Manifest.permission.READ_LOGS))
            .put("READ_CALL_LOG", has(Manifest.permission.READ_CALL_LOG))
            .put("RECEIVE_SMS", has(Manifest.permission.RECEIVE_SMS)).put("POST_NOTIFICATIONS", has(Manifest.permission.POST_NOTIFICATIONS))
            .put("overlay", Settings.canDrawOverlays(ctx))
            .put("batteryUnrestricted", ctx.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName))
            .put("clipWatcherSees", ClipWatch.healthy)
        return JSONObject().put("t", "diag").put("state", perms).put("log", lines)
    }

    /** The name you gave the phone (Settings → About phone), e.g. "Harsh's S26 Ultra"; else the model. */
    private fun deviceName() = Settings.Global.getString(ctx.contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL

    private var lastBattery = -1
    /** Battery level and charging state for the Mac's device card; sent when the level changes. */
    fun sendBattery(force: Boolean = false) {
        val i = ctx.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val level = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) * 100 / maxOf(1, i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100))
        val st = i.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, 0)
        val charging = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL
        val key = level * 2 + if (charging) 1 else 0
        if (!force && key == lastBattery) return
        lastBattery = key
        send(JSONObject().put("t", "battery").put("level", level).put("charging", charging))
    }
    private val wake = java.util.concurrent.Semaphore(0)
    /** Sleep, but wake at once when Wi-Fi comes back, the screen turns on, or a Mac code is entered. */
    private fun nap(ms: Long) { wake.drainPermits(); wake.tryAcquire(ms, TimeUnit.MILLISECONDS) }
    fun kick() { if (!connected) wake.release() }

    /** Close the current session and wake the retry loop immediately (e.g. after pairing changes). */
    fun reconnect() {
        runCatching { sock?.close() }
        wake.release()
    }

    /** Use a Mac code from the Mac's menu: its last address number (e.g. "36"), or a full IP. */
    fun useCode(code: String): Boolean {
        val c = code.trim()
        val ip = when {
            c.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) -> c
            c.matches(Regex("""\d{1,3}""")) && c.toInt() in 1..254 -> myIPv4()?.substringBeforeLast('.')?.let { "$it.$c" }
            else -> null
        } ?: return false
        prefs.edit().putString("host", ip).apply()
        reconnect(); wake.release()
        return true
    }

    /** The Wi-Fi network itself, not the default route, which may be mobile data. */
    private fun wifiNetwork(): android.net.Network? = ctx.getSystemService(android.net.ConnectivityManager::class.java).let { cm ->
        @Suppress("DEPRECATION") cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
    }
    private fun wifiAddress(): android.net.LinkAddress? = wifiNetwork()?.let {
        ctx.getSystemService(android.net.ConnectivityManager::class.java).getLinkProperties(it)
    }?.linkAddresses?.firstOrNull { it.address is java.net.Inet4Address }
    private fun myIPv4() = wifiAddress()?.address?.hostAddress

    /**
     * Ask the Wi-Fi "where's my Mac?" ("KB?1"); the Mac answers "KB!1" from its address. Sent as a broadcast
     * and also straight to every address on the network, because many routers block broadcast/multicast
     * between Wi-Fi devices (which is also why Bonjour often fails). Bound to Wi-Fi, never mobile data.
     */
    private fun findByBroadcast(): String? = runCatching {
        val net = wifiNetwork() ?: return@runCatching null
        val la = wifiAddress() ?: return@runCatching null
        val ip = java.nio.ByteBuffer.wrap(la.address.address).int
        val hostBits = 32 - la.prefixLength
        val base = ip and (-1 shl hostBits)
        fun addr(i: Int) = java.net.InetAddress.getByAddress(java.nio.ByteBuffer.allocate(4).putInt(i).array())
        val targets = mutableListOf(java.net.InetAddress.getByName("255.255.255.255"), addr(base or ((1 shl hostBits) - 1)))
        if (hostBits in 1..10) for (h in 1 until (1 shl hostBits) - 1) if ((base or h) != ip) targets += addr(base or h) // ≤ 1022 tiny packets
        java.net.DatagramSocket().use { s ->
            net.bindSocket(s)
            s.broadcast = true; s.soTimeout = 250
            // Random challenge; only the paired Mac can answer with HMAC(pairing key, "kb-discover" + challenge).
            val challenge = ByteArray(16).also(rnd::nextBytes)
            val ask = "KB?1".toByteArray() + challenge
            val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply { init(key()) }
            val proof = "KB!1".toByteArray() + mac.doFinal("kb-discover".toByteArray() + challenge).copyOf(16)
            repeat(3) {
                targets.forEach { t -> runCatching { s.send(java.net.DatagramPacket(ask, ask.size, t, PORT)) } }
                val until = System.currentTimeMillis() + 800
                while (System.currentTimeMillis() < until) { // read every reply in the window; ignore unproven ones
                    val buf = ByteArray(64); val p = java.net.DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
                    if (java.security.MessageDigest.isEqual(buf.copyOf(p.length), proof)) return@runCatching p.address.hostAddress
                }
            }
            null
        }
    }.getOrNull()

    /** Reconnect immediately when Wi-Fi changes or comes back, and when you turn the screen on. */
    private fun watchNetwork() {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val wifi = android.net.NetworkRequest.Builder().addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build()
        cm.registerNetworkCallback(wifi, object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: android.net.Network) { reconnect(); wake.release() } // drop a link left on the old network
            override fun onLost(n: android.net.Network) { reconnect() }
        })
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = kick()
        }, android.content.IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) })
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { if (connected) sendBattery() }
        }, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    private fun discover(): Pair<String, Int> {
        val nsd = ctx.getSystemService(NsdManager::class.java)
        val latch = CountDownLatch(1)
        var res: Pair<String, Int>? = null
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(s: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsd.resolveService(s, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(r: NsdServiceInfo) {
                        // Prefer IPv4: an IPv6 link-local answer often can't be dialled.
                        @Suppress("DEPRECATION")
                        val addrs = if (Build.VERSION.SDK_INT >= 34) r.hostAddresses else listOfNotNull(r.host)
                        val a = (addrs.firstOrNull { it is java.net.Inet4Address } ?: addrs.firstOrNull())?.hostAddress ?: return
                        res = a to r.port; latch.countDown()
                    }
                    override fun onResolveFailed(r: NsdServiceInfo, e: Int) {}
                })
            }
            override fun onStartDiscoveryFailed(t: String, e: Int) = latch.countDown()
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onServiceLost(s: NsdServiceInfo) {}
        }
        // Samsung filters Wi-Fi multicast unless someone holds this lock, which hides mDNS answers.
        val lock = ctx.getSystemService(android.net.wifi.WifiManager::class.java).createMulticastLock("phonebridge").apply { acquire() }
        nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, l)
        try {
            latch.await(5, TimeUnit.SECONDS) // only a fallback now; the broadcast finds the Mac first
        } finally {
            runCatching { nsd.stopServiceDiscovery(l) }
            lock.release()
        }
        return res ?: throw IOException("Mac not found on this Wi-Fi")
    }

    /*
     * Protocol v2. The paired key (PSK) never encrypts messages; it only authenticates a fresh
     * X25519 exchange on every connection:
     *   phone -> mac : PSK-sealed(phone ephemeral public key)
     *   mac -> phone : PSK-sealed(mac ephemeral public key)
     *   session key  = HKDF-SHA256(ikm = X25519 secret, salt = PSK, info = "phonebridge-v2" | phonePub | macPub)
     * Session frames use nonce = direction(1) | 000 | counter(8): each side accepts only the next counter,
     * so a captured frame can't be replayed, and old sessions stay sealed even if the PSK leaks later.
     */
    @Volatile private var session: SecretKeySpec? = null
    private var tx = 0L // touched only on sendQ
    private const val TO_MAC: Byte = 1
    private const val TO_PHONE: Byte = 2
    private val X25519_SPKI = hex("302a300506032b656e032100") // X.509 header before a raw 32-byte X25519 key

    private fun connect(host: String, port: Int) {
        Socket().use { s ->
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(host, port), 2000)
            s.soTimeout = 25_000 // we ping every 10 s and the Mac answers; 25 s of silence means the link is dead
            sock = s
            val i = DataInputStream(BufferedInputStream(s.getInputStream()))
            val o = DataOutputStream(BufferedOutputStream(s.getOutputStream()))

            val kpg = java.security.KeyPairGenerator.getInstance("XDH") // Conscrypt: X25519 is the only, default curve
            val kp = kpg.generateKeyPair()
            val myPub = kp.public.encoded.takeLast(32).toByteArray()
            val hn = ByteArray(12).also(rnd::nextBytes)
            val pairingKey = key() ?: throw IOException("Pairing key couldn't be read from secure storage")
            writeFrame(o, hn + aes(Cipher.ENCRYPT_MODE, pairingKey, hn, myPub))
            val f = readFrame(i, max = 1024) // handshake replies are tiny; a spoofed "Mac" can't make us allocate 32 MB
            val macPub = aes(Cipher.DECRYPT_MODE, pairingKey, f.copyOf(12), f.copyOfRange(12, f.size)) // throws if not our Mac
            if (macPub.size != 32) throw IOException("bad handshake")
            val ka = javax.crypto.KeyAgreement.getInstance("XDH")
            ka.init(kp.private)
            ka.doPhase(java.security.KeyFactory.getInstance("XDH").generatePublic(java.security.spec.X509EncodedKeySpec(X25519_SPKI + macPub)), true)
            val sk = hkdf(salt = pairingKey.encoded, ikm = ka.generateSecret(), info = "phonebridge-v2".toByteArray() + myPub + macPub)
            var rx = 0L

            sendQ.submit { tx = 0; session = SecretKeySpec(sk, "AES"); out = o }.get()
            send(JSONObject().put("t", "hello").put("name", deviceName())
                .put("version", runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"))
            sendBattery(force = true)
            PhoneContacts.syncNow()
            PhoneCallLog.syncNow()
            thread { BridgeService.instance?.resync() } // catch up on anything posted while disconnected
            prefs.edit().putString("host", host).putInt("port", port).apply()
            status = "Connected to Mac ($host)"
            while (true) {
                val fr = readFrame(i)
                if (!fr.copyOf(12).contentEquals(nonce(TO_PHONE, rx))) throw IOException("replayed or out-of-order frame")
                rx++
                handle(JSONObject(String(aes(Cipher.DECRYPT_MODE, SecretKeySpec(sk, "AES"), fr.copyOf(12), fr.copyOfRange(12, fr.size)), Charsets.UTF_8)))
            }
        }
    }

    fun send(j: JSONObject) = sendQ.execute {
        val o = out ?: return@execute
        val k = session ?: return@execute
        try {
            val n = nonce(TO_MAC, tx++)
            writeFrame(o, n + aes(Cipher.ENCRYPT_MODE, k, n, j.toString().toByteArray()))
        } catch (e: Exception) { reconnect() }
    }

    fun queueMacSecurityAction(action: String) {
        if (action !in setOf("mac.lockRequest", "mac.unlockConfirm")) return
        if (connected) send(JSONObject().put("t", action))
        else {
            prefs.edit().putString("pendingMacSecurityAction", action)
                .putLong("pendingMacSecurityActionAt", System.currentTimeMillis()).apply()
            start(ctx)
        }
    }

    private fun nonce(dir: Byte, counter: Long) =
        ByteArray(12).also { it[0] = dir; java.nio.ByteBuffer.wrap(it, 4, 8).putLong(counter) }

    /** AES-256-GCM; output/input is ciphertext+tag. Decrypt throws on wrong key or any tampering. */
    private fun aes(mode: Int, k: SecretKeySpec, n: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, k, GCMParameterSpec(128, n))
        return c.doFinal(data)
    }

    private fun writeFrame(o: DataOutputStream, f: ByteArray) { o.writeInt(f.size); o.write(f); o.flush() }

    private fun readFrame(i: DataInputStream, max: Int = MAX_FRAME): ByteArray {
        val n = i.readInt()
        if (n !in 28..max) throw IOException("bad frame")
        return ByteArray(n).also(i::readFully)
    }

    /** RFC 5869 HKDF-SHA256, one 32-byte block (what CryptoKit's hkdfDerivedSymmetricKey produces). */
    private fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray): ByteArray {
        fun hmac(k: ByteArray, d: ByteArray) = javax.crypto.Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(d) }
        return hmac(hmac(salt, ikm), info + byteArrayOf(1))
    }

    private fun handle(j: JSONObject) {
        when (j.optString("t")) {
            "pong" -> { rttMs = (System.nanoTime() - j.getLong("ts")) / 1_000_000; return }
            "hello" -> {
                macName = j.optString("name")
                publishShareShortcut(ctx)
                val pending = prefs.getString("pendingMacSecurityAction", null)
                if (pending in setOf("mac.lockRequest", "mac.unlockConfirm")) {
                    val queuedAt = prefs.getLong("pendingMacSecurityActionAt", 0L)
                    val stillFresh = System.currentTimeMillis() - queuedAt in 0..60_000
                    prefs.edit().remove("pendingMacSecurityAction").remove("pendingMacSecurityActionAt").apply()
                    if (stillFresh) send(JSONObject().put("t", pending))
                }
                return
            }
            "mac.state" -> {
                val state = j.optString("state")
                if (state in setOf("locked", "unlocked")) {
                    prefs.edit().putString("macLockState", state).putLong("macLockStateAt", j.optLong("at"))
                        .remove("macLockResult").apply()
                }
                return
            }
            "mac.unlocked" -> {
                val at = j.optLong("at", System.currentTimeMillis() / 1000)
                prefs.edit().putString("macLockState", "unlocked").putLong("macLockStateAt", at)
                    .putLong("macLastUnlockAt", at).putString("macLockResult", "").apply()
                MacUnlockAlert.show(ctx, at)
                return
            }
            "mac.lockResult" -> {
                val message = j.optString("message")
                prefs.edit().putString("macLockResult", if (j.optBoolean("ok")) "Lock requested" else message).apply()
                return
            }
            "callact" -> {
                val id = j.optString("id"); val what = j.optString("act")
                val advanced = what in setOf("hold", "unhold", "merge", "dtmf", "mute", "speaker")
                val ok = id.isNotEmpty() && if (advanced) KitbridgeInCallService.act(id, what, j.optString("digit"))
                    else what in setOf("answer", "decline", "hangup") && KitbridgeInCallService.act(id, what).let { it || Calls.act(ctx, id, what) }
                send(JSONObject().put("t", "callacted").put("id", id).put("act", what).put("ok", ok))
                return
            }
            "call_audio_route" -> {
                PhoneCallAudio.select(ctx, j.optString("route"), sendToMac = false)
                return
            }
            "diag" -> { thread { send(diagnostics()) }; return }
            "dial" -> {
                android.util.Log.i("Kitbridge", "Dial request received")
                val r = Calls.dial(ctx, j.optString("number"))
                send(JSONObject().put("t", "dialed").put("ok", r != "error").put("how", r)); return
            }
            "sync_contacts" -> { PhoneContacts.syncNow(); return }
            "history" -> {
                val kind = j.optString("kind", "calls")
                if (kind in setOf("calls", "msgs")) send(JSONObject().put("t", "history").put("kind", kind).put("items", History.list(kind)))
                return
            }
            "history_clear" -> {
                val kind = j.optString("kind", "calls")
                if (kind in setOf("calls", "msgs")) History.clear(kind)
                return
            }
            "reply" -> {
                val ok = Replies.send(ctx, j.getString("id"), j.getString("text"))
                send(JSONObject().put("t", "replied").put("id", j.getString("id")).put("ok", ok))
                return
            }
        }
        if (j.optString("t") != "clip" || !on("clip_in")) return
        bump("clip")
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        History.add("clip", JSONObject().put("dir", "in").put("img", !j.has("text")).put("text", if (j.has("text")) j.getString("text") else "Photo"))
        val clip = if (j.has("text")) {
            lastClip = j.getString("text")
            ClipData.newPlainText("Mac", lastClip)
        } else {
            val bytes = Base64.decode(j.getString("img"), Base64.DEFAULT)
            // The Mac sends original PNG or JPEG bytes; label the file with what it really is.
            clipMime = if (bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) "image/jpeg" else "image/png"
            File(ctx.cacheDir, "clip.png").writeBytes(bytes)
            lastClip = null
            ClipData.newUri(ctx.contentResolver, "Mac image", Uri.parse("content://com.harshkit.phonebridge.img/clip.png?" + System.nanoTime()))
        }
        main.post { cm.setPrimaryClip(clip) } // writing the clipboard from the background is allowed
        android.util.Log.i("Kitbridge", "Clipboard from Mac: " + if (j.has("text")) "text" else "image")
    }

    fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/** Kept alive by Android itself while notification access is granted — this is our always-on process. */
class BridgeService : NotificationListenerService() {
    companion object {
        @Volatile var instance: BridgeService? = null
        private const val PHONE_CALL_ID = "kitbridge-sim-call"
        fun replyAction(n: Notification) = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
    }

    @Suppress("DEPRECATION")
    private val phoneStateListeners = mutableListOf<Pair<android.telephony.TelephonyManager, android.telephony.PhoneStateListener>>()
    private var lastPhoneState = android.telephony.TelephonyManager.CALL_STATE_IDLE
    private var lastPhoneNumber = ""
    private val phoneStatesBySubscription = mutableMapOf<Int, Int>()
    private val phoneNumbersBySubscription = mutableMapOf<Int, String>()

    override fun onListenerConnected() {
        instance = this
        BlindNotice.sync(this)
        publishShareShortcut(this)
        Link.start(this)
        ClipWatch.start(this)
        listenForPhoneCalls()
        PhoneContacts.start(this)
        PhoneCallLog.start(this)
    }

    override fun onListenerDisconnected() {
        phoneStateListeners.forEach { (manager, listener) ->
            @Suppress("DEPRECATION")
            runCatching { manager.listen(listener, android.telephony.PhoneStateListener.LISTEN_NONE) }
        }
        phoneStateListeners.clear()
        phoneStatesBySubscription.clear()
        phoneNumbersBySubscription.clear()
        PhoneCallLog.stop(this)
        instance = null
    }

    /** Some dialers don't publish a call notification the Mac can recognize. Report SIM call state directly. */
    private fun listenForPhoneCalls() {
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            android.util.Log.w("Kitbridge", "Call panel unavailable: READ_PHONE_STATE not granted")
            return
        }
        val manager = getSystemService(android.telephony.TelephonyManager::class.java)
        val activeSubIds = runCatching {
            getSystemService(android.telephony.SubscriptionManager::class.java)
                .activeSubscriptionInfoList.orEmpty().map { it.subscriptionId }
        }.getOrDefault(emptyList())
        val targets = if (activeSubIds.isEmpty()) listOf(-1 to manager)
            else activeSubIds.map { it to manager.createForSubscriptionId(it) }
        targets.forEach { (subId, telephony) ->
            @Suppress("DEPRECATION")
            val callback = object : android.telephony.PhoneStateListener() {
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    val number = phoneNumber.orEmpty().trim()
                    phoneStatesBySubscription[subId] = state
                    if (state == android.telephony.TelephonyManager.CALL_STATE_IDLE) phoneNumbersBySubscription.remove(subId)
                    else if (number.isNotEmpty()) phoneNumbersBySubscription[subId] = number

                    val ringingSub = phoneStatesBySubscription.entries.firstOrNull { it.value == android.telephony.TelephonyManager.CALL_STATE_RINGING }?.key
                    val activeSub = phoneStatesBySubscription.entries.firstOrNull { it.value == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK }?.key
                    val selectedSub = ringingSub ?: activeSub
                    val combinedState = when {
                        ringingSub != null -> android.telephony.TelephonyManager.CALL_STATE_RINGING
                        activeSub != null -> android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
                        else -> android.telephony.TelephonyManager.CALL_STATE_IDLE
                    }
                    val combinedNumber = selectedSub?.let { phoneNumbersBySubscription[it] }.orEmpty()
                    if (combinedState == lastPhoneState && combinedNumber == lastPhoneNumber) return
                    lastPhoneState = combinedState
                    lastPhoneNumber = combinedNumber
                    val callState = when (combinedState) {
                        android.telephony.TelephonyManager.CALL_STATE_RINGING -> "ringing"
                        android.telephony.TelephonyManager.CALL_STATE_OFFHOOK -> "active"
                        else -> "ended"
                    }
                    if (combinedState == android.telephony.TelephonyManager.CALL_STATE_IDLE) {
                        Calls.forget(PHONE_CALL_ID)
                        PhoneCallLog.syncSoon()
                    } else {
                        Calls.remember(PHONE_CALL_ID, null, null, null, telecom = true)
                    }
                    val contactName = PhoneContacts.nameForNumber(combinedNumber)
                    android.util.Log.i("Kitbridge", "Phone call state: $callState; caller number ${if (combinedNumber.isEmpty()) "unavailable" else "available"}; contact ${if (contactName == null) "unmatched" else "matched"}")
                    if (!KitbridgeInCallService.roleHeld(this@BridgeService)) {
                        Link.send(JSONObject().put("t", "call").put("id", PHONE_CALL_ID).put("state", callState)
                            .put("app", "Phone")
                            .put("name", contactName ?: combinedNumber.ifEmpty { "Unknown caller" })
                            .put("number", combinedNumber)
                            .put("can", org.json.JSONArray().apply {
                                if (callState == "ringing") { put("answer"); put("decline") }
                                else if (callState == "active") put("hangup")
                            }))
                    }
                    if (callState == "active") PhoneCallAudio.show(this@BridgeService)
                    else PhoneCallAudio.dismiss(this@BridgeService)
                }
            }
            @Suppress("DEPRECATION")
            runCatching {
                telephony.listen(callback, android.telephony.PhoneStateListener.LISTEN_CALL_STATE)
                phoneStateListeners += telephony to callback
            }.onFailure { android.util.Log.w("Kitbridge", "Call state listener failed for subscription $subId: ${it.javaClass.simpleName}") }
        }
        if (manager.callState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK) PhoneCallAudio.show(this)
        else PhoneCallAudio.dismiss(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = forward(sbn, live = true)

    /** After every (re)connect: re-send what's still on the phone from the last 10 minutes. The Mac skips
     *  anything it already showed, so notifications that arrived while the link was down aren't lost. */
    fun resync() {
        val since = System.currentTimeMillis() - 10 * 60_000
        runCatching { activeNotifications }.getOrNull()?.filter { it.postTime > since }?.sortedBy { it.postTime }
            ?.forEach { runCatching { forward(it, live = false) } }
    }

    /** The category if this notification may go to the Mac (your switches allow it), else null. */
    fun shareable(sbn: StatusBarNotification): String? {
        val n = sbn.notification
        if (sbn.packageName == packageName || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val cat = when {
            n.category == Notification.CATEGORY_CALL -> "call"
            n.category == Notification.CATEGORY_MESSAGE || n.extras.containsKey(Notification.EXTRA_MESSAGES) -> "msg" // WhatsApp chats
            else -> "app"
        }
        if (sbn.isOngoing && cat != "call") return null
        return cat.takeIf { Link.on(mapOf("call" to "calls", "msg" to "msgs", "app" to "apps").getValue(it)) }
    }

    private fun forward(sbn: StatusBarNotification, live: Boolean) {
        val n = sbn.notification
        val e = n.extras
        val cat = shareable(sbn) ?: return
        if (live && Replies.justReplied(sbn.key)) return // the app re-posts the thread with your own reply in it
        if (cat == "msg" && lastMessageIsMine(n)) return // "You: …" — your own message, nothing to alert
        val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (e.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: e.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return
        val pkg = sbn.packageName
        val app = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
        if (cat == "call") return forwardCall(sbn, app, title, text, live)
        if (live) {
            Link.bump(if (cat == "call") "calls" else if (cat == "msg") "msgs" else "apps")
            if (cat != "app") History.add(if (cat == "call") "calls" else "msgs", JSONObject().put("app", app).put("title", title).put("text", text))
            android.util.Log.i("Kitbridge", "Forwarding $pkg ($cat)")
        }
        val reply = replyAction(n)
        if (reply != null) Replies.remember(sbn.key, reply)
        val j = JSONObject().put("t", "notif").put("id", sbn.key).put("app", app).put("pkg", pkg)
            .put("title", title).put("text", text).put("cat", cat).put("reply", reply != null)
        // Picture for the Mac alert, drawn like Android's: the sender's photo in a circle with the app's
        // icon as a badge, or just the app's icon when there's no photo.
        runCatching {
            avatar(n.getLargeIcon()?.loadDrawable(this), packageManager.getApplicationIcon(pkg))
        }.getOrNull()?.let { j.put("photo", it) }
        Link.send(j)
    }

    /** In a chat notification, a message with no sender is one you sent (Android's MessagingStyle). */
    private fun lastMessageIsMine(n: Notification): Boolean {
        @Suppress("DEPRECATION") val msgs = n.extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return false
        val last = msgs.lastOrNull() as? Bundle ?: return false
        return last.getCharSequence("sender") == null &&
            last.getParcelable("sender_person", android.app.Person::class.java) == null
    }

    private fun avatar(photo: android.graphics.drawable.Drawable?, icon: android.graphics.drawable.Drawable, size: Int = 192): String {
        val b = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        if (photo == null) {
            icon.setBounds(0, 0, size, size); icon.draw(c)
        } else {
            val circle = android.graphics.Path().apply { addCircle(size / 2f, size / 2f, size / 2f, android.graphics.Path.Direction.CW) }
            c.save(); c.clipPath(circle); photo.setBounds(0, 0, size, size); photo.draw(c); c.restore()
            val bs = (size * 0.42f).toInt(); val x = size - bs; val y = size - bs  // badge, bottom-right
            val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
            c.drawCircle(x + bs / 2f, y + bs / 2f, bs / 2f + size * 0.025f, ring)
            c.save(); c.clipPath(android.graphics.Path().apply { addCircle(x + bs / 2f, y + bs / 2f, bs / 2f, android.graphics.Path.Direction.CW) })
            icon.setBounds(x, y, x + bs, y + bs); icon.draw(c); c.restore()
        }
        val out = java.io.ByteArrayOutputStream(); b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /**
     * Calls get their own message so the Mac can show a phone-style panel: ringing (Accept / Decline),
     * dialling ("Calling…") or active (timer + End). Uses Android's CallStyle data when the dialer
     * provides it, and falls back to the notification's own buttons by label.
     */
    private fun forwardCall(sbn: StatusBarNotification, app: String, title: String, text: String, live: Boolean) {
        val n = sbn.notification; val e = n.extras
        fun byLabel(vararg words: String) = n.actions?.firstOrNull { a ->
            val t = a.title?.toString().orEmpty(); words.any { t.contains(it, ignoreCase = true) } }?.actionIntent
        @Suppress("DEPRECATION")
        fun extra(k: String) = e.getParcelable(k) as? android.app.PendingIntent
        val answer = extra(Notification.EXTRA_ANSWER_INTENT) ?: byLabel("answer", "accept")
        val decline = extra(Notification.EXTRA_DECLINE_INTENT) ?: byLabel("decline", "reject")
        val hangup = extra(Notification.EXTRA_HANG_UP_INTENT) ?: byLabel("hang up", "end call", "end")
        val callerNumber = PhoneContacts.findNumber(title, text)
        val callerName = callerNumber?.let(PhoneContacts::nameForNumber)
        val type = e.getInt(Notification.EXTRA_CALL_TYPE, 0) // 1 incoming, 2 ongoing, 3 screening
        // Samsung's dialer (observed on an S26, Android 17) marks a RINGING call as type 2 "ongoing", text
        // "Incoming call", with no Answer button (its own full-screen UI answers); dialling out is text
        // "Calling…"; once connected the text is empty and `when` is the connect time. Standard dialers
        // use type 1 + EXTRA_ANSWER_INTENT. Handle both.
        // For the phone's own SIM calls, Android's telephony state is the ground truth (Samsung's first
        // notification for a ringing call has empty text, like a connected one).
        val ringingNow = sbn.packageName.contains("incallui") || sbn.packageName.contains("dialer") || sbn.packageName == "com.android.server.telecom"
        val simRinging = ringingNow && runCatching {
            @Suppress("DEPRECATION") getSystemService(android.telephony.TelephonyManager::class.java).callState == android.telephony.TelephonyManager.CALL_STATE_RINGING
        }.getOrDefault(false)
        // The SIM state listener uses a single stable ID. Reuse it for the
        // system dialer's call notification too, so Answer acknowledgements,
        // ringing updates, and the later OFFHOOK update refer to the same call.
        val phoneStateCall = ringingNow && !KitbridgeInCallService.roleHeld(this)
        val callId = if (phoneStateCall) PHONE_CALL_ID else sbn.key
        val state = when {
            simRinging || type == 1 || type == 3 || text.contains("incoming", true) || (answer != null && hangup == null) -> "ringing"
            listOf("calling", "dial", "connecting", "ringing").any { text.contains(it, true) } -> "dialing"
            else -> "active"
        }
        Calls.remember(sbn.key, answer, decline, hangup, telecom = ringingNow)
        if (phoneStateCall) Calls.remember(PHONE_CALL_ID, answer, decline, hangup, telecom = true)
        if (live && state == "ringing") {
            Link.bump("calls")
        }
        android.util.Log.i("Kitbridge", "Call $state ($app)")
        val j = JSONObject().put("t", "call").put("id", callId).put("state", state).put("app", app).put("pkg", sbn.packageName)
            .put("name", callerName ?: title.ifEmpty { app }).put("number", callerNumber ?: "").put("detail", text)
            .put("since", if (state == "active" && n.`when` > 0) n.`when` else 0L)
            .put("can", org.json.JSONArray().apply {
                val telecom = Calls.canTelecom(this@BridgeService) && ringingNow // Telecom only controls the phone's own SIM calls
                if (state == "ringing") {
                    if (answer != null || telecom) put("answer")
                    if (decline != null || telecom || hangup != null) put("decline")
                } else if (hangup != null || telecom) put("hangup")
            })
        runCatching { avatar(n.getLargeIcon()?.loadDrawable(this), packageManager.getApplicationIcon(sbn.packageName)) }
            .getOrNull()?.let { j.put("photo", it) }
        // How this dialer builds its call notification (button labels and CallStyle fields, no personal data),
        // logged on the Mac so call handling can be checked against real devices.
        j.put("shape", JSONObject().put("callType", type).put("category", n.category).put("ongoing", sbn.isOngoing)
            .put("answerExtra", extra(Notification.EXTRA_ANSWER_INTENT) != null).put("declineExtra", extra(Notification.EXTRA_DECLINE_INTENT) != null)
            .put("hangUpExtra", extra(Notification.EXTRA_HANG_UP_INTENT) != null).put("chronometer", e.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
            .put("buttons", org.json.JSONArray(n.actions.orEmpty().map { it.title?.toString().orEmpty() })))
        Link.send(j)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        Calls.forget(sbn.key)
        Replies.forget(sbn.key)
        Link.send(JSONObject().put("t", "notif_rm").put("id", sbn.key))
    }
}

class SmsReceiver : BroadcastReceiver() {
    companion object {
        fun granted(c: Context) = c.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
    }

    override fun onReceive(c: Context, i: Intent) {
        if (!Link.on("msgs")) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(i) ?: return
        if (parts.isEmpty()) return
        // Android 15+ hides OTP text from notification listeners, so the SMS itself is sent for code
        // detection only. The message is shown on the Mac via the Messages app's notification (which can be replied to).
        Link.send(JSONObject().put("t", "otp").put("from", parts[0].displayOriginatingAddress)
            .put("text", parts.joinToString("") { it.displayMessageBody }))
    }
}

/** Persistent in-call route controls in Android's notification shade. */
object PhoneCallAudio {
    private const val CHANNEL = "call-audio"
    private const val NOTIFICATION_ID = 28
    private const val ACTION = "com.harshkit.phonebridge.CALL_AUDIO_ROUTE"

    fun show(context: Context) {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(android.app.NotificationChannel(CHANNEL, "Call audio", android.app.NotificationManager.IMPORTANCE_LOW))
        }
        val route = app.getSharedPreferences("bridge", Context.MODE_PRIVATE).getString("callAudioRoute", "phone") ?: "phone"
        val notification = Notification.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle("Kitbridge call audio")
            .setContentText("Current route: ${label(route)} · tap an option to switch")
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(action(app, "mac", "Kitbridge / Mac", 2801))
            .addAction(action(app, "earpiece", "Phone earpiece", 2802))
            .addAction(action(app, "speaker", "Phone speaker", 2803))
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    fun dismiss(context: Context) {
        context.getSystemService(android.app.NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    fun select(context: Context, route: String, sendToMac: Boolean) {
        if (route !in setOf("mac", "earpiece", "speaker")) return
        val app = context.applicationContext
        app.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit().putString("callAudioRoute", route).apply()
        if (sendToMac) Link.send(JSONObject().put("t", "call_audio_route").put("route", route))
        show(app)
    }

    private fun action(context: Context, route: String, title: String, requestCode: Int): Notification.Action {
        val intent = Intent(context, CallAudioRouteReceiver::class.java).setAction(ACTION).putExtra("route", route)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val pending = PendingIntent.getBroadcast(context, requestCode, intent, flags)
        return Notification.Action.Builder(android.R.drawable.sym_action_call, title, pending).build()
    }

    private fun label(route: String) = when (route) {
        "mac" -> "Kitbridge / Mac"
        "speaker" -> "Phone speaker"
        else -> "Phone earpiece"
    }
}

class CallAudioRouteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "com.harshkit.phonebridge.CALL_AUDIO_ROUTE") {
            PhoneCallAudio.select(context, intent.getStringExtra("route").orEmpty(), sendToMac = true)
        }
    }
}

/**
 * Phone -> Mac clipboard. Android 10+ blocks background clipboard reads, but the system still logs
 * "Denying clipboard access to <our package>" every time the clipboard changes while we hold a listener.
 * With READ_LOGS (granted over adb) we see that line, flash an invisible activity to gain focus for a
 * few ms, read the clip, and close. Same trick KDE Connect uses.
 */
object ClipWatch {
    private var started = false
    @Volatile private var proc: Process? = null
    /** True once we've seen any system ClipboardService line, i.e. Android granted log access. */
    @Volatile var healthy = false
    @Volatile private var restartNow = false
    @Volatile private var probeUntil = 0L
    @Volatile private var probeSkip = 0
    @Volatile var screens = 0 // Kitbridge screens currently showing; on screen the app is never denied, so the self-test waits
    val onScreen get() = screens > 0
    private lateinit var appCtx: Context

    fun start(c: Context) {
        synchronized(this) { if (started) return; started = true }
        val app = c.applicationContext
        appCtx = app
        val cm = app.getSystemService(ClipboardManager::class.java)
        Handler(Looper.getMainLooper()).post { cm.addPrimaryClipChangedListener {} }
        if (app.checkSelfPermission(Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) return
        thread(name = "clipwatch") {
            var wait = 500L
            while (true) {
                val began = System.currentTimeMillis()
                runCatching {
                    val since = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                    val p = Runtime.getRuntime().exec(arrayOf("logcat", "-T", since, "ClipboardService:E", "*:S"))
                    proc = p
                    probe(1500)
                    p.inputStream.bufferedReader().forEachLine { line ->
                        if (line.contains("Denying clipboard access")) healthy = true
                        if (line.contains(app.packageName) && probeSkip > 0 && System.currentTimeMillis() < probeUntil) {
                            probeSkip = 0; return@forEachLine // exactly one line: our own self-test, never a copy
                        }
                        if (line.contains(app.packageName)) trigger(app)
                    }
                }
                // A logcat that lived a while (or was restarted on purpose) comes back fast; one that keeps dying backs off to 30 s.
                wait = if (restartNow || System.currentTimeMillis() - began > 60_000 || healthy) 300L else minOf(wait * 2, 30_000L)
                restartNow = false
                Thread.sleep(wait)
            }
        }
    }

    /**
     * Android 13+ only grants log access to a logcat started while the app is on screen (the user taps
     * Allow). One started in the background after an update or reboot is silently blind, so the app
     * calls this from its screen until a real clipboard line has been seen.
     */
    @Volatile private var lastTrigger = 0L
    /** A copy was detected: read it once, even if several log lines fire for one copy. */
    fun trigger(c: Context) {
        val now = System.currentTimeMillis()
        if (!Link.on("clip_out") || now - lastTrigger < 1500) return
        lastTrigger = now
        Handler(Looper.getMainLooper()).postDelayed({  // let the copying app finish writing the clipboard
            c.applicationContext.startActivity(Intent(c, ClipActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }, 250)
    }

    fun restartIfBlind() { if (!healthy) { restartNow = true; proc?.destroy() } }

    /**
     * Self-test: read the clipboard from the background so Android logs a denial for us. If the watcher
     * doesn't see that line it's blind (no log access), and the phone says so. Skipped while the app is on
     * screen (it would never be denied there); the app re-runs it a moment after you leave it.
     */
    fun probe(delayMs: Long) = thread {
        Thread.sleep(delayMs)
        if (onScreen || !::appCtx.isInitialized) return@thread
        healthy = false
        probeSkip = 1
        probeUntil = System.currentTimeMillis() + 3000
        runCatching { appCtx.getSystemService(ClipboardManager::class.java).primaryClip }
        Thread.sleep(3000)
        probeSkip = 0
        if (onScreen) return@thread
        // Some Android vendors don't emit the ClipboardService denial line in logcat even
        // when READ_LOGS is granted. That makes this signal a false negative, not a missing
        // permission. The setup reminder must follow the permission state, not logcat output.
        BlindNotice.sync(appCtx)
    }


    /** Manual send (Quick Settings tile, share sheet): an image URI or text, straight to the Mac. */
    fun sendImage(c: Context, uri: Uri): Boolean {
        val bytes = readCapped(c, uri, 20 * 1024 * 1024) ?: return false
        Link.bump("clip")
        Link.send(JSONObject().put("t", "clip").put("img", Base64.encodeToString(bytes, Base64.NO_WRAP)))
        History.add("clip", JSONObject().put("dir", "out").put("img", true).put("text", "Photo"))
        android.util.Log.i("Kitbridge", "Clipboard to Mac: image")
        return true
    }

    /** Reads at most [max] bytes; bigger files are refused without ever being held in memory. */
    private fun readCapped(c: Context, uri: Uri, max: Int): ByteArray? = c.contentResolver.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf); if (n < 0) break
            if (out.size() + n > max) return null
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }

    fun push(c: Context) {
        val clip = c.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }
            ?: return android.util.Log.w("Kitbridge", "Clipboard read: empty or not allowed").let {}
        // Password managers mark secrets as sensitive; those never leave the phone.
        val x = clip.description.extras
        if (x?.getBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE) == true || x?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            return android.util.Log.i("Kitbridge", "Clipboard: marked sensitive, not sent").let {}
        val item = clip.getItemAt(0)
        val uri = item.uri
        if (uri != null && c.contentResolver.getType(uri)?.startsWith("image/") == true) {
            if (uri.authority == "com.harshkit.phonebridge.img") return // our own copy of a Mac image
            if (!sendImage(c, uri)) android.util.Log.w("Kitbridge", "Clipboard image not sent (unreadable or over 20 MB)")
        } else {
            val t = item.coerceToText(c)?.toString() ?: return
            if (t.isEmpty() || t == Link.lastClip) return android.util.Log.i("Kitbridge", "Clipboard: same as last, skipped").let {}
            Link.lastClip = t
            Link.bump("clip")
            Link.send(JSONObject().put("t", "clip").put("text", t))
            History.add("clip", JSONObject().put("dir", "out").put("text", t))
            android.util.Log.i("Kitbridge", "Clipboard to Mac: text")
        }
    }
}

/** Invisible, focus-grabbing activity: reads the clipboard the instant it has focus, then disappears. */
class ClipActivity : Activity() {
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) return
        runCatching { ClipWatch.push(this) }.onFailure { android.util.Log.w("Kitbridge", "Clipboard read failed: ${it.javaClass.simpleName}") }
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}

/** The "Send to Mac" direct-share shortcut (top row of the share sheet), named after your paired Mac. */
fun publishShareShortcut(c: Context) = runCatching {
    val sm = c.getSystemService(android.content.pm.ShortcutManager::class.java)
    val name = Link.macName.ifEmpty { "Mac" }
    sm.pushDynamicShortcut(android.content.pm.ShortcutInfo.Builder(c, "send_to_mac")
        .setShortLabel("Send to $name".take(25)).setLongLabel("Send to $name")
        .setIcon(android.graphics.drawable.Icon.createWithResource(c, R.mipmap.ic_launcher))
        .setCategories(setOf("com.harshkit.phonebridge.SEND_TO_MAC"))
        .setLongLived(true)
        .setIntent(Intent(c, SendActivity::class.java).setAction(Intent.ACTION_SEND))
        .build())
}

/** "Turn on copy to Mac" — shown only while Android hasn't granted the log access the clipboard watcher needs. */
object BlindNotice {
    private const val ID = 7
    fun sync(c: Context) {
        if (c.checkSelfPermission(Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED) hide(c)
        else show(c)
    }
    fun show(c: Context) {
        if (c.checkSelfPermission(Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED) return hide(c)
        val nm = c.getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel("setup", "Setup", android.app.NotificationManager.IMPORTANCE_DEFAULT))
        val open = android.app.PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
        nm.notify(ID, Notification.Builder(c, "setup")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Clipboard sync needs setup")
            .setContentText("Reconnect this phone to Kitbridge on your Mac to finish clipboard setup.")
            .setContentIntent(open).setAutoCancel(true).build())
    }
    fun hide(c: Context) = c.getSystemService(android.app.NotificationManager::class.java).cancel(ID)
}

/** Quick Settings tile "Send to Mac": one tap sends whatever is on the clipboard, no log access needed. */
class ClipTile : android.service.quicksettings.TileService() {
    override fun onStartListening() {
        qsTile?.apply { state = android.service.quicksettings.Tile.STATE_INACTIVE; updateTile() }
    }
    override fun onClick() {
        val i = Intent(this, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34)
            startActivityAndCollapse(android.app.PendingIntent.getActivity(this, 0, i, android.app.PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
}

/**
 * Share → "Send to Mac" from any app. Any app can open this screen, so the input is untrusted:
 * only shared content:// items (never our own files or file:// paths), and you confirm with a tap,
 * which another app can't do for you.
 */
class SendActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Link.ctx = applicationContext
        val uri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            ?.takeIf { it.scheme == "content" && it.authority != "com.harshkit.phonebridge.img" }
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        if (uri == null && text.isNullOrEmpty()) return finish()
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (uri != null) "Send this image to your Mac?" else "Send this text to your Mac?")
            .apply { if (uri == null) setMessage(text!!.take(200) + if (text.length > 200) "…" else "") else setView(
                android.widget.ImageView(this@SendActivity).apply {
                    adjustViewBounds = true; maxHeight = (240 * resources.displayMetrics.density).toInt()
                    runCatching { setImageURI(uri) }
                }) }
            .setPositiveButton("Send") { _, _ -> send(uri, text) }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
            // Ignore taps while another app draws over the dialog (tapjacking).
            .run { listOf(android.content.DialogInterface.BUTTON_POSITIVE, android.content.DialogInterface.BUTTON_NEGATIVE).forEach { getButton(it)?.filterTouchesWhenObscured = true } }
    }

    private fun send(uri: Uri?, text: String?) {
        val ok = Link.connected && runCatching {
            when {
                uri != null -> ClipWatch.sendImage(this, uri)
                !text.isNullOrEmpty() -> {
                    Link.lastClip = text; Link.bump("clip"); Link.send(JSONObject().put("t", "clip").put("text", text))
                    History.add("clip", JSONObject().put("dir", "out").put("text", text)); true
                }
                else -> false
            }
        }.getOrDefault(false)
        Toast.makeText(this, if (ok) "Sent to your Mac — press ⌘V" else "Your Mac isn't connected", Toast.LENGTH_SHORT).show()
        finish()
    }
}

/** Serves the last image the Mac copied, so it can sit on the Android clipboard as a content:// URI. */
class ImageProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = Link.clipMime
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File(context!!.cacheDir, "clip.png"), ParcelFileDescriptor.MODE_READ_ONLY)
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
    override fun insert(u: Uri, v: ContentValues?) = null
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
}

/**
 * Reply from the Mac. Apps like WhatsApp and Messages put a "Reply" action with a text field
 * (RemoteInput) on their notifications; we keep it and, when the Mac sends text, fire it exactly
 * as the notification shade would.
 */
/** Reads Google/device contacts locally and syncs a private name-number index to the paired Mac. */
object PhoneContacts {
    private data class SyncedContact(val name: String, val dial: String, val photo: String?)
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var index: Map<String, String> = emptyMap()
    @Volatile private var photos: Map<String, String> = emptyMap()
    @Volatile private var observer: ContentObserver? = null
    private val lock = Any()

    fun enabled() = Link.prefs.getBoolean("contacts_sync", true)

    fun start(context: Context) {
        if (!enabled() || context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return
        synchronized(lock) {
            if (observer == null) {
                observer = object : ContentObserver(mainHandler) {
                    private var pending: Runnable? = null
                    override fun onChange(selfChange: Boolean) {
                        pending?.let(mainHandler::removeCallbacks)
                        pending = Runnable { syncNow() }.also { mainHandler.postDelayed(it, 1200) }
                    }
                }
                context.contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, observer!!)
            }
        }
        syncNow()
    }

    fun stop(context: Context) {
        synchronized(lock) {
            observer?.let { runCatching { context.contentResolver.unregisterContentObserver(it) } }
            observer = null
        }
    }

    fun syncNow() {
        val context = Link.ctx
        if (!enabled() || context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return
        worker.execute {
            val rows = LinkedHashMap<String, SyncedContact>()
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.PHOTO_URI)
            runCatching {
                context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                    val nameCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    val numberCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                    val photoCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_URI)
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(nameCol)?.trim().orEmpty()
                        val dial = cursor.getString(numberCol)?.trim().orEmpty()
                        val digits = dial.filter(Char::isDigit)
                        if (name.isNotEmpty() && digits.length in 7..15) {
                            val photoUri = cursor.getString(photoCol)
                            rows[digits] = SyncedContact(name, dial, photoUri?.let { contactThumbnail(context, it) })
                        }
                    }
                }
            }.onFailure { android.util.Log.w("Kitbridge", "Contact sync failed: ${it.javaClass.simpleName}") }
            index = rows.mapValues { it.value.name }
            photos = rows.mapNotNull { (number, contact) -> contact.photo?.let { number to it } }.toMap()
            if (!Link.connected) return@execute
            val entries = rows.map { (number, contact) -> JSONObject().put("number", number).put("name", contact.name)
                .put("dial", contact.dial.ifBlank { number }).apply { contact.photo?.let { put("photo", it) } } }
            if (entries.isEmpty()) {
                Link.send(JSONObject().put("t", "contacts").put("reset", true).put("done", true).put("items", org.json.JSONArray()))
            } else {
                entries.chunked(100).forEachIndexed { i, batch ->
                    Link.send(JSONObject().put("t", "contacts").put("reset", i == 0).put("done", i == (entries.size - 1) / 100)
                        .put("items", org.json.JSONArray(batch)))
                }
            }
            android.util.Log.i("Kitbridge", "Synced ${rows.size} contact numbers")
        }
    }

    private fun contactThumbnail(context: Context, uriString: String): String? = runCatching {
        val uri = Uri.parse(uriString)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        val sample = Integer.highestOneBit(maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 144)).coerceAtLeast(1)
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val source = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return@runCatching null
        val side = minOf(source.width, source.height)
        val square = Bitmap.createBitmap(source, (source.width - side) / 2, (source.height - side) / 2, side, side)
        val thumb = Bitmap.createScaledBitmap(square, 112, 112, true)
        val bytes = ByteArrayOutputStream().use { out -> thumb.compress(Bitmap.CompressFormat.JPEG, 68, out); out.toByteArray() }
        if (square !== source) square.recycle()
        if (thumb !== square) thumb.recycle()
        source.recycle()
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }.getOrNull()

    fun nameForNumber(number: String): String? {
        val digits = number.filter(Char::isDigit)
        if (digits.isEmpty()) return null
        return index[digits] ?: index.entries.firstOrNull { (candidate, _) ->
            minOf(candidate.length, digits.length) >= 7 && (candidate.endsWith(digits) || digits.endsWith(candidate))
        }?.value
    }

    fun photoForNumber(number: String): String? {
        val digits = number.filter(Char::isDigit)
        if (digits.isEmpty()) return null
        return photos[digits] ?: photos.entries.firstOrNull { (candidate, _) ->
            minOf(candidate.length, digits.length) >= 7 && (candidate.endsWith(digits) || digits.endsWith(candidate))
        }?.value
    }

    fun findNumber(vararg fields: String): String? {
        val pattern = Regex("(?<![0-9])\\+?[0-9][0-9 .()\\-]{5,}[0-9](?![0-9])")
        for (field in fields) for (match in pattern.findAll(field)) {
            val value = match.value.trim()
            if (value.filter(Char::isDigit).length in 7..15) return value
        }
        return null
    }
}

/** The phone's own call buttons, kept per call notification, pressed when you click them on the Mac. */
object Calls {
    private val simCalls = HashSet<String>() // the phone's own SIM calls: only these may use TelecomManager
    private val acts = HashMap<String, Map<String, android.app.PendingIntent?>>()
    @Synchronized fun remember(key: String, answer: android.app.PendingIntent?, decline: android.app.PendingIntent?, hangup: android.app.PendingIntent?, telecom: Boolean) {
        acts[key] = mapOf("answer" to answer, "decline" to decline, "hangup" to hangup)
        if (telecom) simCalls += key else simCalls -= key
        if (acts.size > 20) acts.remove(acts.keys.first())
    }
    @Synchronized fun forget(key: String) { acts.remove(key); simCalls -= key }
    fun canTelecom(c: Context) = c.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED

    /** Press the call's own button; for the phone's own calls without one (Samsung), use Telecom directly. */
    fun act(c: Context, key: String, what: String): Boolean {
        val m = synchronized(this) { acts[key] } ?: return false.also { android.util.Log.w("Kitbridge", "Call $what: unknown call") }
        val pi = m[what] ?: if (what == "decline") m["hangup"] else null
        if (pi != null) return runCatching { pi.send(); android.util.Log.i("Kitbridge", "Call $what pressed"); true }.getOrDefault(false)
        if (key !in synchronized(this) { simCalls }) return false.also { android.util.Log.w("Kitbridge", "Call $what: not a phone call, no button") }
        if (!canTelecom(c)) return false.also { android.util.Log.w("Kitbridge", "Call $what: no button, no Telecom permission") }
        return runCatching {
            val tm = c.getSystemService(android.telecom.TelecomManager::class.java)
            @Suppress("DEPRECATION")
            val ok = if (what == "answer") { tm.acceptRingingCall(); true } else tm.endCall()
            android.util.Log.i("Kitbridge", "Call $what via Telecom: $ok"); ok
        }.getOrElse { android.util.Log.w("Kitbridge", "Call $what via Telecom failed: ${it.javaClass.simpleName}"); false }
    }

    /**
     * "Call from Mac". With CALL_PHONE, Telecom places the call directly (no screen to open, so Android's
     * background-launch limits don't apply). Without it, or for * / # codes (USSD), a notification on the
     * phone offers "tap to dial", since opening the dialer from the background is blocked on recent Android.
     * Returns what happened: "placed", "notified" or "error".
     */
    fun dial(c: Context, number: String): String {
        val num = number.trim()
        if (!num.matches(Regex("""[0-9+*#() .\-]{3,32}"""))) return "error"
        val code = num.contains('*') || num.contains('#')
        val uri = Uri.fromParts("tel", num, null)
        val granted = c.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        if (granted && !code) runCatching {
            c.getSystemService(android.telecom.TelecomManager::class.java).placeCall(uri, Bundle())
            android.util.Log.i("Kitbridge", "Call placed from Mac"); return "placed"
        }.onFailure { android.util.Log.w("Kitbridge", "placeCall failed: ${it.javaClass.simpleName}") }
        return runCatching {
            val nm = c.getSystemService(android.app.NotificationManager::class.java)
            nm.createNotificationChannel(android.app.NotificationChannel("dial", "Calls from Mac", android.app.NotificationManager.IMPORTANCE_HIGH))
            val tap = android.app.PendingIntent.getActivity(c, 0, Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(8, Notification.Builder(c, "dial").setSmallIcon(android.R.drawable.sym_action_call)
                .setContentTitle("Call $num").setContentText("Tap to dial (sent from your Mac)")
                .setContentIntent(tap).setAutoCancel(true).build())
            android.util.Log.i("Kitbridge", "Dial offered as notification"); "notified"
        }.getOrDefault("error")
    }
}

object Replies {
    private val actions = object : LinkedHashMap<String, Notification.Action>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Notification.Action>) = size > 200
    }
    private val repliedAt = object : LinkedHashMap<String, Long>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Long>) = size > 200
    }

    @Synchronized fun remember(key: String, a: Notification.Action) { actions[key] = a }
    @Synchronized fun forget(key: String) { actions.remove(key) }
    @Synchronized fun justReplied(key: String) = (repliedAt[key] ?: 0) > System.currentTimeMillis() - 4000

    fun send(c: Context, key: String, text: String): Boolean {
        // Remembered action, or (after a restart/update wiped memory) the live notification's own Reply action.
        val a = synchronized(this) { actions[key] }
            ?: runCatching {
                val svc = BridgeService.instance
                svc?.activeNotifications?.firstOrNull { it.key == key && svc.shareable(it) != null } // only what you share with the Mac
            }.getOrNull()?.notification?.let(BridgeService::replyAction)
            ?: return false.also { android.util.Log.w("Kitbridge", "Reply failed: notification no longer on the phone") }
        return try {
            val inputs = a.remoteInputs
            val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
            val fill = Intent()
            android.app.RemoteInput.addResultsToIntent(inputs, fill, results)
            synchronized(this) { repliedAt[key] = System.currentTimeMillis() }
            a.actionIntent.send(c, 0, fill)
            android.util.Log.i("Kitbridge", "Reply sent via ${a.actionIntent.creatorPackage}")
            true
        } catch (e: Exception) { android.util.Log.w("Kitbridge", "Reply failed: ${e.javaClass.simpleName}"); false }
    }
}

/** Last 20 calls, messages and clipboard items, in the app's private storage on the phone only. */
object History {
    private const val MAX = 20
    @Synchronized fun add(kind: String, item: JSONObject) = runCatching {
        item.put("text", item.optString("text").take(2000))
        val old = list(kind); val next = org.json.JSONArray().put(item.put("t", System.currentTimeMillis()))
        for (i in 0 until minOf(old.length(), MAX - 1)) next.put(old.get(i))
        Link.prefs.edit().putString("h_$kind", next.toString()).apply()
    }
    @Synchronized fun list(kind: String) = runCatching { org.json.JSONArray(Link.prefs.getString("h_$kind", "[]")) }.getOrDefault(org.json.JSONArray())
    /** Removes the item with this timestamp (not a position, so a new arrival can't shift what you delete). */
    @Synchronized fun remove(kind: String, t: Long) {
        val a = list(kind); val keep = org.json.JSONArray()
        for (i in 0 until a.length()) a.getJSONObject(i).let { if (it.optLong("t") != t) keep.put(it) }
        Link.prefs.edit().putString("h_$kind", keep.toString()).apply()
    }
    @Synchronized fun clear(kind: String) = Link.prefs.edit().remove("h_$kind").apply()
}

/** Mirrors only the phone's 50 most recent call-log entries to the paired Mac. */
object PhoneCallLog {
    private var observer: ContentObserver? = null
    private val main = Handler(Looper.getMainLooper())
    private var pendingSync: Runnable? = null
    private var lastPayload = ""

    @Synchronized fun start(context: Context) {
        val app = context.applicationContext
        if (app.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return
        if (observer == null) {
            observer = object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) = syncSoon()
            }
            runCatching { app.contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, observer!!) }
                .onFailure { observer = null; android.util.Log.w("Kitbridge", "Call-log observer failed: ${it.javaClass.simpleName}") }
        }
        syncNow()
    }

    @Synchronized fun stop(context: Context) {
        observer?.let { runCatching { context.contentResolver.unregisterContentObserver(it) } }
        observer = null
        pendingSync?.let(main::removeCallbacks)
        pendingSync = null
    }

    fun syncSoon() {
        synchronized(this) {
            pendingSync?.let(main::removeCallbacks)
            pendingSync = Runnable { syncNow() }.also { main.postDelayed(it, 700) }
        }
    }

    @Synchronized fun syncNow() {
        val context = Link.ctx
        if (context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return
        val entries = org.json.JSONArray()
        val projection = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE)
        val order = "${CallLog.Calls.DATE} DESC"
        runCatching {
            context.contentResolver.query(CallLog.Calls.CONTENT_URI, projection, null, null, order)?.use { cursor ->
                val numberColumn = cursor.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
                val nameColumn = cursor.getColumnIndexOrThrow(CallLog.Calls.CACHED_NAME)
                val typeColumn = cursor.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                val dateColumn = cursor.getColumnIndexOrThrow(CallLog.Calls.DATE)
                while (cursor.moveToNext() && entries.length() < 50) {
                    val number = cursor.getString(numberColumn).orEmpty()
                    val name = cursor.getString(nameColumn).orEmpty().ifBlank { number.ifBlank { "Unknown caller" } }
                    val direction = when (cursor.getInt(typeColumn)) {
                        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                        CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE, CallLog.Calls.BLOCKED_TYPE -> "missed"
                        else -> "incoming"
                    }
                    entries.put(JSONObject().put("t", cursor.getLong(dateColumn)).put("number", number)
                        .put("name", name).put("direction", direction).put("app", "Phone"))
                }
            }
        }.onFailure { android.util.Log.w("Kitbridge", "Phone call-log read failed: ${it.javaClass.simpleName}") }
        val payload = entries.toString()
        if (payload == lastPayload) return
        lastPayload = payload
        Link.send(JSONObject().put("t", "history").put("kind", "calls").put("source", "phone").put("items", entries))
    }
}

/** High-priority unlock alert with confirmation and one-tap remote lock actions. */
object MacUnlockAlert {
    private const val CHANNEL = "mac-security"
    private const val ALERT_ID = 4141

    fun show(context: Context, at: Long) {
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, "Mac security", android.app.NotificationManager.IMPORTANCE_HIGH))
        fun action(code: String, title: String, requestCode: Int): Notification.Action {
            val intent = Intent(context, SecurityActionReceiver::class.java).setAction(code)
            val pending = android.app.PendingIntent.getBroadcast(context, requestCode, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
            return Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, android.R.drawable.ic_lock_lock), title, pending).build()
        }
        val whenText = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(Date(at * 1000))
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("${Link.macName.ifEmpty { "Your Mac" }} was unlocked")
            .setContentText("$whenText · Kitbridge · Wi-Fi")
            .setCategory(Notification.CATEGORY_EVENT)
            .setAutoCancel(true)
            .addAction(action(SecurityActionReceiver.CONFIRM, "It was me", 4142))
            .addAction(action(SecurityActionReceiver.LOCK, "Wasn't me, lock", 4143))
            .build()
        nm.notify(ALERT_ID, notification)
    }
}

class SecurityActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Link.ctx = context.applicationContext
        val action = when (intent.action) {
            CONFIRM -> "mac.unlockConfirm"
            LOCK -> "mac.lockRequest"
            else -> return
        }
        Link.queueMacSecurityAction(action)
        context.getSystemService(android.app.NotificationManager::class.java).cancel(4141)
    }

    companion object {
        const val CONFIRM = "com.harshkit.phonebridge.SECURITY_CONFIRM"
        const val LOCK = "com.harshkit.phonebridge.SECURITY_LOCK"
    }
}
