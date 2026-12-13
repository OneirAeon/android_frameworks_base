#!/usr/bin/env python3
"""Focused host checks; no Android build, Binder, KeyMint or live property remap."""
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[6]
TS = ROOT / "core/java/android/security/trickystore"
GENERATOR = ROOT / "keystore/java/android/security/keystore2/AndroidKeyStoreKeyPairGeneratorSpi.java"


def method(source, signature):
    start = source.index(signature)
    opening = source.index("{", start)
    depth = 1
    end = opening + 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


def run(*args):
    result = subprocess.run(args, capture_output=True, text=True)
    if result.returncode:
        raise AssertionError(result.stdout + result.stderr)
    return result.stdout


with tempfile.TemporaryDirectory(prefix="ts-client-test-") as temp:
    temp = Path(temp)
    # Javac parser only: catches malformed Java without pretending SDK stubs are present.
    parser = temp / "ParseJava.java"
    parser.write_text('''import javax.tools.*;
import com.sun.source.util.JavacTask;
import java.util.*;
public class ParseJava {
 public static void main(String[] args) throws Exception {
  var compiler = ToolProvider.getSystemJavaCompiler();
  var diagnostics = new DiagnosticCollector<JavaFileObject>();
  try (var files = compiler.getStandardFileManager(diagnostics, null, null)) {
   var task = (JavacTask) compiler.getTask(null, files, diagnostics,
       List.of("-proc:none"), null, files.getJavaFileObjects(args));
   task.parse();
   for (var d : diagnostics.getDiagnostics()) {
    if (d.getKind() == Diagnostic.Kind.ERROR) throw new AssertionError(d.toString());
   }
  }
 }
}''')
    run("javac", "-d", str(temp), str(parser))
    java_files = list(TS.glob("*.java")) + list((TS.parent / "pif").glob("*.java"))
    java_files += [GENERATOR, ROOT / "core/java/android/app/ActivityThread.java"]
    java_files += [ROOT / path for path in (
        "services/core/java/com/android/server/spoof/AttestationConfigService.java",
        "services/core/java/com/android/server/am/ActivityManagerService.java",
        "services/java/com/android/server/SystemServer.java",
        "core/java/com/android/internal/util/crdroid/PixelPropsUtils.java",
        "keystore/java/android/security/keystore2/AndroidKeyStoreSpi.java",
    )]
    run("java", "-cp", str(temp), "ParseJava", *(str(p) for p in java_files))
    print(f"PASS Java syntax: {len(java_files)} client/framework/integration sources")

    keybox = (TS / "KeyBoxManager.java").read_text()
    patch = (TS / "AttestationUtils.java").read_text()
    helpers = method(keybox, "private static boolean isSafeXmlInput(")
    helpers += method(patch, "private static int[] parsePatchDate(")
    helpers += method(patch, "private static boolean isValidPatchDate(")
    test = temp / "BoundaryTest.java"
    test.write_text('''public class BoundaryTest {
static final int MAX_XML_BYTES = 256 * 1024;
static final java.util.regex.Pattern PATCH_DATE_FORMAT = java.util.regex.Pattern.compile(
 "(?:[0-9]{6}|[0-9]{8}|[0-9]{4}-[0-9]{2}|[0-9]{4}-[0-9]{2}-[0-9]{2})");
''' + helpers + '''
static void check(boolean value) { if (!value) throw new AssertionError(); }
public static void main(String[] args) {
 check(!isSafeXmlInput(null));
 check(isSafeXmlInput("x".repeat(MAX_XML_BYTES)));
 check(!isSafeXmlInput("x".repeat(MAX_XML_BYTES + 1)));
 check(!isSafeXmlInput("é".repeat(MAX_XML_BYTES / 2 + 1)));
 check(!isSafeXmlInput("<!DOCTYPE x SYSTEM 'file:///etc/passwd'><x/>"));
 check(!isSafeXmlInput("<!ENTITY a 'secret'>"));
 check(isSafeXmlInput("<Keybox/>"));
 check(parsePatchDate("2024-02-29") != null);
 check(parsePatchDate("2025-02-29") == null);
 check(parsePatchDate("2024-13-01") == null);
 check(parsePatchDate("202404") != null);
 check(parsePatchDate("2024-01-01 trailing") == null);
}
}''')
    run("javac", "-d", str(temp), str(test))
    run("java", "-cp", str(temp), "BoundaryTest")
    print("PASS 12 executable XML byte/declaration and patch-date boundary checks")

    # Compile/run pure native routines using synthetic storage, never live property areas.
    native = (ROOT / "core/jni/android_os_SystemProperties.cpp").read_text()
    start = native.index("namespace pif_prop_virt {")
    end = native.index("}  // namespace pif_prop_virt", start)
    native = native[start:end] + "}\n"
    cpp = temp / "native_test.cpp"
    cpp.write_text('''#include <algorithm>
#include <cerrno>
#include <climits>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <linux/futex.h>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <unistd.h>
#include <unordered_map>
#include <vector>
#include <cassert>
#include <iostream>
#define PROP_VALUE_MAX 92
#define ALOGE(...) ((void)fprintf(stderr, __VA_ARGS__))
#define ALOGD(...) ((void)fprintf(stderr, __VA_ARGS__))
#define LOG(x) std::cerr
struct prop_info {};
const prop_info* __system_property_find(const char*) { return nullptr; }
void __system_property_read_callback(const prop_info*, void (*)(void*,const char*,const char*,uint32_t), void*) {}
int __system_property_foreach(void (*)(const prop_info*, void*), void*) { return 0; }
template<typename F> void ReadProperty(const prop_info*, F&& f) { f(""); }
''' + native + '''
int main() {
 using namespace pif_prop_virt;
 MapsLine line;
 assert(parseMapsLine("1000-2000 r--s 00000000 00:01 12 /dev/__properties__/area", line));
 assert(line.start == 0x1000 && line.end == 0x2000 && line.permissions[3] == 's');
 assert(!parseMapsLine("invalid", line));
 alignas(16) char storage[1024] = {};
 Mapping mapping;
 mapping.start = reinterpret_cast<uintptr_t>(storage);
 mapping.end = mapping.start + sizeof(storage);
 Override replacement;
 replacement.offset = 256;
 replacement.value = "new";
 auto* info = reinterpret_cast<InlinePropertyInfo*>(storage + 256);
 strcpy(info->value, "old");
 info->serial = 3U << 24;
 assert(applyOverride(mapping, replacement));
 assert(!strcmp(info->value, "new") && !(info->serial & 1U));
 assert(!strcmp(storage + kDirtyBackupOffset, "old"));
 info->serial |= 1U;
 assert(!applyOverride(mapping, replacement));
 info->serial = (10U << 24) | kLongPropertyFlag;
 replacement.wasLong = true;
 replacement.longOffset = 128;
 replacement.longLen = 128;
 replacement.value = std::string(100, 'a');
 assert(applyOverride(mapping, replacement));
 assert(strlen(storage + 384) == 100 && (info->serial & kLongPropertyFlag));
 replacement.offset = 1000;
 assert(!applyOverride(mapping, replacement));
}
''')
    run("clang++", "-std=c++17", "-Wall", "-Wextra", "-Werror", str(cpp), "-o", str(temp / "native_test"))
    run(str(temp / "native_test"))
    print("PASS native helper compile and synthetic maps/inline/long/dirty/bounds checks")

