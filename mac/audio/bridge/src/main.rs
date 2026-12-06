use std::io::{self, BufRead};
use std::sync::mpsc;
use std::time::Duration;

use callaudio::{Adb, ConnectionMode, ConnectionPrefs, Session, SessionConfig, SessionEvent};

fn main() {
    if let Err(error) = run() {
        eprintln!("ERROR {error}");
        std::process::exit(1);
    }
}

fn run() -> Result<(), String> {
    let adb = Adb::locate(None).ok_or("Android adb isn't installed or wasn't found.")?;
    // The phone may already be talking to Kitbridge over Wi-Fi while ADB has
    // not yet opened an ADB transport. Let discovery connect to that address.
    let wifi_address = std::env::var("KITBRIDGE_PHONE_ADDRESS").ok()
        .filter(|address| !address.trim().is_empty());

    let (events, received) = mpsc::channel();
    let session = Session::start(
        SessionConfig {
            adb,
            // Prefer USB when present; otherwise establish the Wi-Fi ADB route.
            prefs: ConnectionPrefs { mode: ConnectionMode::Automatic, wifi_address, ..Default::default() },
            microphone: None,
            speaker: None,
            mute_phone_mic: std::env::var("KITBRIDGE_MUTE_PHONE_MIC").map(|v| v != "0").unwrap_or(true),
            mute_mac_mic: std::env::var("KITBRIDGE_MUTE_MAC_MIC").map(|v| v == "1").unwrap_or(false),
        },
        move |event| {
            let _ = events.send(event);
        },
    );
    let (stop, stopped) = mpsc::channel();
    std::thread::spawn(move || {
        let _ = io::stdin().lock().lines().next();
        let _ = stop.send(());
    });

    loop {
        match received.recv_timeout(Duration::from_millis(250)) {
            Ok(SessionEvent::Connecting { step }) => println!("STATUS {step}"),
            Ok(SessionEvent::Ready { via }) => println!("STATUS Mac audio ready over {}", via.label()),
            Ok(SessionEvent::Live { via }) => println!("STATUS Talking through this Mac over {}", via.label()),
            Ok(SessionEvent::Level { microphone, caller }) => println!("LEVEL {microphone:.3} {caller:.3}"),
            Ok(SessionEvent::Warning { message }) => println!("WARNING {message}"),
            Ok(SessionEvent::Stopped { error }) => {
                if let Some(error) = error { return Err(error); }
                return Ok(());
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => return Err("The audio helper stopped unexpectedly.".into()),
            Err(mpsc::RecvTimeoutError::Timeout) if stopped.try_recv().is_ok() => break,
            Err(mpsc::RecvTimeoutError::Timeout) => {}
        }
    }
    session.stop();
    Ok(())
}
