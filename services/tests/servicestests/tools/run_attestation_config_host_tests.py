#!/usr/bin/env python3
"""Exercise the configuration helper with platform JSON sources, without a ROM build.

This supplies only the JUnit assertion/annotation subset used by this test. It is
Migration runs an extracted production method with a map-backed JSONObject stub;
this is not an Android instrumentation run and does not exercise Binder, disk
atomicity, the org.json parser, user lifecycle, process killing or Keystore.
"""
import pathlib
import subprocess
import tempfile


def method(source, signature):
    start = source.index(signature)
    opening = source.index("{", start)
    depth = 1
    end = opening + 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


def integration_guards(root, service):
    server = (root / "services/java/com/android/server/SystemServer.java").read_text()
    pixel = (root / "core/java/com/android/internal/util/crdroid/PixelPropsUtils.java").read_text()
    spi = (root / "keystore/java/android/security/keystore2/AndroidKeyStoreSpi.java").read_text()
    assert "startService(AttestationConfigService.class)" in server
    assert "AttestationService" not in server
    for old in ("spoofBuildGms", "SPOOF_PIXEL_PI", "sIsFinsky", "sCertifiedProps",
                "onEngineGetCertificateChain", "gms_certified_props", "droidguard"):
        assert old not in pixel
    assert "PixelPropsUtils" not in spi
    # Generic TYPE/TAGS must not affect GMS/Vending when PIF is off.
    props = method(pixel, "public static void setProps(")
    skip = props.index('if (packageName.equals("com.google.android.gms")')
    generic = props.index("propsToChangeGeneric.forEach")
    assert skip < props.index('|| packageName.equals("com.android.vending")', skip) < generic
    assert "return;" in props[skip:generic]
    for flag in ("SPOOF_PIXEL_GPHOTOS", "SPOOF_PIXEL_GAMES", "SPOOF_PIXEL_NETFLIX"):
        assert pixel.count(flag) == 2
    for old in ("SystemProperties", "gms_certified_props", "HttpURLConnection", "delete("):
        assert old not in service
    assert 'new File(Environment.getDataSystemCeDirectory(userId)' in service
    assert 'FileUtils.setPermissions(out.getFD(), 0600' in service
    assert "publishBinderService" not in service
    manager = method(service, "private static void requireManager(")
    assert "UserHandle.getAppId(uid) != Process.SYSTEM_UID" in manager
    metadata = method(service, "public Bundle getConfig(")
    assert metadata.index("requireManager(uid)") < metadata.index("Binder.clearCallingIdentity()")
    assert 'result.putString("ts_keybox",' not in metadata
    assert '"ts_keybox_present"' in metadata and '"ts_keybox_summary"' in metadata
    reader = method(service, "public String getForCaller(")
    assert reader.index("Binder.getCallingUid()") < reader.index("Binder.clearCallingIdentity()")
    for guard in ("Process.FIRST_APPLICATION_UID", "Process.isIsolated(uid)",
                  "users.isUserUnlocked(userId)", "AttestationConfig.allowsPif(packages)",
                  "AttestationConfig.allows(targets, packages)",
                  'config.optBoolean("pif_enabled", false)',
                  'config.optBoolean("ts_enabled", false)'):
        assert guard in reader
    for event in ("onUserStopping", "onUserStopped"):
        assert "mConfigs.remove(user.getUserIdentifier())" in method(service, "public void " + event)
    load = method(service, "private JSONObject loadLocked(")
    assert load.index("requireUnlocked(userId)") < load.index("mConfigs.get(userId)")
    assert load.index("migrateLegacyPi(config)") < load.index("saveLocked(userId, config)")
    save = method(service, "private void saveLocked(")
    assert save.index("out.getFD().sync()") < save.index("file.finishWrite(out)")
    assert save.index("file.finishWrite(out)") < save.index("Arrays.equals(bytes, stored)")
    assert save.index("Arrays.equals(bytes, stored)") < save.index("mConfigs.put(userId, config)")
    assert "mConfigs.remove(userId)" in save
    mutation = method(service, "public void setConfig(")
    assert mutation.index("saveLocked(userId, next)") < mutation.index("restartTargets(userId, restart)")
    restart = method(service, "private void restartTargets(")
    assert "getPackageUidAsUser(pkg, userId)" in restart and "am.killUid(uid," in restart
    assert "UserHandle.getUserId(uid) == userId" in restart
    stored = method(service, "private static void validateStored(")
    assert "checkStoredKeybox(config, \"ts_keybox\"" in stored
    assert "checkStoredKeybox(config, \"duck_keybox\"" in stored
    check = method(service, "private static void checkStoredKeybox(")
    assert check.index("keyboxExpired(xml)") < check.index("KeyBoxManager.validate(xml)")
    expired = method(service, "private static boolean keyboxExpired(")
    assert "CertificateExpiredException" in expired
    # GameProps: client fetches through AMS, server gates on its own enabled flag.
    gameprops = method(service, "public void setConfig(")
    assert 'case "gameprops_config":' in gameprops
    assert "AttestationConfig.checkSize(value, AttestationConfig.CONFIG_LIMIT)" in gameprops
    assert "gamePropsPackages" in method(
        service, "private static Set<String> gamePropsPackages(")
    gp_reader = method(service, "public String getForCaller(")
    gp_branch = gp_reader.index('kind.equals("gameprops_config")')
    assert gp_reader.index('config.optBoolean("gameprops_enabled", false)', gp_branch) > gp_branch
    client = (root / "core/java/android/security/gameprops/GamePropsSpoofService.java").read_text()
    assert "service.getSpoofGamePropsConfig()" in client
    assert "sun.misc.Unsafe" in client and "did not stick" in client
    aidl = (root / "core/java/android/app/IActivityManager.aidl").read_text()
    assert "String getSpoofGamePropsConfig();" in aidl
    ams = (root / "services/core/java/com/android/server/am/ActivityManagerService.java").read_text()
    assert 'service.getForCaller("gameprops_config")' in ams
    thread = (root / "core/java/android/app/ActivityThread.java").read_text()
    hook = thread.index("GamePropsSpoofService gameProps =")
    assert thread.index("gameProps.spoofForPackage(data.appInfo.packageName)", hook) > hook
    print("PASS gameprops client/server/AIDL/hook source guards")
    print("PASS expiry-disables-feature source guards")
    print("PASS activation/default-off/migration/permissions/cache/privacy/restart source guards")


