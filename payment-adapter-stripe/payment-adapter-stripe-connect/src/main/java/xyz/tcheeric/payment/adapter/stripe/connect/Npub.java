package xyz.tcheeric.payment.adapter.stripe.connect;

import java.io.ByteArrayOutputStream;

/**
 * NIP-19 {@code npub} for a 64-hex Nostr public key (BIP-173 bech32), so a dispute reviewer sees the
 * form Nostr users and tools show. Encoding only.
 */
final class Npub {

    private static final String CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";
    private static final int[] GEN = {0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3};

    private Npub() {
    }

    /** @throws IllegalArgumentException unless {@code hex} is 64 hex characters */
    static String of(String hex) {
        if (hex == null || !hex.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("not a 64-hex public key");
        }
        byte[] key = new byte[32];
        for (int i = 0; i < 32; i++) {
            key[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        byte[] data = toFiveBit(key);
        byte[] check = checksum("npub", data);
        StringBuilder out = new StringBuilder("npub1");
        for (byte b : data) {
            out.append(CHARSET.charAt(b));
        }
        for (byte b : check) {
            out.append(CHARSET.charAt(b));
        }
        return out.toString();
    }

    private static byte[] toFiveBit(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int acc = 0;
        int bits = 0;
        for (byte b : in) {
            acc = (acc << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                bits -= 5;
                out.write((acc >> bits) & 31);
            }
        }
        if (bits > 0) {
            out.write((acc << (5 - bits)) & 31);
        }
        return out.toByteArray();
    }

    private static int polymod(byte[] values) {
        int chk = 1;
        for (byte v : values) {
            int top = chk >>> 25;
            chk = ((chk & 0x1ffffff) << 5) ^ v;
            for (int i = 0; i < 5; i++) {
                if (((top >>> i) & 1) == 1) {
                    chk ^= GEN[i];
                }
            }
        }
        return chk;
    }

    private static byte[] checksum(String hrp, byte[] data) {
        byte[] values = new byte[hrp.length() * 2 + 1 + data.length + 6];
        int i = 0;
        for (char c : hrp.toCharArray()) {
            values[i++] = (byte) (c >> 5);
        }
        values[i++] = 0;
        for (char c : hrp.toCharArray()) {
            values[i++] = (byte) (c & 31);
        }
        System.arraycopy(data, 0, values, i, data.length);
        int mod = polymod(values) ^ 1;
        byte[] out = new byte[6];
        for (int k = 0; k < 6; k++) {
            out[k] = (byte) ((mod >>> (5 * (5 - k))) & 31);
        }
        return out;
    }
}