# Guardrails for behavior that needs Android runtime tests later.
generator = GENERATOR.read_text()
eligibility = generator[generator.index("final boolean eligible"):generator.index("if (eligible)")]
for guard in ("!mSpec.isStrongBoxBacked()", "!isCurve25519(mEcCurveName)",
              "mAttestKeyDescriptor == null", "PURPOSE_ATTEST_KEY", "TrickyStoreTeeCheck",
              "trickystore_attestation_key", "NAMESPACE_APPLICATION"):
    assert guard in eligibility, guard
imports = method(generator, "private Collection<KeyParameter> constructKeyImportArguments()")
assert "constructKeyGenerationArguments()" in imports
for forbidden in ("Tag.PURPOSE:", "Tag.DIGEST:", "Tag.PADDING:", "Tag.USER_SECURE_ID:",
                  "Tag.ACTIVE_DATETIME:", "Tag.USAGE_COUNT_LIMIT:"):
    assert forbidden not in imports
validation = method(generator, "private void validateSoftwareAttestationSpec()")
for protection in ("isUserAuthenticationRequired", "isUserConfirmationRequired", "isUserPresenceRequired",
                   "isUnlockedDeviceRequired", "isCriticalToDeviceEncryption", "getAttestationIds"):
    assert protection in validation
for path in TS.glob("*.java"):
    source = path.read_text()
    assert not re.search(r"https?://|HttpURLConnection|REVOCATION_CACHE", source.replace("http://www.apache.org/licenses/LICENSE-2.0", ""))
assert "getSpoofPifSpoofPhotos" not in (TS.parent / "pif/PlayIntegritySpoofService.java").read_text()
print("PASS stock eligibility, authorization retention, protection rejection and offline source guards")
