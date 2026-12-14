/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.server.spoof;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Environment;
import android.os.FileUtils;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.security.trickystore.KeyBoxManager;
import android.util.AtomicFile;
import android.util.Slog;
import android.util.SparseArray;

import com.android.server.SystemService;
import com.android.server.security.rkp.DuckRkpManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Per-user, credential-encrypted configuration. Never published as an unrestricted Binder.
 * Legacy PI data is left untouched; first use records the default-off migration.
 */
public final class AttestationConfigService extends SystemService {
    private static final String TAG = "AttestationConfig";
    private static final int FILE_LIMIT = 1024 * 1024;
    private static final String MIGRATION_VERSION = "legacy_pi_migration_version";
    private static final String GMS = "com.google.android.gms";
    private static final String VENDING = "com.android.vending";
    private final Object mLock = new Object();
    private final SparseArray<JSONObject> mConfigs = new SparseArray<>();
    private DuckRkpManager mDuckRkp;

    public AttestationConfigService(Context context) {
        super(context);
    }

    @Override
    public void onStart() {
        mDuckRkp = new DuckRkpManager(this);
        publishLocalService(AttestationConfigService.class, this);
    }

    @Override
    public void onUserUnlocked(TargetUser user) {
        try {
            synchronized (mLock) {
                loadLocked(user.getUserIdentifier());
            }
        } catch (IllegalStateException e) {
            // Leave unreadable data intact and deny app reads until explicitly repaired.
            Slog.w(TAG, "Configuration unavailable after user unlock");
        }
    }

    @Override
    public void onUserStopping(TargetUser user) {
        synchronized (mLock) {
            mConfigs.remove(user.getUserIdentifier());
        }
    }

    @Override
    public void onUserStopped(TargetUser user) {
        synchronized (mLock) {
            mConfigs.remove(user.getUserIdentifier());
        }
    }

    private void requireUnlocked(int userId) {
        UserManager users = getContext().getSystemService(UserManager.class);
        if (users == null || !users.isUserUnlocked(userId)) {
            throw new IllegalStateException("Unlock this user before configuring attestation");
        }
    }

    private static void requireManager(int uid) {
        if (UserHandle.getAppId(uid) != Process.SYSTEM_UID) {
            throw new SecurityException("Only the system Settings UID may manage configuration");
        }
    }

    private AtomicFile file(int userId) {
        // The system_ce/<user> directory already exists and is owned by system_server.
        return new AtomicFile(new File(Environment.getDataSystemCeDirectory(userId),
                "attestation_config.json"));
    }

    private JSONObject loadLocked(int userId) {
        requireUnlocked(userId);
        JSONObject cached = mConfigs.get(userId);
        if (cached != null) return cached;
        JSONObject config = new JSONObject();
        AtomicFile file = file(userId);
        if (file.exists()) {
            try (FileInputStream input = file.openRead()) {
                byte[] bytes = input.readNBytes(FILE_LIMIT + 1);
                if (bytes.length > FILE_LIMIT) throw new IOException("Oversized config");
                config = new JSONObject(StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString());
                validateStored(config);
            } catch (IOException | JSONException | IllegalArgumentException e) {
                // Do not let a later mutation overwrite an unreadable configuration.
                Slog.w(TAG, "Could not load configuration for user " + userId);
                throw new IllegalStateException("Stored configuration could not be read");
            }
        }
        try {
            if (migrateLegacyPi(config)) {
                // Publish marker and defaults together, only after a successful atomic write.
                saveLocked(userId, config);
            } else {
                mConfigs.put(userId, config);
            }
        } catch (JSONException e) {
            throw new IllegalStateException("Could not initialize configuration");
        }
        return config;
    }

    static boolean migrateLegacyPi(JSONObject config) throws JSONException {
        if (config.has(MIGRATION_VERSION)) {
            if (!Integer.valueOf(1).equals(config.get(MIGRATION_VERSION))) {
                throw new IllegalStateException("Unsupported configuration migration version");
            }
            return false;
        }
        // Never import legacy data or inherit its enabled state.
        config.put("pif_enabled", false);
        config.put("ts_enabled", false);
        config.put(MIGRATION_VERSION, 1);
        return true;
    }

