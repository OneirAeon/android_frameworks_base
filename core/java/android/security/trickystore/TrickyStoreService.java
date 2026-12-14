/*
 * Copyright (C) 2025-2026 AxionOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package android.security.trickystore;

import android.app.ActivityManager;
import android.app.IActivityManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.JsonReader;
import android.util.Log;

import java.io.IOException;
import java.io.StringReader;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.spec.ECGenParameterSpec;
import java.util.Map;

/**
 * @hide
 */
public class TrickyStoreService {
    private static final String TAG = "TrickyStoreService";

    private static TrickyStoreService sInstance;

    private static final class FetchResult {
        final boolean success;
        final String value;

        FetchResult(boolean success, String value) {
            this.success = success;
            this.value = value;
        }
    }

    private static final class PatchConfig {
        final CustomPatchLevel global;
        final Map<String, CustomPatchLevel> byPackage;

        PatchConfig(CustomPatchLevel global, Map<String, CustomPatchLevel> byPackage) {
            this.global = global;
            this.byPackage = Collections.unmodifiableMap(new HashMap<>(byPackage));
        }
    }

    private static final class PatchConfigBuilder {
        CustomPatchLevel global;
        final Map<String, CustomPatchLevel> byPackage = new HashMap<>();

        PatchConfig build() {
            return new PatchConfig(global, byPackage);
        }
    }

    // Publish package policy atomically. An attestation cannot see half a refresh.
    private volatile Map<String, Mode> mPackageModes = Collections.emptyMap();

    private volatile Boolean mTeeBroken = null;
    // A "healthy" result is cached for the process lifetime; a "broken" one is
    // re-checked after this long, so one transient keystore failure (early boot,
    // exhausted RKP key pool) doesn't force GENERATE mode until the next reboot.
    private static final long TEE_RECHECK_COOLDOWN_MS = 5L * 60 * 1000L;
    private volatile long mTeeCheckedAtMs = 0L;
    private volatile long mLastTargetsRefreshMs = 0L;
    private static final long TARGETS_REFRESH_COOLDOWN_MS = 5_000L;
    // Most attestations call into keybox and patch configuration repeatedly. These
    // cooldowns avoid synchronous ActivityManager Binder calls on every request.
    // Explicit refreshKeyBox()/refreshPatchLevel() still bypass the cooldown.
    private static final long CONFIG_REFRESH_COOLDOWN_MS = 5_000L;
    private final Object mKeyboxRefreshLock = new Object();
    private final Object mPatchRefreshLock = new Object();
    private volatile long mLastKeyboxRefreshElapsedMs = 0L;
    private volatile long mLastPatchRefreshElapsedMs = 0L;
    private volatile PatchConfig mPatchConfig =
            new PatchConfig(null, Collections.emptyMap());
    // Attesting through a hooked process breaks STRONG — always skipped
    // regardless of what mode the target list has for them, and never
    // auto-targeted by AxSpoofManager. Shared so the two can't drift apart.
    public static final java.util.Set<String> XPOSED_PACKAGES = java.util.Set.of(
            "org.lsposed.manager",
            "io.github.lsposed.manager",
            "de.robv.android.xposed.installer",
            "org.meowcat.edxposed.manager",
            "com.solohsu.android.edxp.manager",
            "io.va.exposed",
            "com.topjohnwu.lsplant.manager",
            "me.weishu.exposed"
    );
    private volatile String mLastKeyboxFingerprint = null;

    private final KeyBoxManager mKeyBoxManager;

    /** @hide */
    public enum Mode {
        AUTO, LEAF_HACK, GENERATE, SKIP
    }

    /** @hide */
    public static class CustomPatchLevel {
        public final String system;
        public final String vendor;
        public final String boot;
        public final String all;

        public CustomPatchLevel(String system, String vendor, String boot, String all) {
            this.system = system;
            this.vendor = vendor;
            this.boot = boot;
            this.all = all;
        }
    }

