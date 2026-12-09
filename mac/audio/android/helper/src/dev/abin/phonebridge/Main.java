package dev.abin.phonebridge;

/**
 * PhoneBridge's phone-side helper. The Mac app pushes it over adb and runs it
 * as the shell user with app_process, the way scrcpy runs its server, so
 * nothing is installed on the phone:
 *
 * <pre>
 * app_process / dev.abin.phonebridge.Main serve SOCKET PREBUFFER_MS [mute-mic]
 * app_process / dev.abin.phonebridge.Main info
 * app_process / dev.abin.phonebridge.Main tone [seconds]
 * </pre>
 */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) {
        int status = 0;
        try {
            run(args);
        } catch (Throwable error) {
            System.out.println("ERROR " + error);
            error.printStackTrace(System.out);
            status = 1;
        }
        // Binder and audio threads would otherwise keep app_process alive.
        System.exit(status);
    }

    private static void run(String[] args) throws Exception {
        ShellRuntime.install();
        String command = args.length > 0 ? args[0] : "";
        switch (command) {
            case "serve":
                if (args.length < 3) {
                    throw new IllegalArgumentException("usage: serve SOCKET PREBUFFER_MS [mute-mic]");
                }
                boolean muteMic = args.length > 3 && args[3].equals("mute-mic");
                String route = args.length > 4 ? args[4] : "mac";
                String directHost = args.length > 5 && !args[5].isEmpty() ? args[5] : null;
                int directPort = args.length > 6 ? Integer.parseInt(args[6]) : 0;
                byte[] directKey = args.length > 7 ? decodeHex(args[7]) : null;
                AudioServer.serve(args[1], Integer.parseInt(args[2]), muteMic, route,
                        directHost, directPort, directKey);
                break;
            case "info":
                Diagnostics.info();
                break;
            case "tone":
                Diagnostics.tone(args.length > 1 ? Integer.parseInt(args[1]) : 8);
                break;
            case "route":
                if (args.length < 2) throw new IllegalArgumentException("usage: route speaker|earpiece|probe|cleanup");
                if (args[1].equals("cleanup")) {
                    CallAudio.restoreIdleRoute();
                    System.out.println("ROUTE_IDLE_RESTORED");
                    break;
                }
                if (args[1].equals("probe")) {
                    CallAudio.RouteState state = CallAudio.beginMacRoute();
                    try {
                        System.out.println("ROUTE_MUTE " + CallAudio.isVoiceCallMuted());
                    } finally {
                        CallAudio.restorePhoneRoute(state);
                    }
                    System.out.println("ROUTE_RESTORED " + CallAudio.isVoiceCallMuted());
                    break;
                }
                if (!(args[1].equals("speaker") || args[1].equals("earpiece"))) throw new IllegalArgumentException("usage: route speaker|earpiece|probe|cleanup");
                CallAudio.selectPhoneRoute(args[1]);
                break;
            default:
                throw new IllegalArgumentException("usage: serve | info | tone | route speaker|earpiece");
        }
    }

    private static byte[] decodeHex(String text) {
        if (text.length() != 64) throw new IllegalArgumentException("invalid audio key");
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(text.charAt(i * 2), 16);
            int lo = Character.digit(text.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("invalid audio key");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
