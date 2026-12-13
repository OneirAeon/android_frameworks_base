# TS/PIF Android 14 port — integrated, runtime unverified

The Android 14 Settings UI and legacy PI migration are included. SystemServer
starts the new configuration service instead of the old automatic updater.
**This is not a build/boot-tested or production-ready ROM feature.** Both features
start disabled; importing material/configuration does not automatically enable them.
No Play Integrity verdict or hardware-origin guarantee is promised.

## Sources and attribution

Engine baseline:
- Repository: https://github.com/crdroidandroid/android_frameworks_base
- Snapshot: https://github.com/crdroidandroid/android_frameworks_base/commit/06094e60a77be0c3ba87bc543f7d9323493d0ac3
- TS introduction: https://github.com/crdroidandroid/android_frameworks_base/commit/b2e15146d5b53ec7b2fb55cbc6c8bec8ee5c6e98
  - Author: rmp22, 2025-12-24T22:09:41Z.
  - Original message credits Dakkshesh and 5ec1cff; signed off by rmp22 and Pranav Vashi.
- PIF introduction: https://github.com/crdroidandroid/android_frameworks_base/commit/eebc1f5b69145c1865a0e804828dd6de0216f088
  - Author: rmp22, 2025-12-25T05:15:12Z; original credits include osm0sis.
- Native PIF virtualization: https://github.com/crdroidandroid/android_frameworks_base/commit/c3efac1f5148003198c6635801e5ae703561144e
  - Author: Saikrishna1504, 2026-10-15T19:26:48Z; co-author KOWX712.
- Engine commits retain the introduction/native-port author and date while explicitly
  identifying this as a manually adapted snapshot, not an unchanged cherry-pick.
  Later baseline fixes remain attributable to their upstream history; local A14
  integration, configuration, migration, tests and UI are separate commits.
- Repository licensing indicators are `MODULE_LICENSE_APACHE2` and `NOTICE`.
  Several original engine classes have no individual copyright/license header;
  those files are not relabeled with an invented author or a claimed new license.
  Repository indicators are evidence of upstream's declared licensing, not an
  independent determination of ownership of every contribution.

EvoX UI behavior reference (UI reimplemented with A14 preferences):
- https://github.com/Evolution-X/packages_apps_Evolver/commit/d333b936ec786e47d3fa7ac323de97497242c218

This staging patch does not claim to contain the closed-source TrickyStore module
or to be endorsed by its authors, crDroid, or Evolution X.

## Intended boundaries

- Native Android 14 preference UI, no Expressive theme, Duck RKP, keybox downloads,
  automatic target seeding, profile fetching or silent app-data wiping.
- Separate enable flags, default off; manual material/configuration only.
- Server infers caller user from Binder UID, rejects unlisted/shared UID siblings,
  and denies configuration to isolated processes and locked users.
- Privileged management is restricted to the system app ID (the existing Settings
  app uses `android.uid.system`). It is not a new permission for third-party apps.
- An atomic 0600 file in `system_ce/<user>/attestation_config.json` contains private
  material and configuration. Nothing stores keyboxes in readable Settings keys.
- The management Bundle omits private material. Only an explicitly allowed target
  UID receives the XML through client getters. This necessarily exposes imported
  material to that target process and does not provide hardware nonexportability.
- Config changes restart affected application UIDs; no package data is erased by
  ordinary configuration changes. Optional Play Store data clearing is a separate,
  explicitly confirmed destructive action, scoped to the current Settings user.

## Android 14 UI and migration

- Miscellaneous now opens separate PIF and TS preference pages, registered in
  SettingsGateway, with isolated English/Indonesian resources. No Expressive UI.
- PIF: bounded UTF-8 JSON import/editor/delete, profile summary, six implemented
  flags (build, properties, provider, signature, Vending build/SDK), advanced reset
  and separately confirmed Play Store data clearing.
- TS: bounded UTF-8 keybox import/delete and certificate validity summary, patch
  date, installed-application picker, per-package modes, target-list editor/import/
  export. Private keyboxes are not exported or placed in fragment saved state.
- Raw target-list editing/import is available for packages not shown by the picker.
  AUTO may select software generation; GENERATE explicitly uses software material.
  Clearing an editor requires confirmation. Imports/exports run off the UI thread;
  the maximum byte limit does not impose a timeout on a stalled SAF provider.
- Config is reloaded from the server after each operation. Target export reads
  directly from the service before opening output, rather than a recreated fragment's
  empty cache. Invalid editor input remains available until saving succeeds.
  The editor input and save button are disabled during submission and restored on
  failure, preventing later edits from being discarded by an earlier save callback.
- Target modes use tracked ordinary dialogs, not restored AndroidX dialogs bound
  to asynchronously recreated preferences. All custom dialogs close on destruction;
  they are not restored after rotation. Advanced reset writes explicit defaults,
  including for a flags-only profile, and picker removal requires confirmation.