    private TrickyStoreService() {
        mKeyBoxManager = new KeyBoxManager();
    }

    public static synchronized TrickyStoreService getInstance() {
        if (sInstance == null) {
            sInstance = new TrickyStoreService();
            sInstance.initialize();
        }
        return sInstance;
    }

    public void initialize() {
        refreshTargets();
        refreshKeyBox();
        refreshPatchLevel();
        Log.i(TAG, "TrickyStoreService initialized");
    }

    private FetchResult fetchFromAms(Fetcher fetcher) {
        try {
            IActivityManager am = ActivityManager.getService();
            if (am == null) {
                Log.w(TAG, "ActivityManager not ready, retaining last trickystore configuration");
                return new FetchResult(false, null);
            }
            return new FetchResult(true, fetcher.fetch(am));
        } catch (SecurityException e) {
            return new FetchResult(true, null);
        } catch (Exception e) {
            Log.w(TAG, "TrickyStore configuration temporarily unavailable");
            return new FetchResult(false, null);
        }
    }

    private interface Fetcher {
        String fetch(IActivityManager am) throws RemoteException;
    }

    public synchronized void refreshTargets() {
        FetchResult fetched = fetchFromAms(am -> am.getSpoofTrickyStoreTarget());
        if (!fetched.success) return;
        if (fetched.value == null || fetched.value.trim().isEmpty()) {
            mPackageModes = Collections.emptyMap();
            mKeyBoxManager.clear();
            mLastKeyboxFingerprint = null;
            return;
        }
        String content = fetched.value.trim();
        if (content.length() > 64 * 1024) {
            mPackageModes = Collections.emptyMap();
            mKeyBoxManager.clear();
            mLastKeyboxFingerprint = null;
            return;
        }
        try {
            Map<String, Mode> parsed = content.startsWith("[")
                    ? parseTargetsJson(content) : parseTargetsText(content);
            mPackageModes = Collections.unmodifiableMap(parsed);
            Log.i(TAG, "Updated target policies: " + parsed.size());
        } catch (Exception e) {
            mPackageModes = Collections.emptyMap();
            mKeyBoxManager.clear();
            mLastKeyboxFingerprint = null;
            Log.w(TAG, "Invalid target policies cleared");
        }
    }

