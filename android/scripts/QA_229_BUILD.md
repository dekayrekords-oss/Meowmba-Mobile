# Separate build-229 QA copy

Use only `com.example.meowmba.test229fix` and its `.test` runner. This is the approved synthetic-conversation QA copy alongside owner apps; it is not a Play upload or a current-release source baseline. Root owns all builds and device actions. Preserve owner apps and every existing app's data. No sensitive permission grants, role changes, account setup or cloud spending are authorized.

## Build profile and local assets

The release-profile QA flags are:

```text
-PincludeMwdat=false
-PqaApplicationId=com.example.meowmba.test229fix
-PqaPrebuiltNativeDir=/absolute/path/to/meowmba-play229-fix/work/native-debug
-PqaSmolChat=true
:app:assembleRelease
:app:assembleReleaseAndroidTest
```

Use existing JDK/SDK/cached dependencies and one build owner. Do not combine `qaSmolChat=true` with `qaSmolProbe=true`; the latter is the original publisher-artifact calibration experiment. QA disables debug/daily, retains public feature/permission boundaries and minification, and reuses the existing approved debug signer without generating a key. Its release instrumentation runner is AndroidJUnitRunner.

QA packages the original pinned Qwen assets plus the separate derived Smol overlay inside the APK. Production continues to use its install-time asset pack, release signer requirements, pinned native sources and default Qwen behavior. `qaPrebuiltNativeDir` is QA-only and its three original-229 arm64 bridges must pass the existing byte/hash pins.

The derived model is 142,819,328 bytes, SHA-256 `fc669ecfaa7cfc743c67caf2ffe49ad5203efffccc697786cec66e68958529bd`. The metadata-only system-prefix correction leaves the tokenizer, TFLite graph and EOS2 unchanged. It is an application-authored derivative, with separate legal/notice/provenance assets; it is not the original publisher hash.

Verify the existing original/derived files without modifying them:

```sh
python3 scripts/derive_smol_chatml.py \
  --source work/smol135-assets/basic_chat/SmolLM2_135M_Instruct.litertlm \
  --output work/smol135-derived/SmolLM2_135M_Instruct-chatml.litertlm \
  --verify-only
```

The reusable utility requires explicit source/output paths, rejects optimized Python and overwrites, and performs no download or native inference. Its refactored script hash differs from the original transformation script recorded in the existing provenance. Verify-only does not rewrite that historical provenance. To stage a previously absent overlay after verifying the existing derived/legal files:

```sh
python3 scripts/verify_qa_smol_chat_assets.py \
  --derived-dir work/smol135-derived \
  --stage-assets-dir work/smol135-chat-assets
```

Staging hardlinks the task-owned model and copies three small metadata/legal files; never edit the linked model in place. It refuses an existing destination. Use `--assets-dir work/smol135-chat-assets` to verify an already staged overlay. The active overlay excludes the original calibration model.

## Reproducing the pinned overlay from a source-only patch

Model weights are deliberately excluded from the patches. Supply the exact original publisher artifact locally (SHA-256 `ccdc5c85735743f081b7d44ca309cab569f76c0f2f0e8e163449a63721969c37`) with `SMOL_LICENSE.txt` beside it. The three immutable application-authored historical files are preserved under `docs/models/smol135-qa/`; their byte hashes are the package verifier's pins. They are not publisher-original provenance.

Generate the model into a new directory, preserving the newly generated provenance there as a separate reproduction record:

```sh
mkdir work/smol135-reproduced
python3 scripts/derive_smol_chatml.py \
  --source work/smol135-assets/basic_chat/SmolLM2_135M_Instruct.litertlm \
  --output work/smol135-reproduced/SmolLM2_135M_Instruct-chatml.litertlm
```

Fresh provenance contains a new timestamp, script hash and absolute paths, so it intentionally differs from the historical pinned JSON. Do not replace the fresh reproduction record or claim it is publisher-original. Assemble a separate pinned-input directory from the newly reproduced model and the immutable historical metadata; then use the existing verifier/stager:

