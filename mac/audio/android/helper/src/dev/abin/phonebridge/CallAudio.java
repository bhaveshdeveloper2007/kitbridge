package dev.abin.phonebridge;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.content.Context;

import java.lang.reflect.Constructor;

/**
 * The two halves of a cellular call's audio, as the shell user can reach them:
 * the downlink (what the caller says) through the VOICE_DOWNLINK capture
 * source, and the uplink (what the caller hears) through the call-assistant
 * usage flagged for call redirection, which is how
 * AudioManager#getCallUplinkInjectionAudioTrack builds its track for cellular
 * calls. The shell user holds CALL_AUDIO_INTERCEPTION on Android 13 and later.
 */
final class CallAudio {
    /** AudioAttributes.USAGE_CALL_ASSISTANT, a system usage outside the public SDK. */
    private static final int USAGE_CALL_ASSISTANT = 17;

    private CallAudio() {
    }

    /** app_process's service cache returns a context-less AudioManager on Android 16. */
    private static AudioManager audioManager() throws Exception {
        Context context = ShellRuntime.install();
        Constructor<AudioManager> constructor = AudioManager.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        return constructor.newInstance(context);
    }

    static final class RouteState {
        final boolean voiceMuted;
        RouteState(boolean voiceMuted) {
            this.voiceMuted = voiceMuted;
        }
    }

    /** Keep the handset quiet while call audio is being carried by Kitbridge on the Mac. */
    static RouteState beginMacRoute() throws Exception {
        AudioManager audio = audioManager();
        RouteState previous = new RouteState(audio.isStreamMute(AudioManager.STREAM_VOICE_CALL));
        if (!previous.voiceMuted) audio.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_MUTE, 0);
        return previous;
    }

    /** Restore the user's handset route and call volume when switching away from Mac audio. */
    static void restorePhoneRoute(RouteState previous) throws Exception {
        AudioManager audio = audioManager();
        if (!previous.voiceMuted) audio.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0);
    }

    static boolean isVoiceCallMuted() throws Exception {
        return audioManager().isStreamMute(AudioManager.STREAM_VOICE_CALL);
    }

    /** Select the handset receiver or loudspeaker for a normal phone-side call. */
    static void selectPhoneRoute(String route) throws Exception {
        AudioManager audio = audioManager();
        boolean speaker = "speaker".equals(route);
        int mode = audio.getMode();
        // Cellular calls are owned by Android's telephony audio policy. On
        // these modes setCommunicationDevice() may return true without moving
        // the call stream, so use the in-call speaker switch as the authority.
        if (mode == AudioManager.MODE_IN_CALL || mode == MODE_CALL_SCREENING || mode == MODE_CALL_REDIRECT) {
            if (android.os.Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice();
            audio.setSpeakerphoneOn(speaker);
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            int type = speaker ? android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    : android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
            for (android.media.AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
                if (device.getType() == type && audio.setCommunicationDevice(device)) return;
            }
        }
        audio.setSpeakerphoneOn(speaker);
    }

    static void selectMacRoute() throws Exception {
        AudioManager audio = audioManager();
        if (android.os.Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice();
        audio.setSpeakerphoneOn(false);
    }

    static void restoreIdleRoute() throws Exception {
        AudioManager audio = audioManager();
        audio.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0);
        if (android.os.Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice();
        audio.setSpeakerphoneOn(false);
    }

    private static final int MODE_CALL_SCREENING = 4;
    private static final int MODE_CALL_REDIRECT = 5;

    static AudioRecord openDownlink() throws Exception {
        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(Protocol.SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        int minimum = AudioRecord.getMinBufferSize(Protocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord record = new AudioRecord.Builder()
                .setContext(ShellRuntime.install())
                .setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                .setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(minimum, Protocol.FRAME_BYTES * 8))
                .build();
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            throw new IllegalStateException("the call downlink can't be captured on this phone");
        }
        return record;
    }

    static AudioTrack openUplink(int bufferBytes) throws Exception {
        AudioAttributes.Builder attributes = new AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH);
        AudioAttributes.Builder.class.getMethod("setSystemUsage", int.class)
                .invoke(attributes, USAGE_CALL_ASSISTANT);
        AudioAttributes.Builder.class.getMethod("setForCallRedirection").invoke(attributes);
        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(Protocol.SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build();
        int minimum = AudioTrack.getMinBufferSize(Protocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack track = new AudioTrack.Builder()
                .setContext(ShellRuntime.install())
                .setAudioAttributes(attributes.build())
                .setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(minimum, bufferBytes))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            track.release();
            throw new IllegalStateException("audio can't be played into calls on this phone");
        }
        return track;
    }

    /** Mutes or unmutes the phone's own microphone; returns the previous state. */
    static boolean setPhoneMicMuted(boolean muted) throws Exception {
        AudioManager audioManager = audioManager();
        boolean previous = audioManager.isMicrophoneMute();
        audioManager.setMicrophoneMute(muted);
        return previous;
    }
}
