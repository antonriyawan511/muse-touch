package id.muse.touch;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Enkripsi ujung-ke-ujung relay: AES-256-GCM, kunci HKDF-SHA256 dari
 * pairing secret yang hanya ada di HP dan sisi Muse (tidak pernah ke
 * relay). Format payload opak: nonce(12) || ciphertext || tag(16).
 * AAD mengikat device+arah+id agar relay tidak bisa menukar pesan.
 */
final class RelayCrypto {
    private static final byte[] SALT = "muse-touch-relay-v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] INFO = "aes-gcm".getBytes(StandardCharsets.UTF_8);
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    RelayCrypto(String pairingSecret) throws Exception {
        byte[] derived = hkdf(pairingSecret.getBytes(StandardCharsets.UTF_8), SALT, INFO, 32);
        key = new SecretKeySpec(derived, "AES");
        Arrays.fill(derived, (byte) 0);
    }

    static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int length) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        byte[] okm = new byte[length];
        byte[] t = new byte[0];
        int done = 0;
        byte counter = 1;
        while (done < length) {
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(t);
            mac.update(info);
            mac.update(counter++);
            t = mac.doFinal();
            int take = Math.min(t.length, length - done);
            System.arraycopy(t, 0, okm, done, take);
            done += take;
        }
        Arrays.fill(prk, (byte) 0);
        return okm;
    }

    static byte[] aad(String deviceId, String direction, String id) {
        return (deviceId + "|" + direction + "|" + id).getBytes(StandardCharsets.UTF_8);
    }

    byte[] encrypt(byte[] plaintext, byte[] aad) throws Exception {
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad);
        byte[] ct = cipher.doFinal(plaintext);
        byte[] out = new byte[nonce.length + ct.length];
        System.arraycopy(nonce, 0, out, 0, nonce.length);
        System.arraycopy(ct, 0, out, nonce.length, ct.length);
        return out;
    }

    byte[] decrypt(byte[] payload, byte[] aad) throws Exception {
        if (payload == null || payload.length < 12 + 16) throw new Exception("payload terlalu pendek");
        byte[] nonce = Arrays.copyOfRange(payload, 0, 12);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(payload, 12, payload.length - 12);
    }
}