```sh
python3 - <<'PYCODE'
from pathlib import Path
import os, shutil
model = Path("work/smol135-reproduced/SmolLM2_135M_Instruct-chatml.litertlm")
inputs = Path("work/smol135-pinned-source")
inputs.mkdir()  # Refuses an existing directory; does not overwrite.
os.link(model, inputs / model.name)
for name in ("SMOL_LICENSE.txt", "SMOL_DERIVED_NOTICE.txt", "SMOL_DERIVED_PROVENANCE.json"):
    shutil.copyfile(Path("docs/models/smol135-qa") / name, inputs / name)
PYCODE
python3 scripts/verify_qa_smol_chat_assets.py \
  --derived-dir work/smol135-pinned-source \
  --stage-assets-dir work/smol135-chat-assets
```

The verifier checks the reproduced model's exact derived hash and all three immutable byte pins before staging. No original/derived model or fresh provenance is overwritten. These are reproduction instructions; this task has not generated an additional model copy.

## Measured scope and remaining acceptance

Smol QA uses CPU with two threads, context 1024/output 128, a 520-token instruction/template reserve and 376 UTF-8 input bytes, no `/no_think`, and the real Basic system instruction in its system role. The QA cold threshold is 1792 MiB: the maximum observed whole-QA-process HWM 611448 KiB (~597.1 MiB), plus the existing 900 MiB ongoing reserve and 256 MiB variability margin, rounded upward to 64 MiB. Resident 900 MiB, total RAM 3 GiB, Android `lowMemory` and thermal vetoes remain. Production Qwen retains its 2816 MiB cold guard.

The derived/system/native probe initialized successfully, gave three semantically correct answers, and exercised active cancellation plus retry. Two exact-format quality criteria failed and remain failures. Measurements cover one physical phone; no reviewer-range global-pressure experiment was performed. The active Smol `BasicChatProvider` first-launch/chat acceptance is still unrun. The assembled QA candidate is not proof that the Play warning is resolved. Current ADB is empty; the attempted update stopped at device-state checking before mutation.

## Verify and install only the exact approved QA artifacts

Before any install/update, verify both APKs' exact package IDs, version, `testOnly=true`, public boundaries, public signer certificate and hashes. The app must be nondebuggable and labelled **Meow QA 229 RAM**. Verify all JNI retention/ELF/ZIP16 KiB alignment. Run both asset verifiers against the same final app APK and bind results to its SHA-256:

```sh
python3 scripts/verify_qa229_inputs.py --apk /path/to/final-app.apk \
  --apkanalyzer /path/to/existing/sdk/cmdline-tools/latest/bin/apkanalyzer
python3 scripts/verify_qa_smol_chat_assets.py --apk /path/to/final-app.apk
```

Run the existing `apksigner verify --verbose --print-certs` separately for app and runner. Check the intended phone's explicit serial and online/authorized state, then inspect installed QA app/runner identity, test-only status, signer continuity and UID. Owner packages are never installation targets.

The initial-install rule required both dedicated QA IDs to be absent and used no replacement flag. That installation has happened: the calibration QA copy is already installed. The user subsequently approved updates of this owned QA copy. A scoped `-r` update is now allowed only for those verified QA IDs with matching signer/UID continuity, using the exact verified artifacts and explicit serial; preserve all QA and owner data. Keep the required test-only install opt-in, and do not downgrade, uninstall, clear data or silently target another package. If the phone is absent/offline/unauthorized or any identity/certificate/UID check fails, stop before mutation.

After an approved update, run the active provider/first-launch/chat/cancel/retry acceptance tests with synthetic data. Keep direct native-probe results, policy tests, final APK checks and end-to-end provider results separate. Self-contained QA packaging does not validate Play install-time asset delivery.