- Private input is never logged; Android immutable strings and target-process
  delivery still prevent any promise of complete in-memory key material erasure.
- The per-user private `legacy_pi_migration_version` marker is persisted atomically
  with initially disabled PIF/TS flags. Existing legacy files/properties are not
  deleted, imported or used to automatically enable new configuration.
- The legacy PI toggle/updater/blocker and GMS/Vending PixelProps path are retired
  together. Games, Photos and Netflix remain in PixelPropsUtils.

## Deliberate engine adaptations

- Use A14 APIs rather than replacing entire framework classes with newer versions.
- Preserve stock behavior for non-targets, disabled/unavailable configuration,
  StrongBox, Curve25519, explicit attestation keys and internal probe aliases.
- LEAF_HACK is applied during eligible generation and keeps the generated private
  key rather than generating a replacement software private key. It does not
  rewrite all preexisting keys at certificate-read time.
- CERT_GEN uses a software-generated key imported into Keystore; it must not be
  described as hardware-origin. Unsupported protections must be rejected, not
  silently discarded.
- Network revocation machinery, Photos extras and default target lists are removed.
- MODULE_HASH retrieval via newer supplementary-attestation APIs is unavailable on
  this A14 branch; no value is fabricated through an absent API.
- JNI property virtualization depends on the bionic property-area layout; guards and
  rollback are required. Runtime and SELinux compatibility remain unverified.

These differences require device tests; they are not an assertion of functional
parity with the newer donor.

## Validation and completion

Host validation on 2026-12-12, rerun before committing on 2026-12-13:

- Configuration/migration: 9 tests compile and exercise the actual platform JSON
  reader/writer, configuration helper and extracted migration method, with a minimal
  JUnit assertion shim; migration uses a map-backed JSONObject stub, not the
  platform JSON persistence implementation. Integration source guards cover default-off migration,
  activation, permissions, cache eviction, metadata privacy and target UID restart.
- Client: javac syntax parsing of 13 client/framework/integration Java sources; 12 executable
  checks of extracted XML input/date helpers; compilation of the native helper
  namespace with host stubs using `clang++ -Wall -Wextra -Werror`, followed by
  synthetic mapping/inline/long/dirty/bounds checks; source guard assertions for
  stock eligibility, import authorizations, unsupported protections and offline use.
- UI: 11 executable boundary checks using the actual SAF input helper, syntax
  parsing of four new UI Java sources, XML parsing, English/Indonesian parity,
  new-resource uniqueness, mode arrays, fragment registration and transient flags.
  Structural regression guards also check export freshness, editor success cleanup,
  submission locking/failure recovery, tracked dialogs, common target-mode selection
  and explicit reset defaults; these
  are not Android lifecycle execution tests.
- A broader default-resource scan found pre-existing duplicate string names in
  Settings/crDroidSettings; none uses the new `oa_` prefix. This patch does not
  remove existing resource variants or unrelated resource overrides.

These checks are **not** an Android semantic compile or a full cryptographic/XML
parser runtime test. They do not test Binder, file ownership/SELinux, CE lifecycle,
KeyMint/hardware import, live property remapping, boot or Google server decisions.
Source guard assertions check source structure, not runtime behavior.

Run from this repository:

```bash
python3 -I services/tests/servicestests/tools/run_attestation_config_host_tests.py
```

```bash
python3 -I core/java/android/security/trickystore/tests/client_port_test.py
```

UI checks, from the workspace root:

```bash
python3 -I packages/apps/crDroidSettings/tests/attestation_ui_host_test.py
```

Before shipping this feature:
1. Test service access using real Binder caller identities, locked users, secondary
   users, shared UIDs, deletion, malformed imports and storage failure.
2. Build framework, services, libandroid_runtime and Settings in a complete A14
   build checkout; this workspace lacks a complete `.repo`/Soong build environment.
3. Exercise ordinary Keystore keys, protected keys, both TS generation modes,
   absent/deleted keyboxes, JNI property paths and rollback on a test device.
4. Inspect log output for secrets, CE file labeling/permissions, startup latency,
   crashes and regressions in unrelated package spoofing.
5. Exercise UI rotation/backgrounding, SAF cancellation/invalid/oversize/slow files,
   invalid editors, mode changes, deletion confirmations, migration/reboot and
   secondary-user behavior. Play Store wiping must never happen without confirmation.

After syncing these changes into a complete tree, open bash from fish, initialize
that checkout and select its known device lunch target. Do not guess a lunch
product or run these build commands in this sparse workspace.

```bash
bash
```

```bash
source build/envsetup.sh
```

After selecting the checkout's normal lunch target:

```bash
m framework-minus-apex services libandroid_runtime Settings
```

No keybox material has been fetched or supplied. No integrity verdict is promised.
Upstream authorship and references have been verified for local commits.
The engine ports and local A14 integration are recorded separately. No push,
full ROM build or device attestation test has been performed.
