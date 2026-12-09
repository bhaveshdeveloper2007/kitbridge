package dev.abin.phonebridge;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Frames exchanged with the Mac over one socket:
 * {@code type (1 byte) | length (2 bytes, little-endian) | payload}.
 * Audio is 16 kHz mono 16-bit little-endian PCM in 20 ms frames.
 */
final class Protocol {
    static final int VERSION = 1;
    static final int SAMPLE_RATE = 16000;
    static final int FRAME_MS = 20;
    static final int FRAME_BYTES = SAMPLE_RATE / 1000 * FRAME_MS * 2;
    static final int MAX_PAYLOAD = 0xFFFF;

    /** Phone to Mac: "PhoneBridge VERSION SAMPLE_RATE FRAME_MS". */
    static final int HELLO = 'H';
    /** Phone to Mac: the caller's voice. */
    static final int DOWNLINK = 'D';
    /** Mac to phone: the Mac microphone, played into the call. */
    static final int UPLINK = 'U';
    /** Phone to Mac: something stopped working, as text. */
    static final int ERROR = 'E';
    /** Phone to Mac: progress, as text. */
    static final int STATUS = 'S';
    /** Phone to Mac: "1" when a call's audio is live, "0" when it ends. */
    static final int CALL = 'C';
    /** Mac to phone: select mac, earpiece, or speaker for the active call. */
    static final int ROUTE = 'R';
    /** Mac to phone: stop. */
    static final int QUIT = 'Q';

    private Protocol() {
    }

    static final class Frame {
        final int type;
        final byte[] payload;

        Frame(int type, byte[] payload) {
            this.type = type;
            this.payload = payload;
        }
    }

    /** Thread-safe sending side plus a single-reader receiving side. */
    static final class Channel {
        private final DataInputStream in;
        private final OutputStream out;
        private final DataOutputStream dataOut;
        private final byte[] secureKey;
        private final SecureRandom random = new SecureRandom();

        Channel(InputStream in, OutputStream out) {
            this(in, out, null);
        }

        Channel(InputStream in, OutputStream out, byte[] secureKey) {
            this.in = new DataInputStream(in);
            this.out = out;
            this.dataOut = new DataOutputStream(out);
            this.secureKey = secureKey;
        }

        synchronized void send(int type, byte[] payload, int length) throws IOException {
            if (length > MAX_PAYLOAD) {
                throw new IllegalArgumentException("payload too long: " + length);
            }
            byte[] plain = new byte[length + 3];
            plain[0] = (byte) type;
            plain[1] = (byte) (length & 0xFF);
            plain[2] = (byte) ((length >> 8) & 0xFF);
            System.arraycopy(payload, 0, plain, 3, length);
            if (secureKey == null) {
                out.write(plain);
            } else {
                byte[] nonce = new byte[12]; random.nextBytes(nonce);
                byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, nonce, plain);
                dataOut.writeInt(nonce.length + encrypted.length);
                out.write(nonce); out.write(encrypted);
            }
            out.flush();
        }

        void sendText(int type, String text) throws IOException {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            send(type, bytes, Math.min(bytes.length, MAX_PAYLOAD));
        }

        /** Returns null once the Mac has closed the connection. */
        Frame receive() throws IOException {
            int type;
            if (secureKey != null) {
                int length;
                try { length = in.readInt(); } catch (EOFException closed) { return null; }
                if (length < 31 || length > 12 + 16 + MAX_PAYLOAD + 3) throw new IOException("invalid encrypted audio frame length");
                byte[] nonce = new byte[12]; in.readFully(nonce);
                byte[] encrypted = new byte[length - nonce.length]; in.readFully(encrypted);
                byte[] plain = crypt(Cipher.DECRYPT_MODE, nonce, encrypted);
                if (plain.length < 3) throw new IOException("truncated encrypted audio frame");
                type = plain[0] & 0xFF;
                int payloadLength = (plain[1] & 0xFF) | ((plain[2] & 0xFF) << 8);
                if (plain.length != payloadLength + 3) throw new IOException("invalid decrypted audio frame length");
                return new Frame(type, java.util.Arrays.copyOfRange(plain, 3, plain.length));
            }
            type = in.read();
            if (type < 0) return null;
            try {
                int low = in.readUnsignedByte();
                int high = in.readUnsignedByte();
                byte[] payload = new byte[low | (high << 8)];
                in.readFully(payload);
                return new Frame(type, payload);
            } catch (EOFException closedMidFrame) {
                return null;
            }
        }

        private byte[] crypt(int mode, byte[] nonce, byte[] bytes) throws IOException {
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(mode, new SecretKeySpec(secureKey, "AES"), new GCMParameterSpec(128, nonce));
                return cipher.doFinal(bytes);
            } catch (Exception error) { throw new IOException("encrypted audio frame rejected", error); }
        }

        void close() throws IOException { in.close(); out.close(); }
    }
}