    private static void validateStored(JSONObject config) throws JSONException {
        AttestationConfig.pif(config.optString("pif_config", ""));
        AttestationConfig.targets(config.optString("ts_targets", ""));
        AttestationConfig.patch(config.optString("ts_patch", ""));
        checkStoredKeybox(config, "ts_keybox", "ts_keybox_summary", "ts_enabled");
        checkStoredKeybox(config, "duck_keybox", "duck_keybox_summary", "duck_rkp_enabled");
    }

    /**
     * An expired keybox disables its feature but keeps the rest of the config readable;
     * damaged material still fails closed so a later mutation cannot overwrite it.
     */
    private static void checkStoredKeybox(JSONObject config, String keyField,
            String summaryField, String enableField) throws JSONException {
        String xml = config.optString(keyField, "");
        AttestationConfig.checkSize(xml, AttestationConfig.KEYBOX_LIMIT);
        if (xml.isEmpty()) return;
        if (keyboxExpired(xml)) {
            config.put(keyField, "");
            config.put(summaryField, "");
            if (keyField.equals("duck_keybox")) config.put("duck_keybox_expiry", 0L);
            config.put(enableField, false);
            return;
        }
        if (KeyBoxManager.validate(xml) != null) {
            throw new IllegalArgumentException("Invalid stored keybox");
        }
    }

    /** True when any PEM certificate in the document is past its notAfter. */
    private static boolean keyboxExpired(String xml) {
        CertificateFactory factory;
        try {
            factory = CertificateFactory.getInstance("X.509");
        } catch (java.security.cert.CertificateException e) {
            return false;
        }
        String beginMarker = "-----BEGIN CERTIFICATE-----";
        String endMarker = "-----END CERTIFICATE-----";
        int from = 0;
        while (true) {
            int begin = xml.indexOf(beginMarker, from);
            if (begin < 0) return false;
            int end = xml.indexOf(endMarker, begin);
            if (end < 0) return false;
            from = end + endMarker.length();
            try {
                X509Certificate certificate = (X509Certificate) factory.generateCertificate(
                        new java.io.ByteArrayInputStream(
                                xml.substring(begin, from).getBytes(StandardCharsets.US_ASCII)));
                certificate.checkValidity();
            } catch (java.security.cert.CertificateExpiredException e) {
                return true;
            } catch (Exception e) {
                // Unparseable PEM is left to KeyBoxManager.validate to reject.
                return false;
            }
        }
    }

    private void saveLocked(int userId, JSONObject config) {
        byte[] bytes = config.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > FILE_LIMIT) throw new IllegalArgumentException("Config too large");
        AtomicFile file = file(userId);
        FileOutputStream out = null;
        try {
            out = file.startWrite();
            if (FileUtils.setPermissions(out.getFD(), 0600, -1, -1) != 0) {
                throw new IOException("Cannot restrict config permissions");
            }
            out.write(bytes);
            out.getFD().sync();
            file.finishWrite(out);
            out = null;
            // AtomicFile logs some commit failures instead of throwing: verify before caching.
            try (FileInputStream input = file.openRead()) {
                byte[] stored = input.readNBytes(FILE_LIMIT + 1);
                try {
                    if (!Arrays.equals(bytes, stored)) {
                        throw new IOException("Configuration commit did not persist");
                    }
                } finally {
                    Arrays.fill(stored, (byte) 0);
                }
            }
        } catch (IOException e) {
            if (out != null) file.failWrite(out);
            mConfigs.remove(userId);
            throw new IllegalStateException("Could not save configuration");
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
        mConfigs.put(userId, config);
    }

