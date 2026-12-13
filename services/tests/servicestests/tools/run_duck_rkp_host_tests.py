#!/usr/bin/env python3
"""Host checks for Duck RKP integration; no Android build or HAL runtime."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
RKP = ROOT / "services/core/java/com/android/server/security/rkp"
SPOOF = ROOT / "services/core/java/com/android/server/spoof"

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

# Source guards for the integration points.
manager = (RKP / "DuckRkpManager.java").read_text()
config = (SPOOF / "AttestationConfigService.java").read_text()
ams = (ROOT / "services/core/java/com/android/server/am/ActivityManagerService.java").read_text()
aidl = (ROOT / "core/java/android/app/IActivityManager.aidl").read_text()

assert "requireManager()" in method(manager, "public synchronized Bundle getState(")
assert "requireManager()" in method(manager, "public synchronized void setEnabled(")
assert "requireManager()" in method(manager, "public synchronized void provision(")
assert "UserHandle.getAppId(uid) != Process.SYSTEM_UID" in method(manager, "private static void requireManager(")

getState = method(manager, "public synchronized Bundle getState(")
assert 'state.putBoolean("available"' in getState
assert 'state.putBoolean("enabled"' in getState
assert 'state.putBoolean("busy"' in getState
assert 'state.putBoolean("has_keybox"' in getState
assert 'state.putBoolean("active"' in getState
assert 'state.putLong("expires_at"' in getState
assert 'state.putLong("retry_after_ms"' in getState
assert 'state.putString("stage"' in getState
assert 'state.putString("error"' in getState
assert 'state.putInt("detail"' in getState

provision = method(manager, "public synchronized void provision(")
assert 'if (!mConfig.getDuckRkpEnabled())' in provision
assert 'throw new IllegalStateException("Device RKP is disabled")' in provision
assert 'if (mBusy || now - mLastAttempt < COOLDOWN_MS)' in provision
assert 'throw new IllegalStateException("An RKP request is active or was attempted recently")' in provision
assert 'mWorker.execute(this::runProvisioning)' in provision

runProv = method(manager, "private void runProvisioning(")
assert 'DuckRkpV1.provision(stage -> progress(stage))' in runProv
assert 'validateGenerated(result.xml)' in runProv
assert 'mConfig.saveDuckKeybox(result.xml, result.expiresAt)' in runProv
assert 'mStage = "ready"' in runProv

validate = method(manager, "private static long validateGenerated(")
assert 'manager.parseKeybox(xml)' in validate
assert 'manager.getKeybox("EC")' in validate
assert 'Signature.getInstance("SHA256withECDSA")' in validate
assert 'proof.verify(signature)' in validate
assert 'DuckRkpCertificates.validate(certificates)' in validate

# Config service integration.
assert 'mDuckRkp = new DuckRkpManager(this)' in config
assert 'public com.android.server.security.rkp.DuckRkpManager getDuckRkpManager()' in config
assert 'case "duck_keybox_enabled":' in config
assert 'case "duck_keybox":' in config
assert 'duckKeyboxExpiry(value)' in config
assert 'KeyBoxManager.validate(xml)' in config
assert 'next.put("duck_keybox_expiry", expiry)' in config
assert 'kind.startsWith("duck_")' in config
assert 'config.optBoolean("duck_rkp_enabled", false)' in config
assert 'config.optLong("duck_keybox_expiry", 0)' in config

# AIDL and AMS delegation.
assert 'Bundle getDuckRkpState();' in aidl
assert 'void setDuckRkpEnabled(boolean enabled);' in aidl
assert 'void provisionDuckRkp();' in aidl
assert 'public Bundle getDuckRkpState()' in ams
assert 'public void setDuckRkpEnabled(boolean enabled)' in ams
assert 'public void provisionDuckRkp()' in ams
assert 'service.getDuckRkpManager().getState()' in ams
assert 'service.getDuckRkpManager().setEnabled(enabled)' in ams
assert 'service.getDuckRkpManager().provision()' in ams

# Java syntax parse of the new sources.
with tempfile.TemporaryDirectory(prefix="duck-rkp-test-") as temp:
    temp = Path(temp)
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
    sources = [RKP / name for name in
               ("DuckRkpCbor.java", "DuckRkpCertificates.java", "DuckRkpManager.java", "DuckRkpV1.java")]
    sources += [SPOOF / "AttestationConfigService.java"]
    run("java", "-cp", str(temp), "ParseJava", *(str(p) for p in sources))

print("PASS Duck RKP source guards and Java syntax (not an Android runtime test)")