def main():
    root = pathlib.Path(__file__).resolve().parents[4]
    service = (root / "services/core/java/com/android/server/spoof/AttestationConfigService.java").read_text()
    integration_guards(root, service)
    platform = [
        root / "core/java/android/util" / name
        for name in (
            "JsonReader.java", "JsonWriter.java", "JsonToken.java", "JsonScope.java",
            "MalformedJsonException.java",
        )
    ]
    platform += [
        root / "core/java/com/android/internal/util/StringPool.java",
        root / "ravenwood/annotations-src/android/ravenwood/annotation/RavenwoodKeepWholeClass.java",
        root / "services/core/java/com/android/server/spoof/AttestationConfig.java",
        root / "services/tests/servicestests/src/com/android/server/spoof/AttestationConfigTest.java",
    ]
    harness = {
        "org/json/JSONException.java": """package org.json;
public class JSONException extends Exception {
    public JSONException(String message) { super(message); }
}""",
        "org/json/JSONObject.java": """package org.json;
public class JSONObject {
    private final java.util.Map<String, Object> values = new java.util.HashMap<>();
    public boolean has(String key) { return values.containsKey(key); }
    public Object get(String key) throws JSONException {
        if (!has(key)) throw new JSONException("Missing key");
        return values.get(key);
    }
    public JSONObject put(String key, Object value) throws JSONException {
        values.put(key, value);
        return this;
    }
}""",
        "com/android/server/spoof/AttestationConfigService.java": (
            "package com.android.server.spoof;\nimport org.json.*;\n"
            "public class AttestationConfigService {\n"
            'private static final String MIGRATION_VERSION = "legacy_pi_migration_version";\n'
            + method(service, "static boolean migrateLegacyPi(") + "\n}"),
        "org/junit/Test.java": """package org.junit;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD)
public @interface Test {}""",
        "org/junit/Assert.java": """package org.junit;
public class Assert {
    public static void assertEquals(Object a, Object b) {
        if (!java.util.Objects.equals(a, b)) throw new AssertionError(a + " != " + b);
    }
    public static void assertTrue(boolean b) {
        if (!b) throw new AssertionError("expected true");
    }
    public static void assertFalse(boolean b) {
        if (b) throw new AssertionError("expected false");
    }
    public static void fail(String s) { throw new AssertionError(s); }
}""",
        "Runner.java": """public class Runner {
    public static void main(String[] args) throws Exception {
        Class<?> c = Class.forName("com.android.server.spoof.AttestationConfigTest");
        Object test = c.getConstructor().newInstance();
        int count = 0;
        for (var method : c.getDeclaredMethods()) {
            if (!method.isAnnotationPresent(org.junit.Test.class)) continue;
            try {
                method.invoke(test);
                System.out.println("PASS " + method.getName());
                count++;
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw new AssertionError(method.getName(), e.getCause());
            }
        }
        if (count == 0) throw new AssertionError("No tests found");
        System.out.println(count + " host tests passed (not an Android runtime test)");
    }
}""",
    }
    with tempfile.TemporaryDirectory(prefix="attestation-config-test-") as tmp:
        work = pathlib.Path(tmp)
        sources = []
        for name, content in harness.items():
            path = work / "src" / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
            sources.append(path)
        classes = work / "classes"
        subprocess.run([
            "javac", "--release", "17", "-d", str(classes),
            *map(str, platform + sources),
        ], check=True)
        subprocess.run(["java", "-cp", str(classes), "Runner"], check=True)


if __name__ == "__main__":
    main()
