package dev.abin.phonebridge;

import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.net.LocalServerSocket;
import android.net.LocalSocket;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Captures cellular-call audio in the shell process. It prefers a per-call
 * encrypted TCP stream to the Mac and falls back to an abstract local socket
 * reached through {@code adb forward} when the network blocks that stream.
 *
 * The Mac may connect before a call is live, for instance while the phone is
 * still ringing. A watcher follows the phone's audio mode and opens the
 * call's audio only while a call is in progress, telling the Mac with CALL
 * frames, so audio is ready the moment the call connects.
 */
final class AudioServer {
    /** The Mac connects right after READY; give up if it never does. */
    private static final long ACCEPT_TIMEOUT_MS = 20_000;
    private static final long MODE_POLL_MS = 100;
    /** AudioManager.MODE_CALL_SCREENING and MODE_CALL_REDIRECT (API 30 / 33). */
    private static final int MODE_CALL_SCREENING = 4;
    private static final int MODE_CALL_REDIRECT = 5;

    private static volatile boolean accepted;

    private AudioServer() {
    }

    static void serve(String socketName, int prebufferMs, boolean muteMic, String initialRoute,
                      String directHost, int directPort, byte[] directKey) throws Exception {
        Protocol.Channel channel = null;
        if (directHost != null && directPort > 0 && directKey != null) {
            Socket direct = new Socket();
            try {
                direct.connect(new InetSocketAddress(directHost, directPort), 3000);
                direct.setTcpNoDelay(true);
                channel = new Protocol.Channel(direct.getInputStream(), direct.getOutputStream(), directKey);
                ready("READY_DIRECT");
            } catch (Exception blockedNetworkPath) {
                try { direct.close(); } catch (IOException ignored) {}
                System.out.println("STATUS direct Wi-Fi stream unavailable; using paired ADB audio tunnel");
            }
        }
        if (channel == null) {
            LocalServerSocket server = new LocalServerSocket(socketName);
            exitUnlessConnectedWithin(ACCEPT_TIMEOUT_MS);
            ready("READY_LOCAL");
            LocalSocket client = server.accept();
            accepted = true;
            server.close();
            channel = new Protocol.Channel(client.getInputStream(), client.getOutputStream());
        }
        channel.sendText(Protocol.HELLO, "PhoneBridge " + Protocol.VERSION + " "
                + Protocol.SAMPLE_RATE + " " + Protocol.FRAME_MS);
        CallWatcher watcher = new CallWatcher(channel, prebufferMs, muteMic, initialRoute);
        try {
            watcher.start();
            receiveFromMac(channel, watcher);
        } finally {
            watcher.stop();
            channel.close();
        }
    }

    private static void ready(String message) {
        System.out.println(message);
        System.out.flush();
    }

    /** Hands the Mac's microphone to the live call, until the Mac disconnects or quits. */
    private static void receiveFromMac(Protocol.Channel channel, CallWatcher watcher) throws IOException {
        while (true) {
            Protocol.Frame frame = channel.receive();
            if (frame == null || frame.type == Protocol.QUIT) {
                return;
            }
            if (frame.type == Protocol.UPLINK) {
                watcher.uplink(frame.payload);
            } else if (frame.type == Protocol.ROUTE) {
                watcher.selectRoute(new String(frame.payload, java.nio.charset.StandardCharsets.UTF_8));
            }
        }
    }

