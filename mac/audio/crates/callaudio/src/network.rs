//! Finds the phone the way the user chose: USB cable, the same Wi-Fi or wired
//! network, the phone's hotspot, Tailscale, or an address they typed. Nothing
//! here is tied to one phone or Mac; every address is discovered or entered.

use std::net::{Ipv4Addr, TcpStream, ToSocketAddrs};
use std::path::PathBuf;
use std::process::Command;
use std::thread;
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};

use crate::adb::{Adb, AdbDevice, ConnectFailure};

/// The port `adb tcpip` makes the phone listen on.
pub const ADB_PORT: u16 = 5555;
const PROBE_TIMEOUT: Duration = Duration::from_millis(1500);
const AUTHORIZE_WAIT: Duration = Duration::from_secs(4);
const TAILSCALE_CLIS: [&str; 3] = [
    "/Applications/Tailscale.app/Contents/MacOS/Tailscale",
    "/opt/homebrew/bin/tailscale",
    "/usr/local/bin/tailscale",
];

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ConnectionMode {
    /// USB when plugged in, otherwise the first wireless route that answers.
    #[default]
    Automatic,
    Usb,
    /// Same Wi-Fi or wired network: the address saved during wireless
    /// set-up, or a phone advertising Android's wireless debugging.
    Wifi,
    /// The Mac's Wi-Fi joined to the phone's hotspot.
    Hotspot,
    Tailscale,
    /// An address the user typed: `host` or `host:port`.
    Address,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum Via {
    Usb,
    Wifi,
    Hotspot,
    Tailscale,
    Address,
}

impl Via {
    pub fn label(self) -> &'static str {
        match self {
            Self::Usb => "USB cable",
            Self::Wifi => "Wi-Fi",
            Self::Hotspot => "the phone's hotspot",
            Self::Tailscale => "Tailscale",
            Self::Address => "a custom address",
        }
    }

    /// Audio held back to ride out the link's jitter, in milliseconds.
    pub fn buffer_ms(self) -> u32 {
        match self {
            // Call audio arrives as 20 ms packets. Two packets are too tight
            // when Android's capture thread or Wi-Fi delivery jitters briefly;
            // three packets smooth those gaps without a large latency penalty.
            Self::Usb | Self::Wifi => 60,
            Self::Hotspot | Self::Address => 80,
            Self::Tailscale => 120,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ConnectionPrefs {
    pub mode: ConnectionMode,
    /// `ip:port` saved by [`set_up_wireless`].
    pub wifi_address: Option<String>,
    pub custom_address: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Target {
    /// The adb serial: a USB serial number or `ip:port`.
    pub serial: String,
    pub via: Via,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TailscalePeer {
    pub name: String,
    pub address: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WirelessSetup {
    /// `ip:port` on each of the phone's Wi-Fi interfaces, the Wi-Fi client first.
    pub addresses: Vec<String>,
}

pub fn find_phone(adb: &Adb, prefs: &ConnectionPrefs) -> Result<Target, String> {
    let devices = adb.devices().map_err(|error| error.to_string())?;
    match prefs.mode {
        ConnectionMode::Usb => usb(&devices),
        ConnectionMode::Wifi => wifi(adb, &devices, prefs.wifi_address.as_deref()),
        ConnectionMode::Hotspot => hotspot(adb, &devices),
        ConnectionMode::Tailscale => tailscale(adb, &devices),
        ConnectionMode::Address => {
            let typed = prefs
                .custom_address
                .as_deref()
                .ok_or("Type the phone's address in Settings first.")?;
            reach(adb, &devices, &normalize_address(typed)?, Via::Address)
        }
        ConnectionMode::Automatic => automatic(adb, &devices, prefs),
    }
}

/// With the phone on USB: turns on adb over Wi-Fi (until the phone restarts)
/// and returns the addresses to reach it at.
pub fn set_up_wireless(adb: &Adb) -> Result<WirelessSetup, String> {
    let devices = adb.devices().map_err(|error| error.to_string())?;
    let target = usb(&devices)?;
    let interfaces = adb
        .shell(&target.serial, "ip -f inet addr")
        .map_err(|error| error.to_string())?;
    let addresses = parse_phone_addresses(&interfaces)
        .into_iter()
        .map(|ip| format!("{ip}:{ADB_PORT}"))
        .collect();
    adb.tcpip(&target.serial, ADB_PORT)
        .map_err(|error| error.to_string())?;
    Ok(WirelessSetup { addresses })
}

/// The router of the Mac's Wi-Fi network. On the phone's hotspot that is the phone.
pub fn wifi_router() -> Option<String> {
    let ports = Command::new("/usr/sbin/networksetup")
        .arg("-listallhardwareports")
        .output()
        .ok()?;
    let interface = parse_wifi_interface(&String::from_utf8_lossy(&ports.stdout))?;
    let router = Command::new("/usr/sbin/ipconfig")
        .args(["getoption", &interface, "router"])
        .output()
        .ok()?;
    let router = String::from_utf8_lossy(&router.stdout).trim().to_owned();
    router.parse::<Ipv4Addr>().ok().map(|_| router)
}

pub fn tailscale_android_peers() -> Result<Vec<TailscalePeer>, String> {
    let cli = TAILSCALE_CLIS
        .iter()
        .map(PathBuf::from)
        .find(|path| path.exists())
        .ok_or("Tailscale isn't installed on this Mac (tailscale.com/download).")?;
    let output = Command::new(cli)
        .args(["status", "--json"])
        .output()
        .map_err(|error| format!("Couldn't run Tailscale: {error}"))?;
    if !output.status.success() {
        return Err("Tailscale isn't running or signed in on this Mac.".to_owned());
    }
    parse_tailscale_status(&String::from_utf8_lossy(&output.stdout))
}

fn usb(devices: &[AdbDevice]) -> Result<Target, String> {
    if let Some(device) = devices.iter().find(|d| d.usb && d.is_ready()) {
        return Ok(Target {
            serial: device.serial.clone(),
            via: Via::Usb,
        });
    }
    if devices.iter().any(|d| d.usb && d.state == "unauthorized") {
        return Err("The phone is plugged in but hasn't allowed this Mac. \
                    Unlock it and tap Allow on the USB debugging prompt."
            .to_owned());
    }
    Err(
        "No phone on USB. Mac call audio needs an authorized Android debugging connection. Turn on Wireless debugging, \
         or connect the phone by USB with USB debugging enabled and choose Kitbridge Settings › \
         Set up Wi-Fi fallback using USB. With both connections off, Android keeps cellular call audio on the phone."
            .to_owned(),
    )
}

fn wifi(adb: &Adb, devices: &[AdbDevice], saved: Option<&str>) -> Result<Target, String> {
    // Reuse a Wireless debugging transport that has already been paired and
    // connected. Its TLS port is assigned by Android and may not be visible
    // through mDNS on routers that filter multicast traffic.
    if let Some(target) = connected_wifi(devices) {
        return Ok(target);
    }
    let mut last_error = None;
    if let Some(address) = saved {
        match reach(adb, devices, address, Via::Wifi) {
            Ok(target) => return Ok(target),
            Err(error) => last_error = Some(error),
        }
    }
    match adb.mdns_addresses() {
        Ok(addresses) => {
            for address in addresses {
                match reach(adb, devices, &address, Via::Wifi) {
                    Ok(target) => return Ok(target),
                    Err(error) => last_error = Some(error),
                }
            }
        }
        Err(error) => log::warn!("logName=mdnsLookupFailed, error={error}"),
    }
    Err(last_error.unwrap_or_else(|| {
        "No Android debugging connection found. Enable paired Wireless debugging, or connect once by USB \
         and choose Kitbridge Settings › Set up Wi-Fi fallback using USB. The phone and Mac must be able \
         to reach each other on the current network."
            .to_owned()
    }))
}

fn connected_wifi(devices: &[AdbDevice]) -> Option<Target> {
    devices
        .iter()
        .find(|device| !device.usb && device.is_ready())
        .map(|device| Target {
            serial: device.serial.clone(),
            via: Via::Wifi,
        })
}

fn hotspot(adb: &Adb, devices: &[AdbDevice]) -> Result<Target, String> {
    let router = wifi_router().ok_or(
        "The Mac's Wi-Fi isn't connected. Turn on the phone's hotspot and join it from the Mac's Wi-Fi menu.",
    )?;
    let address = format!("{router}:{ADB_PORT}");
    if !answers(&address) {
        return Err(format!(
            "The Mac's Wi-Fi router ({router}) isn't the phone. Join the phone's hotspot \
             from the Mac's Wi-Fi menu; if you have, set up wireless with the cable again \
             (the phone forgets it when it restarts)."
        ));
    }
    reach(adb, devices, &address, Via::Hotspot)
}

fn tailscale(adb: &Adb, devices: &[AdbDevice]) -> Result<Target, String> {
    let peers = tailscale_android_peers()?;
    if peers.is_empty() {
        return Err(
            "No Android phone is online in Tailscale. Open Tailscale on the phone \
                    and sign in with the same account."
                .to_owned(),
        );
    }
    let mut last_error = String::new();
    for peer in peers {
        match reach(
            adb,
            devices,
            &format!("{}:{ADB_PORT}", peer.address),
            Via::Tailscale,
        ) {
            Ok(target) => return Ok(target),
            Err(error) => last_error = error,
        }
    }
    Err(last_error)
}

fn automatic(adb: &Adb, devices: &[AdbDevice], prefs: &ConnectionPrefs) -> Result<Target, String> {
    let mut devices = devices.to_vec();
    let usb_failure = match usb(&devices) {
        Ok(target) => return Ok(target),
        Err(reason) => reason,
    };
    // ADB keeps the last Wi-Fi transport in its server after a network change.
    // Clear an offline transport before looking up the phone on its new subnet.
    if !devices
        .iter()
        .any(|device| !device.usb && device.is_ready())
        && devices
            .iter()
            .any(|device| !device.usb && device.state == "offline")
    {
        match adb.restart_server().and_then(|_| adb.devices()) {
            Ok(refreshed) => devices = refreshed,
            Err(error) => log::warn!("logName=staleAdbRecoveryFailed, error={error}"),
        }
    }
    // Calls arrive over the authenticated Kitbridge connection, so the Mac
    // already knows the phone's current Wi-Fi address. Reuse that live ADB
    // transport before invoking network discovery (mDNS/router/VPN checks can
    // be slow or filtered on some Wi-Fi networks).
    if let Some(device) = connected_wifi(&devices) {
        let via = classify(&device.serial, None);
        return Ok(Target {
            serial: device.serial,
            via,
        });
    }
    if let Some(saved) = prefs.wifi_address.as_deref() {
        if answers(saved) {
            match reach(adb, &devices, saved, Via::Wifi) {
                Ok(target) => return Ok(target),
                Err(error) => log::debug!("logName=savedPhoneAddressFailed, error={error}"),
            }
        }
    }

    // Only use system network and VPN discovery after trying the phone that
    // Kitbridge is actively connected to.
    let router = wifi_router();
    let mut candidates: Vec<(String, Via)> = Vec::new();
    if let Ok(addresses) = adb.mdns_addresses() {
        candidates.extend(addresses.into_iter().map(|address| (address, Via::Wifi)));
    }
    if let Some(router) = &router {
        candidates.push((format!("{router}:{ADB_PORT}"), Via::Hotspot));
    }
    match tailscale_android_peers() {
        Ok(peers) => candidates.extend(
            peers
                .into_iter()
                .map(|peer| (format!("{}:{ADB_PORT}", peer.address), Via::Tailscale)),
        ),
        Err(reason) => log::debug!("logName=tailscaleSkipped, reason={reason:?}"),
    }
    let mut last_error = None;
    for (address, via) in candidates {
        if answers(&address) {
            match reach(adb, &devices, &address, via) {
                Ok(target) => return Ok(target),
                Err(error) => last_error = Some(error),
            }
        }
    }
    Err(last_error.unwrap_or(usb_failure))
}

/// Connects adb to `address` (or reuses a live connection) and waits for the
/// phone to accept this Mac.
fn reach(adb: &Adb, devices: &[AdbDevice], address: &str, via: Via) -> Result<Target, String> {
    let target = || Target {
        serial: address.to_owned(),
        via,
    };
    if devices.iter().any(|d| d.serial == address && d.is_ready()) {
        return Ok(target());
    }
    let connection = adb.connect(address).map_err(|error| error.to_string())?;
    let connection = match connection {
        Err(ConnectFailure::NoRoute) => {
            // ADB can be left running under a different app's local-network
            // permission context. Restart it once under Kitbridge, then retry.
            adb.restart_server().map_err(|error| error.to_string())?;
            adb.connect(address).map_err(|error| error.to_string())?
        }
        other => other,
    };
    match connection {
        Ok(()) => {}
        Err(failure) => return Err(failure.explain(address)),
    }
    let deadline = Instant::now() + AUTHORIZE_WAIT;
    loop {
        let state = adb
            .devices()
            .map_err(|error| error.to_string())?
            .into_iter()
            .find(|d| d.serial == address)
            .map(|d| d.state);
        match state.as_deref() {
            Some("device") => return Ok(target()),
            Some("unauthorized") if Instant::now() >= deadline => {
                return Err(ConnectFailure::Unauthorized.explain(address))
            }
            Some(other) if Instant::now() >= deadline => {
                return Err(format!(
                    "{address} is {other}. Unlock the phone and try again."
                ))
            }
            None => return Err(format!("adb lost the connection to {address}.")),
            Some(_) => thread::sleep(Duration::from_millis(250)),
        }
    }
}

fn answers(address: &str) -> bool {
    address
        .to_socket_addrs()
        .ok()
        .and_then(|mut addresses| addresses.next())
        .is_some_and(|socket| TcpStream::connect_timeout(&socket, PROBE_TIMEOUT).is_ok())
}

fn classify(serial: &str, router: Option<&str>) -> Via {
    let host = serial.rsplit_once(':').map_or(serial, |(host, _)| host);
    match host.parse::<Ipv4Addr>() {
        Ok(ip) if is_tailscale(ip) => Via::Tailscale,
        _ if router == Some(host) => Via::Hotspot,
        _ => Via::Wifi,
    }
}

/// Tailscale hands out addresses from the 100.64.0.0/10 shared range.
fn is_tailscale(ip: Ipv4Addr) -> bool {
    let [first, second, ..] = ip.octets();
    first == 100 && (64..=127).contains(&second)
}

/// Accepts `host` or `host:port` (port defaults to 5555).
pub fn normalize_address(typed: &str) -> Result<String, String> {
    let typed = typed.trim();
    let (host, port) = match typed.rsplit_once(':') {
        Some((host, port)) => {
            let port: u16 = port
                .parse()
                .ok()
                .filter(|port| *port > 0)
                .ok_or_else(|| format!("“{port}” isn't a port number."))?;
            (host, port)
        }
        None => (typed, ADB_PORT),
    };
    let valid_host = !host.is_empty()
        && host.len() <= 253
        && host
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-');
    if !valid_host {
        return Err(format!("“{typed}” isn't an IP address or host name."));
    }
    Ok(format!("{host}:{port}"))
}

/// IPv4 addresses on the phone's Wi-Fi interfaces from `ip -f inet addr`.
pub fn parse_phone_addresses(output: &str) -> Vec<String> {
    let mut found: Vec<(String, String)> = output
        .lines()
        .map(str::trim)
        .filter(|line| line.starts_with("inet "))
        .filter_map(|line| {
            let fields: Vec<&str> = line.split_whitespace().collect();
            let ip = fields.get(1)?.split('/').next()?.to_owned();
            let interface = (*fields.last()?).to_owned();
            interface.starts_with("wlan").then_some((interface, ip))
        })
        .collect();
    // wlan0 is the Wi-Fi client; higher numbers are usually the hotspot.
    found.sort();
    found.into_iter().map(|(_, ip)| ip).collect()
}

pub fn parse_wifi_interface(ports: &str) -> Option<String> {
    let mut lines = ports.lines().map(str::trim);
    while let Some(line) = lines.next() {
        if line == "Hardware Port: Wi-Fi" {
            return lines.next()?.strip_prefix("Device: ").map(str::to_owned);
        }
    }
    None
}

pub fn parse_tailscale_status(json: &str) -> Result<Vec<TailscalePeer>, String> {
    let status: serde_json::Value = serde_json::from_str(json)
        .map_err(|error| format!("Unreadable Tailscale status: {error}"))?;
    let Some(peers) = status.get("Peer").and_then(|peers| peers.as_object()) else {
        return Ok(Vec::new());
    };
    Ok(peers
        .values()
        .filter(|peer| peer.get("OS").and_then(|os| os.as_str()) == Some("android"))
        .filter(|peer| peer.get("Online").and_then(|online| online.as_bool()) == Some(true))
        .filter_map(|peer| {
            let address = peer
                .get("TailscaleIPs")?
                .as_array()?
                .iter()
                .filter_map(|ip| ip.as_str())
                .find(|ip| ip.parse::<Ipv4Addr>().is_ok())?
                .to_owned();
            let name = peer
                .get("HostName")
                .and_then(|n| n.as_str())
                .unwrap_or("phone")
                .to_owned();
            Some(TailscalePeer { name, address })
        })
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_typed_addresses() {
        assert_eq!(
            normalize_address(" 192.168.1.20 ").as_deref(),
            Ok("192.168.1.20:5555")
        );
        assert_eq!(
            normalize_address("100.101.102.103:5555").as_deref(),
            Ok("100.101.102.103:5555")
        );
        assert_eq!(
            normalize_address("pixel.lan:6000").as_deref(),
            Ok("pixel.lan:6000")
        );
        assert!(normalize_address("").is_err());
        assert!(normalize_address("10.0.0.2:0").is_err());
        assert!(normalize_address("10.0.0.2:http").is_err());
        assert!(normalize_address("evil;rm -rf").is_err());
    }

    #[test]
    fn finds_wifi_addresses_on_the_phone() {
        let output = "1: lo: <LOOPBACK,UP>\n    inet 127.0.0.1/8 scope host lo\n\
            31: rmnet_data6@rmnet_ipa0: <UP>\n    inet 192.0.0.2/27 scope global rmnet_data6\n\
            40: wlan2: <BROADCAST>\n    inet 10.20.30.1/24 brd 10.20.30.255 scope global wlan2\n\
            38: wlan0: <BROADCAST>\n    inet 192.168.1.20/24 brd 192.168.1.255 scope global dynamic wlan0\n";
        assert_eq!(
            parse_phone_addresses(output),
            vec!["192.168.1.20", "10.20.30.1"]
        );
    }

    #[test]
    fn finds_the_macs_wifi_interface() {
        let ports = "Hardware Port: USB 10/100/1000 LAN\nDevice: en7\nEthernet Address: 00:11\n\n\
                     Hardware Port: Wi-Fi\nDevice: en0\nEthernet Address: 00:22\n";
        assert_eq!(parse_wifi_interface(ports).as_deref(), Some("en0"));
        assert_eq!(
            parse_wifi_interface("Hardware Port: Ethernet\nDevice: en1\n"),
            None
        );
    }

    #[test]
    fn reads_online_android_tailscale_peers() {
        let json = r#"{"Peer": {
            "a": {"HostName": "pixel-9", "OS": "android", "Online": true, "TailscaleIPs": ["fd7a::1", "100.101.102.103"]},
            "b": {"HostName": "old-phone", "OS": "android", "Online": false, "TailscaleIPs": ["100.70.0.1"]},
            "c": {"HostName": "laptop", "OS": "linux", "Online": true, "TailscaleIPs": ["100.71.0.1"]}
        }}"#;
        let peers = parse_tailscale_status(json).unwrap();
        assert_eq!(
            peers,
            vec![TailscalePeer {
                name: "pixel-9".into(),
                address: "100.101.102.103".into()
            }]
        );
        assert!(parse_tailscale_status("{}").unwrap().is_empty());
        assert!(parse_tailscale_status("not json").is_err());
    }

    #[test]
    fn classifies_network_serials() {
        assert_eq!(classify("100.101.102.103:5555", None), Via::Tailscale);
        assert_eq!(
            classify("10.20.30.1:5555", Some("10.20.30.1")),
            Via::Hotspot
        );
        assert_eq!(
            classify("192.168.1.20:5555", Some("192.168.1.1")),
            Via::Wifi
        );
    }

    #[test]
    fn buffers_more_on_slower_links() {
        assert_eq!(Via::Usb.buffer_ms(), 60);
        assert_eq!(Via::Wifi.buffer_ms(), 60);
        assert_eq!(Via::Hotspot.buffer_ms(), 80);
        assert_eq!(Via::Tailscale.buffer_ms(), 120);
    }

    #[test]
    fn usb_mode_explains_missing_and_unauthorized_phones() {
        let unauthorized = AdbDevice {
            serial: "R58".into(),
            state: "unauthorized".into(),
            model: None,
            usb: true,
        };
        assert!(usb(&[]).unwrap_err().contains("No phone on USB"));
        assert!(usb(&[unauthorized]).unwrap_err().contains("Allow"));
        let ready = AdbDevice {
            serial: "10BF".into(),
            state: "device".into(),
            model: None,
            usb: true,
        };
        assert_eq!(
            usb(&[ready]).unwrap(),
            Target {
                serial: "10BF".into(),
                via: Via::Usb
            }
        );
    }

    #[test]
    fn wifi_uses_an_existing_paired_wireless_debugging_transport() {
        let wireless = AdbDevice {
            serial: "10.0.0.42:37123".into(),
            state: "device".into(),
            model: Some("Pixel 8 Pro".into()),
            usb: false,
        };
        assert_eq!(
            connected_wifi(&[wireless]).unwrap(),
            Target {
                serial: "10.0.0.42:37123".into(),
                via: Via::Wifi
            }
        );
    }
}
