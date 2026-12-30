package id.muse.touch;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Konfigurasi relay (URL, device id, device token, pairing secret)
 * disimpan terenkripsi: JSON dibungkus AES-GCM dengan kunci Android
 * Keystore yang tidak bisa diekspor. Provisioning hanya lewat jalur
 * Tailscale terautentikasi (action relay_config di server lokal).
 */
final class RelayStore {
    private static final String KEY_ALIAS = "muse_touch_relay_wrap";
    private static final String PREF = "relay_config_enc";

    static final class Config {
        String url = "";
        String deviceId = "redmi9";
        String deviceToken = "";
        String pairingSecret = "";
        boolean enabled = false;

        boolean complete() {
            return url.startsWith("https://") && !deviceId.isEmpty()
                    && deviceToken.length() >= 16 && pairingSecret.length() >= 16;
        }
    }

    private RelayStore() {}

    static synchronized Config load(Context c) {
        try {
            String stored = Bridge.prefs(c).getString(PREF, null);
            if (stored == null) return null;
            byte[] raw = Base64.decode(stored, Base64.NO_WRAP);
            if (raw.length < 13) return null;
            byte[] iv = new byte[12];
            System.arraycopy(raw, 0, iv, 0, 12);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, wrapKey(), new GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(raw, 12, raw.length - 12);
            JSONObject o = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            Config cfg = new Config();
            cfg.url = o.optString("url", "");
            cfg.deviceId = o.optString("device_id", "redmi9");
            cfg.deviceToken = o.optString("device_token", "");
            cfg.pairingSecret = o.optString("pairing_secret", "");
            cfg.enabled = o.optBoolean("enabled", false);
            return cfg.complete() ? cfg : null;
        } catch (Throwable e) {
            CrashLog.record(c, Thread.currentThread(), e);
            return null;
        }
    }

    static synchronized boolean save(Context c, Config cfg) {
        try {
            JSONObject o = new JSONObject();
            o.put("url", cfg.url);
            o.put("device_id", cfg.deviceId);
            o.put("device_token", cfg.deviceToken);
            o.put("pairing_secret", cfg.pairingSecret);
            o.put("enabled", cfg.enabled);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, wrapKey());
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(o.toString().getBytes(StandardCharsets.UTF_8));
            byte[] raw = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, raw, 0, iv.length);
            System.arraycopy(ct, 0, raw, iv.length, ct.length);
            SharedPreferences.Editor e = Bridge.prefs(c).edit();
            e.putString(PREF, Base64.encodeToString(raw, Base64.NO_WRAP));
            return e.commit();
        } catch (Throwable e) {
            CrashLog.record(c, Thread.currentThread(), e);
            return false;
        }
    }

    static synchronized boolean setEnabled(Context c, boolean enabled) {
        Config cfg = load(c);
        if (cfg == null) return false;
        cfg.enabled = enabled;
        return save(c, cfg);
    }

    private static SecretKey wrapKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }
}