    private static void exitUnlessConnectedWithin(long timeoutMs) {
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(timeoutMs);
            } catch (InterruptedException ignored) {
                return;
            }
            if (!accepted) {
                System.out.println("ERROR the Mac didn't connect within " + timeoutMs / 1000 + " s");
                System.exit(2);
            }
        }, "accept-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    static String describe(Throwable error) {
        Throwable cause = error instanceof InvocationTargetException && error.getCause() != null
                ? error.getCause() : error;
        String message = cause.getMessage();
        return message == null ? cause.getClass().getSimpleName() : message;
    }

    static boolean isCallMode(int mode) {
        return mode == AudioManager.MODE_IN_CALL || mode == MODE_CALL_SCREENING || mode == MODE_CALL_REDIRECT;
    }

    /** Opens the call's audio when a call starts and closes it when it ends. */
    private static final class CallWatcher implements Runnable {
        private final Protocol.Channel channel;
        private final int prebufferMs;
        private final boolean muteMic;
        private volatile boolean running = true;
        private volatile LiveCall live;
        private volatile String route = "mac";
        private Thread thread;

        CallWatcher(Protocol.Channel channel, int prebufferMs, boolean muteMic, String initialRoute) {
            this.channel = channel;
            this.prebufferMs = prebufferMs;
            this.muteMic = muteMic;
            this.route = initialRoute;
            if ("speaker".equals(initialRoute) || "earpiece".equals(initialRoute)) {
                try { CallAudio.selectPhoneRoute(initialRoute); }
                catch (Exception error) { System.out.println("ERROR route: " + describe(error)); }
            }
        }

        void start() {
            thread = new Thread(this, "call-watcher");
            thread.start();
        }

        void uplink(byte[] pcm) {
            LiveCall current = live;
            if (current != null) {
                current.uplink(pcm);
            }
        }

        synchronized void selectRoute(String selected) {
            if (!("mac".equals(selected) || "speaker".equals(selected) || "earpiece".equals(selected))) return;
            route = selected;
            try {
                if ("mac".equals(selected)) CallAudio.selectMacRoute();
                else CallAudio.selectPhoneRoute(selected);
            } catch (Exception error) {
                System.out.println("ERROR route: " + describe(error));
            }
            if (!"mac".equals(selected)) closeLive();
        }

        @Override
        public void run() {
            try {
                AudioManager audio = ShellRuntime.install().getSystemService(AudioManager.class);
                boolean idleRouteRestored = false;
                while (running) {
                    boolean inCall = isCallMode(audio.getMode());
                    if (!inCall && !idleRouteRestored) {
                        CallAudio.restoreIdleRoute();
                        idleRouteRestored = true;
                    }
                    if (inCall && "mac".equals(route) && live == null) {
                        idleRouteRestored = false;
                        live = LiveCall.open(channel, prebufferMs, muteMic);
                        channel.sendText(Protocol.CALL, "1");
                    } else if ((!inCall || !"mac".equals(route)) && live != null) {
                        closeLive();
                        channel.sendText(Protocol.CALL, "0");
                    }
                    if (inCall) idleRouteRestored = false;
                    Thread.sleep(MODE_POLL_MS);
                }
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
            } catch (Exception error) {
                try {
                    channel.sendText(Protocol.ERROR, "watcher: " + describe(error));
                } catch (IOException macGone) {
                    System.out.println("ERROR watcher: " + describe(error));
                }
            } finally {
                closeLive();
            }
        }

        void stop() {
            running = false;
            if (thread != null) {
                thread.interrupt();
                try {
                    thread.join(2000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private synchronized void closeLive() {
            LiveCall current = live;
            live = null;
            if (current != null) {
                current.close();
            }
        }
    }

    /** One live call: the caller's voice out, the Mac's microphone in. */
    private static final class LiveCall {
        private final Downlink downlink;
        private final int prefillFrames;
        private final Boolean micWasMuted;
        private final CallAudio.RouteState phoneRoute;
        private AudioTrack track;
        private long frames;
        private boolean closed;

        private LiveCall(Protocol.Channel channel, int prebufferMs, Boolean micWasMuted, CallAudio.RouteState phoneRoute) {
            this.downlink = new Downlink(channel);
            this.prefillFrames = Math.max(1, prebufferMs / Protocol.FRAME_MS);
            this.micWasMuted = micWasMuted;
            this.phoneRoute = phoneRoute;
            try {
                track = CallAudio.openUplink(Math.max(Protocol.FRAME_BYTES * 6,
                        prefillFrames * Protocol.FRAME_BYTES * 2));
            } catch (Exception error) {
                sendQuietly(channel, Protocol.ERROR, "uplink: " + describe(error));
            }
        }

        static LiveCall open(Protocol.Channel channel, int prebufferMs, boolean muteMic) {
            Boolean micWasMuted = null;
            CallAudio.RouteState phoneRoute = null;
            try {
                phoneRoute = CallAudio.beginMacRoute();
            } catch (Exception error) {
                sendQuietly(channel, Protocol.ERROR, "phone route: " + describe(error));
            }
            if (muteMic) {
                try {
                    micWasMuted = CallAudio.setPhoneMicMuted(true);
                } catch (Exception error) {
                    sendQuietly(channel, Protocol.ERROR, "mute: " + describe(error));
                }
            }
            LiveCall call = new LiveCall(channel, prebufferMs, micWasMuted, phoneRoute);
            call.downlink.start();
            return call;
        }

        synchronized void uplink(byte[] pcm) {
            if (closed || track == null) {
                return;
            }
            // 16-bit samples: a stray odd byte would shift every later sample.
            int written = track.write(pcm, 0, pcm.length & ~1);
            if (written < 0) {
                track.release();
                track = null;
                return;
            }
            frames++;
            if (frames == prefillFrames) {
                track.play();
            }
        }

        synchronized void close() {
            closed = true;
            downlink.stop();
            if (track != null) {
                track.release();
                track = null;
            }
            if (micWasMuted != null) {
                try {
                    CallAudio.setPhoneMicMuted(micWasMuted);
                } catch (Exception error) {
                    System.out.println("ERROR restoring the phone microphone: " + describe(error));
                }
            }
            if (phoneRoute != null) {
                try {
                    CallAudio.restorePhoneRoute(phoneRoute);
                } catch (Exception error) {
                    System.out.println("ERROR restoring phone audio route: " + describe(error));
                }
            }
        }
    }

    private static void sendQuietly(Protocol.Channel channel, int type, String text) {
        try {
            channel.sendText(type, text);
        } catch (IOException macGone) {
            System.out.println("ERROR " + text);
        }
    }

    /** Captures the caller's voice and sends it to the Mac. */
    private static final class Downlink implements Runnable {
        private final Protocol.Channel channel;
        private volatile boolean running = true;
        private volatile AudioRecord record;
        private Thread thread;

        Downlink(Protocol.Channel channel) {
            this.channel = channel;
        }

        void start() {
            thread = new Thread(this, "downlink");
            thread.start();
        }

        @Override
        public void run() {
            try {
                record = CallAudio.openDownlink();
                record.startRecording();
                if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("capturing the call didn't start");
                }
                byte[] frame = new byte[Protocol.FRAME_BYTES];
                while (running) {
                    int read = record.read(frame, 0, frame.length);
                    if (read < 0) {
                        throw new IllegalStateException("capture stopped (" + read + ")");
                    }
                    if (read > 0) {
                        channel.send(Protocol.DOWNLINK, frame, read);
                    }
                }
            } catch (Exception error) {
                if (running) {
                    sendQuietly(channel, Protocol.ERROR, "downlink: " + describe(error));
                }
            } finally {
                AudioRecord current = record;
                if (current != null) {
                    current.release();
                }
            }
        }

        void stop() {
            running = false;
            AudioRecord current = record;
            if (current != null && current.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                current.stop();
            }
            if (thread != null) {
                try {
                    thread.join(1000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
