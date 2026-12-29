package com.hamza.kemet.throttle;

import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Versioned, salted PIN hashing with PBKDF2 and legacy SHA-256 verification.
 * SHA-256 is preferred; SHA-1 PRF fallback keeps PBKDF2 available on older Android providers.
 */
public final class PinHasher {
    private static final int ITERATIONS = 120000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;
    private static final SecureRandom RANDOM = new SecureRandom();

    private PinHasher() {}

    public static String hash(String pin) {
        if (pin == null || pin.trim().isEmpty()) return "";
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        String algorithm = "PBKDF2WithHmacSHA256";
        String label = "pbkdf2-sha256";
        byte[] derived;
        try {
            derived = derive(pin.trim(), salt, ITERATIONS, algorithm);
        } catch (Exception unavailable) {
            algorithm = "PBKDF2WithHmacSHA1";
            label = "pbkdf2-sha1";
            try {
                derived = derive(pin.trim(), salt, ITERATIONS, algorithm);
            } catch (Exception fatal) {
                throw new IllegalStateException("No supported PBKDF2 provider", fatal);
            }
        }
        return label + "$" + ITERATIONS + "$" + toHex(salt) + "$" + toHex(derived);
    }

    public static boolean isCurrent(String stored) {
        return stored != null && (stored.startsWith("pbkdf2-sha256$")
                || stored.startsWith("pbkdf2-sha1$"));
    }

    public static boolean verify(String pin, String stored) {
        if (pin == null || stored == null || stored.isEmpty()) return false;
        String value = pin.trim();
        if (isCurrent(stored)) {
            String[] parts = stored.split("\\$", -1);
            if (parts.length != 4) return false;
            try {
                int iterations = Integer.parseInt(parts[1]);
                if (iterations < 50000 || iterations > 1000000) return false;
                byte[] salt = fromHex(parts[2]);
                byte[] expected = fromHex(parts[3]);
                if (salt.length < 16 || expected.length != KEY_BITS / 8) return false;
                String algorithm = "pbkdf2-sha256".equals(parts[0])
                        ? "PBKDF2WithHmacSHA256" : "PBKDF2WithHmacSHA1";
                byte[] actual = derive(value, salt, iterations, algorithm);
                return MessageDigest.isEqual(expected, actual);
            } catch (Exception ignored) {
                return false;
            }
        }
        return constantTimeEquals(legacyHash(value), stored);
    }

    private static byte[] derive(String pin, byte[] salt, int iterations, String algorithm) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance(algorithm).generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private static String legacyHash(String pin) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("mahbas_pin_v2:" + pin).getBytes("UTF-8"));
            return toHex(digest);
        } catch (Exception e) {
            return String.valueOf(("mahbas_pin_v2:" + pin).hashCode());
        }
    }

    static String legacyHashForTest(String pin) { return legacyHash(pin); }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(java.nio.charset.Charset.forName("UTF-8")),
                b.getBytes(java.nio.charset.Charset.forName("UTF-8")));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(java.util.Locale.US, "%02x", b & 0xff));
        return out.toString();
    }

    private static byte[] fromHex(String value) {
        if (value == null || (value.length() & 1) != 0) throw new IllegalArgumentException("Invalid hex");
        byte[] out = new byte[value.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(value.charAt(i * 2), 16);
            int lo = Character.digit(value.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("Invalid hex");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