    /** Privileged metadata/configuration view; deliberately omits the private keybox. */
    public Bundle getConfig() {
        int uid = Binder.getCallingUid();
        requireManager(uid);
        int userId = UserHandle.getUserId(uid);
        long token = Binder.clearCallingIdentity();
        try {
            requireUnlocked(userId);
            synchronized (mLock) {
                JSONObject config = loadLocked(userId);
                Bundle result = new Bundle();
                result.putBoolean("pif_enabled", config.optBoolean("pif_enabled", false));
                result.putBoolean("ts_enabled", config.optBoolean("ts_enabled", false));
                result.putBoolean("gameprops_enabled",
                        config.optBoolean("gameprops_enabled", false));
                for (String key : new String[]{"pif_config", "ts_targets", "ts_patch",
                        "gameprops_config"}) {
                    result.putString(key, config.optString(key, ""));
                }
                String xml = config.optString("ts_keybox", "");
                result.putBoolean("ts_keybox_present", !xml.isEmpty());
                result.putString("ts_keybox_summary", config.optString("ts_keybox_summary", ""));
                result.putBoolean("duck_rkp_enabled", config.optBoolean("duck_rkp_enabled", false));
                result.putBoolean("duck_keybox_present",
                        !config.optString("duck_keybox", "").isEmpty());
                result.putString("duck_keybox_summary", config.optString("duck_keybox_summary", ""));
                result.putLong("duck_keybox_expiry", config.optLong("duck_keybox_expiry", 0L));
                return result;
            }
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    public void setConfig(String kind, String value) {
        int uid = Binder.getCallingUid();
        requireManager(uid);
        int userId = UserHandle.getUserId(uid);
        if (kind == null || value == null) throw new IllegalArgumentException("Missing input");
        long token = Binder.clearCallingIdentity();
        try {
            requireUnlocked(userId);
            Set<String> restart = new HashSet<>();
            synchronized (mLock) {
                JSONObject previous = loadLocked(userId);
                JSONObject next = new JSONObject(previous.toString());
                switch (kind) {
                    case "pif_enabled":
                    case "ts_enabled":
                    case "gameprops_enabled":
                        if (!value.equals("0") && !value.equals("1")) {
                            throw new IllegalArgumentException("Enable must be 0 or 1");
                        }
                        if (value.equals("1")) {
                            boolean missing = kind.equals("pif_enabled")
                                    ? next.optString("pif_config", "").isEmpty()
                                    : kind.equals("ts_enabled")
                                            ? (next.optString("ts_keybox", "").isEmpty()
                                                    && next.optString("duck_keybox", "").isEmpty())
                                            : next.optString("gameprops_config", "").isEmpty();
                            if (missing) {
                                throw new IllegalArgumentException("Import configuration first");
                            }
                        }
                        next.put(kind, value.equals("1"));
                        break;
                    case "pif_config":
                        value = AttestationConfig.pif(value);
                        next.put(kind, value);
                        if (value.isEmpty()) next.put("pif_enabled", false);
                        break;
                    case "gameprops_config":
                        AttestationConfig.checkSize(value, AttestationConfig.CONFIG_LIMIT);
                        if (value.trim().isEmpty()) {
                            next.put(kind, "");
                            next.put("gameprops_enabled", false);
                        } else {
                            // Structure is validated by the client parser; here only
                            // reject non-JSON and keep the restart list derivable.
                            JSONObject parsed = new JSONObject(value);
                            if (!parsed.has("games")) {
                                throw new IllegalArgumentException("Missing games object");
                            }
                            next.put(kind, value);
                            if (!parsed.optBoolean("enabled", false)) {
                                next.put("gameprops_enabled", false);
                            }
                        }
                        break;
                    case "ts_targets":
                        next.put(kind, AttestationConfig.targetText(AttestationConfig.targets(value)));
                        break;
                    case "ts_patch":
                        next.put(kind, AttestationConfig.patch(value));
                        break;
                    case "ts_keybox":
                        AttestationConfig.checkSize(value, AttestationConfig.KEYBOX_LIMIT);
                        if (value.trim().isEmpty()) {
                            next.put(kind, "");
                            next.put("ts_keybox_summary", "");
                            next.put("ts_enabled", false);
                        } else {
                            String error = KeyBoxManager.validate(value);
                            if (error != null) throw new IllegalArgumentException("Invalid keybox");
                            next.put(kind, value);
                            next.put("ts_keybox_summary", certificateSummary(value));
                        }
                        break;
                    case "duck_keybox_enabled":
                        if (!value.equals("0") && !value.equals("1")) {
                            throw new IllegalArgumentException("Enable must be 0 or 1");
                        }
                        next.put("duck_rkp_enabled", value.equals("1"));
                        break;
                    case "duck_keybox":
                        // Written by DuckRkpManager after HAL provisioning; the value is
                        // the generated XML with a 13-digit expiry trailer.
                        AttestationConfig.checkSize(value, AttestationConfig.KEYBOX_LIMIT);
                        if (value.trim().isEmpty()) {
                            next.put("duck_keybox", "");
                            next.put("duck_keybox_summary", "");
                            next.put("duck_keybox_expiry", 0L);
                            next.put("duck_rkp_enabled", false);
                        } else {
                            long expiry = duckKeyboxExpiry(value);
                            String xml = value.substring(0, value.length() - 13);
                            String error = KeyBoxManager.validate(xml);
                            if (error != null) throw new IllegalArgumentException("Invalid keybox");
                            if (expiry <= System.currentTimeMillis()) {
                                throw new IllegalArgumentException("Expired keybox");
                            }
                            next.put("duck_keybox", xml);
                            next.put("duck_keybox_summary", certificateSummary(xml));
                            next.put("duck_keybox_expiry", expiry);
                        }
                        break;
                    default:
                        throw new IllegalArgumentException("Unknown configuration field");
                }
                if (kind.startsWith("pif_")) {
                    restart.add(GMS);
                    restart.add(VENDING);
                } else if (kind.startsWith("gameprops_")) {
                    restart.addAll(gamePropsPackages(previous.optString("gameprops_config", "")));
                    restart.addAll(gamePropsPackages(next.optString("gameprops_config", "")));
                } else if (kind.startsWith("duck_")) {
                    // Keybox changes only affect apps already listed as targets.
                    restart.addAll(AttestationConfig.targets(
                            next.optString("ts_targets", "")).keySet());
                } else {
                    restart.addAll(AttestationConfig.targets(
                            previous.optString("ts_targets", "")).keySet());
                    restart.addAll(AttestationConfig.targets(
                            next.optString("ts_targets", "")).keySet());
                }
                saveLocked(userId, next);
            }
            restartTargets(userId, restart);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Invalid configuration");
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    /** Package names keyed in a gameprops config blob; empty when absent or unparsable. */
    private static Set<String> gamePropsPackages(String json) {
        Set<String> packages = new HashSet<>();
        if (json.trim().isEmpty()) return packages;
        try {
            JSONObject games = new JSONObject(json).optJSONObject("games");
            if (games != null) {
                for (java.util.Iterator<String> it = games.keys(); it.hasNext(); ) {
                    packages.add(it.next());
                }
            }
        } catch (JSONException e) {
            // A corrupt stored blob restarts nothing; the client treats it as disabled.
        }
        return packages;
    }

    private static String certificateSummary(String xml) {
        KeyBoxManager manager = new KeyBoxManager();
        if (!manager.parseKeybox(xml)) throw new IllegalArgumentException("Invalid keybox");
        try {
            StringBuilder summary = new StringBuilder();
            for (String algorithm : new String[]{"EC", "RSA"}) {
                KeyBoxManager.KeyBox box = manager.getKeybox(algorithm);
                if (box == null || box.certificates.isEmpty()) continue;
                X509Certificate cert = (X509Certificate) box.certificates.get(0);
                if (summary.length() > 0) summary.append('\n');
                summary.append(algorithm).append(": ")
                        .append(cert.getNotBefore().toInstant()).append(" — ")
                        .append(cert.getNotAfter().toInstant());
            }
            return summary.toString();
        } finally {
            manager.clear();
        }
    }

    /** Validates the expiry trailer written by saveDuckKeybox. */
    private static long duckKeyboxExpiry(String encoded) {
        if (encoded.length() < 13) throw new IllegalArgumentException("Missing expiry");
        try {
            return Long.parseLong(encoded.substring(encoded.length() - 13));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid expiry");
        }
    }

    /** Privileged view of the device RKP keybox state; the XML itself never leaves. */
    public com.android.server.security.rkp.DuckRkpManager getDuckRkpManager() {
        return mDuckRkp;
    }

    public boolean getDuckRkpEnabled() {
        return getConfig().getBoolean("duck_rkp_enabled", false);
    }

    public void setDuckRkpEnabled(boolean enabled) {
        setConfig("duck_keybox_enabled", enabled ? "1" : "0");
    }

    public boolean hasDuckKeybox() {
        return getConfig().getBoolean("duck_keybox_present", false);
    }

    public long getDuckKeyboxExpiry() {
        return getConfig().getLong("duck_keybox_expiry", 0L);
    }

    public void saveDuckKeybox(String xml, long expiresAt) {
        // Encode expiry into the value so one atomic save carries both fields.
        // A trailer that is not exactly 13 digits would be misread on reload.
        String trailer = Long.toString(expiresAt);
        if (trailer.length() != 13) {
            throw new IllegalArgumentException("Invalid keybox expiry");
        }
        setConfig("duck_keybox", xml + trailer);
    }

    /** Caller identity must reach this method unchanged from AMS. */
    public String getForCaller(String kind) {
        int uid = Binder.getCallingUid();
        if (UserHandle.getAppId(uid) < Process.FIRST_APPLICATION_UID
                || Process.isIsolated(uid)) return null;
        int userId = UserHandle.getUserId(uid);
        long token = Binder.clearCallingIdentity();
        try {
            UserManager users = getContext().getSystemService(UserManager.class);
            if (users == null || !users.isUserUnlocked(userId)) return null;
            String[] packages = getContext().getPackageManager().getPackagesForUid(uid);
            if (packages == null || packages.length == 0) return null;
            synchronized (mLock) {
                JSONObject config = loadLocked(userId);
                if (kind.equals("pif_config")) {
                    if (!config.optBoolean("pif_enabled", false)) return null;
                    if (!AttestationConfig.allowsPif(packages)) return null;
                    return config.optString(kind, "");
                }
                if (kind.equals("gameprops_config")) {
                    if (!config.optBoolean("gameprops_enabled", false)) return null;
                    // The blob only carries device identity strings; the client
                    // selects its own package entry from it.
                    return config.optString(kind, "");
                }
                if (!config.optBoolean("ts_enabled", false)) return null;
                Map<String, Character> targets = AttestationConfig.targets(
                        config.optString("ts_targets", ""));
                if (!AttestationConfig.allows(targets, packages)) return null;
                switch (kind) {
                    case "ts_targets":
                        // Reveal only policies belonging to this UID.
                        targets.keySet().retainAll(Arrays.asList(packages));
                        return AttestationConfig.targetText(targets);
                    case "ts_keybox":
                        String duck = config.optString("duck_keybox", "");
                        if (config.optBoolean("duck_rkp_enabled", false)
                                && !duck.isEmpty()
                                && config.optLong("duck_keybox_expiry", 0)
                                        > System.currentTimeMillis()) {
                            return duck;
                        }
                        return config.optString(kind, "");
                    case "ts_patch":
                        return config.optString(kind, "");
                    default:
                        return null;
                }
            }
        } catch (IllegalStateException | IllegalArgumentException e) {
            // An unreadable file must not make application startup fail.
            return null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private void restartTargets(int userId, Set<String> packages) {
        ActivityManager am = getContext().getSystemService(ActivityManager.class);
        if (am == null) return;
        Set<Integer> killed = new HashSet<>();
        PackageManager pm = getContext().getPackageManager();
        for (String pkg : packages) {
            try {
                int uid = pm.getPackageUidAsUser(pkg, userId);
                if (UserHandle.getUserId(uid) == userId
                        && UserHandle.getAppId(uid) >= Process.FIRST_APPLICATION_UID
                        && !Process.isIsolated(uid) && killed.add(uid)) {
                    // Kill the UID, including cached processes and shared-UID siblings.
                    am.killUid(uid, "Attestation configuration changed");
                }
            } catch (PackageManager.NameNotFoundException ignored) {
                // Removed targets need no restart.
            }
        }
    }
}
