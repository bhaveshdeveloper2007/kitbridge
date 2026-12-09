use std::io::{self, BufRead};
use std::sync::mpsc;
use std::time::Duration;

use callaudio::{
    set_up_wireless, Adb, ConnectionMode, ConnectionPrefs, Session, SessionConfig, SessionEvent,
};

fn main() {
    if let Err(error) = run() {
        eprintln!("ERROR {error}");
        std::process::exit(1);
    }
}

fn run() -> Result<(), String> {
    let adb = Adb::locate(None).ok_or("Android adb isn't installed or wasn't found.")?;
    if std::env::args().any(|arg| arg == "--setup-wireless") {
        let setup = set_up_wireless(&adb)?;
        let addresses = if setup.addresses.is_empty() {
            "the current Wi-Fi network".to_owned()
        } else {
            setup.addresses.join(", ")
        };
        println!("SETUP Wi-Fi ADB enabled on port 5555. Phone address: {addresses}. Wireless debugging may now be turned off. Keep USB debugging enabled; repeat this setup after the phone restarts or ADB restarts. Use only on a trusted Wi-Fi network.");
        return Ok(());
    }
    // The phone may already be talking to Kitbridge over Wi-Fi while ADB has
    // not yet opened an ADB transport. Let discovery connect to that address.
    let wifi_address = std::env::var("KITBRIDGE_PHONE_ADDRESS")
        .ok()
        .filter(|address| !address.trim().is_empty());

    let (events, received) = mpsc::channel();
    let session = Session::start(
        SessionConfig {
            adb,
            // Prefer USB when present; otherwise establish the Wi-Fi ADB route.
            prefs: ConnectionPrefs {
                mode: ConnectionMode::Automatic,
                wifi_address,
                ..Default::default()
            },
            microphone: None,
            speaker: None,
            mute_phone_mic: std::env::var("KITBRIDGE_MUTE_PHONE_MIC")
                .map(|v| v != "0")
                .unwrap_or(true),
            mute_mac_mic: std::env::var("KITBRIDGE_MUTE_MAC_MIC")
                .map(|v| v == "1")
                .unwrap_or(false),
            initial_route: std::env::var("KITBRIDGE_CALL_ROUTE")
                .unwrap_or_else(|_| "mac".to_owned()),
        },
        move |event| {
            let _ = events.send(event);
        },
    );
    let (command_tx, commands) = mpsc::channel();
    std::thread::spawn(move || {
        for line in io::stdin().lock().lines().map_while(Result::ok) {
            if command_tx.send(line).is_err() {
                break;
            }
        }
    });

    loop {
        while let Ok(command) = commands.try_recv() {
            if command.trim() == "stop" {
                session.stop();
                return Ok(());
            }
            if let Some(route) = command.trim().strip_prefix("route ") {
                session.set_route(route);
            }
            if let Some(path) = command.trim().strip_prefix("record-start ") {
                if !path.is_empty() {
                    session.record_start(path.into());
                }
            }
            if command.trim() == "record-stop" {
                session.record_stop();
            }
        }
        match received.recv_timeout(Duration::from_millis(250)) {
            Ok(SessionEvent::Connecting { step }) => println!("STATUS {step}"),
            Ok(SessionEvent::Ready { via }) => {
                println!("STATUS Mac audio ready over {}", via.label())
            }
            Ok(SessionEvent::Live { via }) => {
                println!("STATUS Talking through this Mac over {}", via.label())
            }
            Ok(SessionEvent::Level { microphone, caller }) => {
                println!("LEVEL {microphone:.3} {caller:.3}")
            }
            Ok(SessionEvent::Warning { message }) => println!("WARNING {message}"),
            Ok(SessionEvent::Recording { active, error }) => {
                if let Some(error) = error {
                    println!("RECORDING ERROR {error}");
                } else {
                    println!("RECORDING {}", if active { "STARTED" } else { "STOPPED" });
                }
            }
            Ok(SessionEvent::Stopped { error }) => {
                if let Some(error) = error {
                    return Err(error);
                }
                return Ok(());
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => {
                return Err("The audio helper stopped unexpectedly.".into())
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {}
        }
    }
}
