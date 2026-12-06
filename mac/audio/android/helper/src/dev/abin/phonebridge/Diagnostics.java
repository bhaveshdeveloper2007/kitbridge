package dev.abin.phonebridge;

import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.IBinder;

import java.lang.reflect.Method;

/** Checks the Mac app runs before it relies on call audio. */
final class Diagnostics {
    private Diagnostics() {
    }

    /** Prints key=value lines the Mac app parses. */
    static void info() throws Exception {
        System.out.println("model=" + Build.MANUFACTURER + " " + Build.MODEL);
        System.out.println("android=" + Build.VERSION.RELEASE);
        System.out.println("sdk=" + Build.VERSION.SDK_INT);
        System.out.println("telephony_tx=" + hasTelephonyOutput());
        System.out.println("interceptable=" + pstnInterceptable());
    }

    /** Beeps into the active call, so the other person can confirm they hear the Mac. */
    static void tone(int seconds) throws Exception {
        AudioTrack track = CallAudio.openUplink(Protocol.SAMPLE_RATE * 2);
        try {
            short[] beep = new short[Protocol.SAMPLE_RATE];
            int toneSamples = Protocol.SAMPLE_RATE * 4 / 10;
            for (int i = 0; i < toneSamples; i++) {
                beep[i] = (short) (Math.sin(2 * Math.PI * 880 * i / Protocol.SAMPLE_RATE) * 12000);
            }
            track.play();
            long end = System.currentTimeMillis() + seconds * 1000L;
            while (System.currentTimeMillis() < end) {
                if (track.write(beep, 0, beep.length) < 0) {
                    throw new IllegalStateException("playing into the call failed");
                }
            }
            track.stop();
        } finally {
            track.release();
        }
    }

    private static boolean hasTelephonyOutput() throws Exception {
        Method getDevicesStatic = AudioManager.class.getDeclaredMethod("getDevicesStatic", int.class);
        getDevicesStatic.setAccessible(true);
        AudioDeviceInfo[] outputs = (AudioDeviceInfo[]) getDevicesStatic.invoke(null, AudioManager.GET_DEVICES_OUTPUTS);
        for (AudioDeviceInfo device : outputs) {
            if (device.getType() == AudioDeviceInfo.TYPE_TELEPHONY) {
                return true;
            }
        }
        return false;
    }

    private static boolean pstnInterceptable() {
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) serviceManager.getMethod("getService", String.class).invoke(null, "audio");
            Object audioService = Class.forName("android.media.IAudioService$Stub")
                    .getMethod("asInterface", IBinder.class)
                    .invoke(null, binder);
            return (Boolean) audioService.getClass().getMethod("isPstnCallAudioInterceptable").invoke(audioService);
        } catch (Exception unsupported) {
            // Before Android 13 the method doesn't exist; such phones can't take audio into calls.
            return false;
        }
    }
}
