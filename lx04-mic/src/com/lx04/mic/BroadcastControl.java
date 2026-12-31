package com.lx04.mic;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Authenticated UDP broadcast control protocol shared with the PC client.
 *
 * Request (37 bytes): magic "LX04MIC1" | action (1) | seq (4 BE) | nonce (8) | HMAC-SHA256[0..16]
 * Ack     (38 bytes): magic "LX04MIC1" | action|0x80 (1) | seq (4 BE) | nonce (8) | status (1) | HMAC-SHA256[0..16]
 * The HMAC covers every byte before the tag. Nonces are random per request and replayed packets
 * are answered with the cached ack without running the action again.
 */
final class BroadcastControl {
    static final int PORT = 38888;
    static final int ACTION_ON = 1, ACTION_OFF = 2, ACTION_PING = 3;
    static final int ACK_FLAG = 0x80;
    static final int REQUEST_SIZE = 37, ACK_SIZE = 38;
    private static final int TAG_SIZE = 16;
    private static final byte[] MAGIC = "LX04MIC1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY = "LX04-MIC-BROADCAST-V1-2026".getBytes(StandardCharsets.UTF_8);

    private BroadcastControl() { }

    static byte[] request(int action, int seq, byte[] nonce) {
        if (!validAction(action) || nonce == null || nonce.length != 8) return null;
        byte[] packet = new byte[REQUEST_SIZE];
        System.arraycopy(MAGIC, 0, packet, 0, MAGIC.length);
        packet[8] = (byte) action;
        putInt(packet, 9, seq);
        System.arraycopy(nonce, 0, packet, 13, 8);
        byte[] tag = tag(packet, 21);
        if (tag == null) return null;
        System.arraycopy(tag, 0, packet, 21, TAG_SIZE);
        return packet;
    }

    static byte[] ack(int action, int seq, byte[] nonce, int status) {
        if (!validAction(action) || nonce == null || nonce.length != 8) return null;
        byte[] packet = new byte[ACK_SIZE];
        System.arraycopy(MAGIC, 0, packet, 0, MAGIC.length);
        packet[8] = (byte) (action | ACK_FLAG);
        putInt(packet, 9, seq);
        System.arraycopy(nonce, 0, packet, 13, 8);
        packet[21] = (byte) status;
        byte[] tag = tag(packet, 22);
        if (tag == null) return null;
        System.arraycopy(tag, 0, packet, 22, TAG_SIZE);
        return packet;
    }

    /** Returns the requested action, or 0 for a malformed or unauthenticated packet. */
    static int action(byte[] packet, int length) {
        if (packet == null || length != REQUEST_SIZE || !magic(packet, length) || !tagValid(packet, 21, 21))
            return 0;
        int action = packet[8] & 255;
        return validAction(action) ? action : 0;
    }

    static int seq(byte[] packet) { return getInt(packet, 9); }

    static byte[] nonce(byte[] packet) { return Arrays.copyOfRange(packet, 13, 21); }

    static boolean verifyAck(byte[] packet, int length, int action, int seq, byte[] nonce) {
        return packet != null && length == ACK_SIZE && nonce != null && nonce.length == 8
                && magic(packet, length) && (packet[8] & 255) == (action | ACK_FLAG)
                && getInt(packet, 9) == seq && constantTimeEquals(packet, 13, nonce, 0, 8)
                && (packet[21] & 255) == 0 && tagValid(packet, 22, 22);
    }

    static String nonceKey(byte[] nonce) {
        StringBuilder text = new StringBuilder(16);
        for (byte b : nonce) {
            text.append(Character.forDigit((b >> 4) & 15, 16));
            text.append(Character.forDigit(b & 15, 16));
        }
        return text.toString();
    }

    static boolean validAction(int action) { return action >= ACTION_ON && action <= ACTION_PING; }

    private static boolean magic(byte[] packet, int length) {
        if (length < MAGIC.length) return false;
        for (int i = 0; i < MAGIC.length; i++) if (packet[i] != MAGIC[i]) return false;
        return true;
    }

    private static boolean tagValid(byte[] packet, int tagOffset, int signedLength) {
        byte[] expected = tag(packet, signedLength);
        if (expected == null) return false;
        return constantTimeEquals(packet, tagOffset, expected, 0, TAG_SIZE);
    }

    private static byte[] tag(byte[] data, int signedLength) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(KEY, "HmacSHA256"));
            mac.update(data, 0, signedLength);
            return Arrays.copyOf(mac.doFinal(), TAG_SIZE);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    private static boolean constantTimeEquals(byte[] a, int aOffset, byte[] b, int bOffset, int length) {
        if (a == null || b == null || aOffset < 0 || bOffset < 0 || a.length < aOffset + length || b.length < bOffset + length)
            return false;
        byte[] left = Arrays.copyOfRange(a, aOffset, aOffset + length);
        byte[] right = Arrays.copyOfRange(b, bOffset, bOffset + length);
        return MessageDigest.isEqual(left, right);
    }

    private static void putInt(byte[] b, int offset, int value) {
        b[offset] = (byte) (value >>> 24);
        b[offset + 1] = (byte) (value >>> 16);
        b[offset + 2] = (byte) (value >>> 8);
        b[offset + 3] = (byte) value;
    }

    private static int getInt(byte[] b, int offset) {
        return (b[offset] & 255) << 24 | (b[offset + 1] & 255) << 16 | (b[offset + 2] & 255) << 8 | (b[offset + 3] & 255);
    }
}