    private Map<String, Mode> parseTargetsText(String content) {
        Map<String, Mode> parsed = new HashMap<>();
        for (String raw : content.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }

            if (line.endsWith("!")) {
                String pkg = line.substring(0, line.length() - 1).trim();
                if (!pkg.isEmpty()) parsed.put(pkg, Mode.GENERATE);
            } else if (line.endsWith("?")) {
                String pkg = line.substring(0, line.length() - 1).trim();
                if (!pkg.isEmpty()) parsed.put(pkg, Mode.LEAF_HACK);
            } else if (line.endsWith("-")) {
                String pkg = line.substring(0, line.length() - 1).trim();
                if (!pkg.isEmpty()) parsed.put(pkg, Mode.SKIP);
            } else {
                parsed.put(line, Mode.AUTO);
            }
        }
        return parsed;
    }

    private Map<String, Mode> parseTargetsJson(String content) throws IOException {
        Map<String, Mode> parsed = new HashMap<>();
        try (JsonReader reader = new JsonReader(new StringReader(content))) {
            reader.beginArray();
            while (reader.hasNext()) {
                reader.beginObject();
                String pkg = null;
                String modeStr = "AUTO";
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    if ("package".equals(key)) {
                        pkg = reader.nextString();
                    } else if ("mode".equals(key)) {
                        modeStr = reader.nextString();
                    } else {
                        reader.skipValue();
                    }
                }
                reader.endObject();
                if (pkg == null) continue;
                Mode mode;
                try {
                    mode = Mode.valueOf(modeStr.toUpperCase(java.util.Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    mode = Mode.AUTO;
                }
                if (!pkg.trim().isEmpty()) parsed.put(pkg.trim(), mode);
            }
            reader.endArray();
        }
        return parsed;
    }

    public void refreshKeyBox() {
        synchronized (mKeyboxRefreshLock) {
            mLastKeyboxRefreshElapsedMs = SystemClock.elapsedRealtime();
            refreshKeyBoxLocked();
        }
    }

    private void refreshKeyBoxLocked() {
        FetchResult fetched = fetchFromAms(am -> am.getSpoofTrickyStoreKeyBox());
        if (!fetched.success) return;
        String raw = fetched.value;
        if (raw == null || raw.trim().isEmpty()) {
            // A successful empty response means the config was explicitly deleted.
            mKeyBoxManager.clear();
            mLastKeyboxFingerprint = null;
            return;
        }
        String fingerprint = sha256(raw);
        if (fingerprint.equals(mLastKeyboxFingerprint)) {
            return;
        }
        try {
            if (!mKeyBoxManager.parseKeybox(raw)) {
                mKeyBoxManager.clear();
                mLastKeyboxFingerprint = null;
                return;
            }
            if (mKeyBoxManager.hasKeyboxes()) {
                mLastKeyboxFingerprint = fingerprint;
                Log.i(TAG, "Keybox updated successfully");
            } else {
                mLastKeyboxFingerprint = null;
                Log.e(TAG, "Keybox parse produced no usable entries");
            }
        } catch (Exception e) {
            mKeyBoxManager.clear();
            mLastKeyboxFingerprint = null;
            Log.w(TAG, "Keybox update rejected");
        }
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return AttestationUtils.bytesToHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public void refreshPatchLevel() {
        synchronized (mPatchRefreshLock) {
            mLastPatchRefreshElapsedMs = SystemClock.elapsedRealtime();
            refreshPatchLevelLocked();
        }
    }

    private void refreshPatchLevelLocked() {
        FetchResult fetched = fetchFromAms(am -> am.getSpoofTrickyStorePatch());
        if (!fetched.success) return;
        String content = fetched.value;
        if (content == null || content.trim().isEmpty()) {
            mPatchConfig = new PatchConfig(null, Collections.emptyMap());
            return;
        }
        try {
            PatchConfigBuilder next = new PatchConfigBuilder();
            String trimmed = content.trim();
            if (trimmed.startsWith("{")) {
                parsePatchJson(trimmed, next);
            } else {
                parsePatchText(trimmed, next);
            }
            mPatchConfig = next.build();
        } catch (Exception e) {
            mPatchConfig = new PatchConfig(null, Collections.emptyMap());
            Log.w(TAG, "Invalid patch levels cleared");
        }
    }

    private void parsePatchText(String content, PatchConfigBuilder next) {
        String currentPackage = null;
        String system = null, vendor = null, boot = null, all = null;

        for (String raw : content.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;

            if (line.startsWith("[") && line.endsWith("]")) {
                flushPatchSection(next, currentPackage, system, vendor, boot, all);
                currentPackage = line.substring(1, line.length() - 1).trim();
                system = vendor = boot = all = null;
                continue;
            }

            int idx = line.indexOf('=');
            if (idx > 0) {
                String key = line.substring(0, idx).trim().toLowerCase();
                String value = line.substring(idx + 1).trim();
                switch (key) {
                    case "system": system = value; break;
                    case "vendor": vendor = value; break;
                    case "boot":   boot   = value; break;
                    case "all":    all    = value; break;
                }
            } else {
                all = line;
            }
        }
        flushPatchSection(next, currentPackage, system, vendor, boot, all);
    }

    // YYYY-MM[-DD], where each component may be a placeholder or a fixed number.
    private static final java.util.regex.Pattern PATCH_TEMPLATE = java.util.regex.Pattern
            .compile("^(YYYY|\\d{4})-(MM|\\d{2})(?:-(DD|\\d{2}))?$");

    /** Resolve date placeholders using UTC; preserve fixed dates and invalid values. */
    public static String resolvePatchTemplate(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        java.util.Calendar now = java.util.Calendar.getInstance(
                java.util.TimeZone.getTimeZone("UTC"));
        int currentYear = now.get(java.util.Calendar.YEAR);
        int currentMonth = now.get(java.util.Calendar.MONTH) + 1;
        int currentDay = now.get(java.util.Calendar.DAY_OF_MONTH);
        if ("today".equalsIgnoreCase(trimmed)) {
            return String.format(java.util.Locale.US, "%04d-%02d-%02d",
                    currentYear, currentMonth, currentDay);
        }
        java.util.regex.Matcher matcher = PATCH_TEMPLATE.matcher(trimmed);
        if (!matcher.matches()) return trimmed;
        boolean yearPlaceholder = "YYYY".equals(matcher.group(1));
        boolean monthPlaceholder = "MM".equals(matcher.group(2));
        boolean dayPlaceholder = "DD".equals(matcher.group(3));
        if (!yearPlaceholder && !monthPlaceholder && !dayPlaceholder) return trimmed;

        int year = yearPlaceholder ? currentYear : Integer.parseInt(matcher.group(1));
        int month = monthPlaceholder ? currentMonth : Integer.parseInt(matcher.group(2));
        if (year < 1 || year > 9999 || month < 1 || month > 12) return trimmed;
        if (matcher.group(3) == null) {
            return String.format(java.util.Locale.US, "%04d-%02d", year, month);
        }
        int day = dayPlaceholder ? currentDay : Integer.parseInt(matcher.group(3));
        // Preserve a valid day across month transitions. Only templated dates clamp.
        int maxDay = java.time.YearMonth.of(year, month).lengthOfMonth();
        if (day < 1) return trimmed;
        day = Math.min(day, maxDay);
        return String.format(java.util.Locale.US, "%04d-%02d-%02d", year, month, day);
    }

    /** Parse checks can be used by Settings without storing anything locally. */
    public static boolean isValidPatchValue(String value) {
        if (value == null) return false;
        String trimmed = value.trim();
        if ("no".equalsIgnoreCase(trimmed) || "prop".equalsIgnoreCase(trimmed)) return true;
        return AttestationUtils.isValidPatchLevel(resolvePatchTemplate(trimmed));
    }

    /** Reject invalid patch input before publishing a complete configuration snapshot. */
    private static String resolveValidatedPatchValue(String value, String field, String pkg) {
        if (value == null) return null;
        if (!isValidPatchValue(value)) {
            throw new IllegalArgumentException("Invalid " + field + " patch level for "
                    + (pkg == null ? "global configuration" : "package " + pkg)
                    + ": " + value);
        }
        return resolvePatchTemplate(value);
    }

    private void flushPatchSection(PatchConfigBuilder next,
            String pkg, String system, String vendor, String boot, String all) {
        if (system == null && vendor == null && boot == null && all == null) return;
        String resolvedAll = resolveValidatedPatchValue(all, "all", pkg);
        String resolvedSystem = resolveValidatedPatchValue(system, "system", pkg);
        String resolvedVendor = resolveValidatedPatchValue(vendor, "vendor", pkg);
        String resolvedBoot = resolveValidatedPatchValue(boot, "boot", pkg);
        CustomPatchLevel level = new CustomPatchLevel(
            resolvedSystem != null ? resolvedSystem : resolvedAll,
            resolvedVendor != null ? resolvedVendor : resolvedAll,
            resolvedBoot != null ? resolvedBoot : resolvedAll,
            resolvedAll
        );
        if (pkg == null) {
            next.global = level;
        } else {
            next.byPackage.put(pkg, level);
        }
    }

    private void parsePatchJson(String content, PatchConfigBuilder next) throws IOException {
        String system = null, vendor = null, boot = null, all = null;
        try (JsonReader reader = new JsonReader(new StringReader(content))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                switch (key) {
                    case "system": system = reader.nextString(); break;
                    case "vendor": vendor = reader.nextString(); break;
                    case "boot":   boot   = reader.nextString(); break;
                    case "all":    all    = reader.nextString(); break;
                    case "packages":
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String pkg = reader.nextName();
                            String ps = null, pv = null, pb = null, pa = null;
                            reader.beginObject();
                            while (reader.hasNext()) {
                                String pk = reader.nextName();
                                switch (pk) {
                                    case "system": ps = reader.nextString(); break;
                                    case "vendor": pv = reader.nextString(); break;
                                    case "boot":   pb = reader.nextString(); break;
                                    case "all":    pa = reader.nextString(); break;
                                    default: reader.skipValue(); break;
                                }
                            }
                            reader.endObject();
                            flushPatchSection(next, pkg, ps, pv, pb, pa);
                        }
                        reader.endObject();
                        break;
                    default: reader.skipValue(); break;
                }
            }
            reader.endObject();
        }
        flushPatchSection(next, null, system, vendor, boot, all);
    }

    private boolean isTeeStatusFresh() {
        Boolean cached = mTeeBroken;
        return cached != null && (!cached
                || System.currentTimeMillis() - mTeeCheckedAtMs < TEE_RECHECK_COOLDOWN_MS);
    }

    private void ensureTeeStatus() {
        if (isTeeStatusFresh()) return;
        synchronized (this) {
            if (isTeeStatusFresh()) return;
            boolean broken = checkTeeBroken();
            mTeeBroken = broken;
            mTeeCheckedAtMs = System.currentTimeMillis();
            AttestationUtils.setTeeBroken(broken);
        }
    }

    private boolean checkTeeBroken() {
        final String alias = "TrickyStoreTeeCheck-" + java.util.UUID.randomUUID();
        KeyStore ks = null;
        boolean created = false;
        try {
            ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias);
            }

            KeyPairGenerator kpg = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            KeyGenParameterSpec.Builder builder = new KeyGenParameterSpec.Builder(
                    alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setAttestationChallenge(new byte[16]);
            kpg.initialize(builder.build());
            created = true;
            kpg.generateKeyPair();
            Log.i(TAG, "Attested key generation probe successful");
            return false;
        } catch (Exception e) {
            // A failed probe is not proof of a damaged TEE. Unsupported attestation
            // or unavailable provisioning may produce the same failure.
            Log.w(TAG, "Attested key generation probe unavailable");
            return true;
        } finally {
            if (ks != null && created) {
                try {
                    if (ks.containsAlias(alias)) {
                        ks.deleteEntry(alias);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed to delete temporary TEE check key");
                }
            }
        }
    }

    public boolean needHack(int callingUid, String[] packages) {
        if (packages == null) return false;
        maybeRefreshTargets();
        for (String pkg : packages) {
            if (XPOSED_PACKAGES.contains(pkg)) continue;
            Mode mode = mPackageModes.get(pkg);
            if (mode == Mode.SKIP) continue;
            if (mode == Mode.LEAF_HACK) return true;
            // Only AUTO needs to know the TEE state. Probing it costs a real
            // attested key generation, so don't do it for untargeted apps.
            if (mode == Mode.AUTO && !isTeeBroken()) return true;
        }
        return false;
    }

    public boolean needGenerate(int callingUid, String[] packages) {
        if (packages == null) return false;
        maybeRefreshTargets();
        for (String pkg : packages) {
            if (XPOSED_PACKAGES.contains(pkg)) continue;
            Mode mode = mPackageModes.get(pkg);
            if (mode == Mode.SKIP) continue;
            // GENERATE needs a real keybox to sign the software certificate; without
            // one the fallback would emit a key that chains to nothing.
            if (mode == Mode.GENERATE) return hasKeyboxes();
            if (mode == Mode.AUTO && hasKeyboxes() && isTeeBroken()) return true;
        }
        return false;
    }

    // True for any non-SKIP target, independent of TEE state. Used to re-sign
    // pre-existing attested chains on readback, which needHack()/needGenerate()
    // would skip for GENERATE and for AUTO when the TEE is broken.
    public boolean isAttestationTarget(int callingUid, String[] packages) {
        if (packages == null) return false;
        maybeRefreshTargets();
        for (String pkg : packages) {
            if (XPOSED_PACKAGES.contains(pkg)) continue;
            Mode mode = mPackageModes.get(pkg);
            if (mode != null && mode != Mode.SKIP) return true;
        }
        return false;
    }

    private void maybeRefreshTargets() {
        long now = SystemClock.elapsedRealtime();
        if (mLastTargetsRefreshMs == 0 || now - mLastTargetsRefreshMs >= TARGETS_REFRESH_COOLDOWN_MS) {
            mLastTargetsRefreshMs = now;
            refreshTargets();
        }
    }

    private void maybeRefreshKeyBox() {
        long now = SystemClock.elapsedRealtime();
        if (mLastKeyboxRefreshElapsedMs != 0L
                && now - mLastKeyboxRefreshElapsedMs < CONFIG_REFRESH_COOLDOWN_MS) {
            return;
        }
        synchronized (mKeyboxRefreshLock) {
            now = SystemClock.elapsedRealtime();
            if (mLastKeyboxRefreshElapsedMs == 0L
                    || now - mLastKeyboxRefreshElapsedMs >= CONFIG_REFRESH_COOLDOWN_MS) {
                mLastKeyboxRefreshElapsedMs = now;
                refreshKeyBoxLocked();
            }
        }
    }

    private void maybeRefreshPatchLevel() {
        long now = SystemClock.elapsedRealtime();
        if (mLastPatchRefreshElapsedMs != 0L
                && now - mLastPatchRefreshElapsedMs < CONFIG_REFRESH_COOLDOWN_MS) {
            return;
        }
        synchronized (mPatchRefreshLock) {
            now = SystemClock.elapsedRealtime();
            if (mLastPatchRefreshElapsedMs == 0L
                    || now - mLastPatchRefreshElapsedMs >= CONFIG_REFRESH_COOLDOWN_MS) {
                mLastPatchRefreshElapsedMs = now;
                refreshPatchLevelLocked();
            }
        }
    }

    public KeyBoxManager getKeyBoxManager() {
        maybeRefreshKeyBox();
        return mKeyBoxManager;
    }

    public CustomPatchLevel getCustomPatchLevel() {
        maybeRefreshPatchLevel();
        return mPatchConfig.global;
    }

    public CustomPatchLevel getCustomPatchLevelForPackage(String[] packages) {
        maybeRefreshPatchLevel();
        PatchConfig config = mPatchConfig;
        if (packages != null) {
            for (String pkg : packages) {
                CustomPatchLevel level = config.byPackage.get(pkg);
                if (level != null) return level;
            }
        }
        return config.global;
    }

    /**
     * Returns true if the given patch date string is more than 12 months old.
     * Accepts YYYY-MM-DD only; unparsable or null input is treated as not stale
     * (we don't want to warn on a value we can't understand).
     */
    private static final long PATCH_STALE_THRESHOLD_MS = 365L * 24 * 60 * 60 * 1000L;

    public static boolean isPatchLevelStale(String patchDate) {
        if (patchDate == null || patchDate.isEmpty()) return false;
        try {
            java.text.SimpleDateFormat sdf =
                new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US);
            sdf.setLenient(false);
            long patchMs = sdf.parse(patchDate.trim()).getTime();
            return System.currentTimeMillis() - patchMs > PATCH_STALE_THRESHOLD_MS;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean hasKeyboxes() {
        maybeRefreshKeyBox();
        return mKeyBoxManager.hasKeyboxes();
    }

    /**
     * Returns whether the TEE is broken, forcing the check if it hasn't run yet.
     * Safe to call from any thread; the underlying check is synchronized.
     */
    public boolean isTeeBroken() {
        ensureTeeStatus();
        return Boolean.TRUE.equals(mTeeBroken);
    }
}
