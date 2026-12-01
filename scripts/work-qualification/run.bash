#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 SecPal Contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail
umask 077
step=source_checkout
trap 'printf "Work qualification stopped: %s\n" "$step" >&2' ERR

here=$(cd -- "$(dirname -- "$0")" && pwd)
repo=$(git -C "$here" rev-parse --show-toplevel)
harness=$(git -C "$repo" rev-parse HEAD)
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
: "${JAVA_HOME:?Set JAVA_HOME to JDK 21}"
: "${sdk:?Set ANDROID_SDK_ROOT to the accepted Android SDK}"
java="$JAVA_HOME/bin/java"
build_tools="$sdk/build-tools/36.0.0"
work_commit=''
evidence=''
prepare_only=false
usage() {
  printf '%s\n' 'Usage: run.bash EVIDENCE_PATH PROTECTED_WORK_SHA SIGNED_QUALIFICATION_SHA' \
    '       run.bash --prepare-only WORK_CANDIDATE_SHA' >&2
  exit 2
}
case "$#" in
  2)
    [[ "$1" == '--prepare-only' ]] || usage
    prepare_only=true
    work_commit="$2"
    ;;
  3)
    evidence=$(realpath -m -- "$1")
    work_commit="$2"
    expected_harness="$3"
    ;;
  *) usage ;;
esac
[[ "$work_commit" =~ ^[0-9a-f]{40}$ ]]
git -C "$repo" cat-file -e "$work_commit^{commit}"
test -z "$(git -C "$repo" status --porcelain -- android/work/src/androidTest scripts/work-qualification)"
if [[ "$prepare_only" == false ]]; then
  step=qualification_revision
  [[ "$expected_harness" =~ ^[0-9a-f]{40}$ && "$harness" == "$expected_harness" ]]
  test "$(gh api "repos/SecPal/android/commits/$harness" --jq .commit.verification.verified)" = true
  step=protected_work_revision
  candidate=$(gh pr view 718 -R SecPal/android --json state,mergeCommit --jq 'select(.state == "MERGED") | .mergeCommit.oid')
  test "$work_commit" = "$candidate"
  test "$(gh api "repos/SecPal/android/commits/$work_commit" --jq .commit.verification.verified)" = true
fi
step=qualification_toolchain
"$java" -version 2>&1 | grep -E 'version "21([."]|$)' >/dev/null
test -x "$sdk/platform-tools/adb"
test -x "$build_tools/aapt2"
test -x "$build_tools/apksigner"
test -x "$build_tools/dexdump"
test "$(node -p 'process.versions.node.split(".")[0]')" = 26
command -v openssl >/dev/null

# All transitory source, APKs and lab signing material live on a private disk.
step=private_build_directory
scratch=$(mktemp -d "${TMPDIR:-/var/tmp}/secpal-work-qualification.XXXXXXXX")
trap 'rm -rf -- "$scratch"' EXIT
export TMPDIR="$scratch"
export ANDROID_HOME="$sdk" ANDROID_SDK_ROOT="$sdk"
unset SECPAL_WORK_KEYSTORE_PATH SECPAL_WORK_KEYSTORE_PASSWORD SECPAL_WORK_KEY_ALIAS SECPAL_WORK_KEY_PASSWORD
unset SECPAL_USER_KEYSTORE_PATH SECPAL_USER_KEYSTORE_PASSWORD SECPAL_USER_KEY_ALIAS SECPAL_USER_KEY_PASSWORD
unset SECPAL_DPC_KEYSTORE_PATH SECPAL_DPC_KEYSTORE_PASSWORD SECPAL_DPC_KEY_ALIAS SECPAL_DPC_KEY_PASSWORD
unset SECPAL_DPC_CERT_SHA256
mkdir "$scratch/work" "$scratch/prepared"

step=work_source_archive
git -C "$repo" archive "$work_commit" | tar -xf - -C "$scratch/work"
step=instrumentation_overlay
git -C "$repo" archive "$harness" -- android/work/src/androidTest | tar -xf - -C "$scratch/work"
git -C "$repo" archive "$harness" -- scripts/work-qualification | tar -xf - -C "$scratch"
step=qualification_runner_tests
python3 -m unittest discover -s "$scratch/scripts/work-qualification" -p 'test_*.py'
step=instrumentation_overlay
cat >> "$scratch/work/android/work/build.gradle" <<'GRADLE'

android.defaultConfig.testInstrumentationRunner = 'androidx.test.runner.AndroidJUnitRunner'
dependencies {
    androidTestImplementation "androidx.test.ext:junit:$androidxJunitVersion"
    androidTestImplementation 'androidx.test:runner:1.6.1'
}
GRADLE

step=work_dependency_install
cd "$scratch/work"
npm ci --no-audit --no-fund >&2
step=work_apk_assembly
./android/gradlew --no-daemon --max-workers=2 -p android \
  :work:assembleDebug :work:assembleDebugAndroidTest >&2
step=work_artifact_collection
cp "$scratch/work/android/work/build/outputs/apk/debug/work-debug.apk" \
  "$scratch/prepared/"
cp "$scratch/work/android/work/build/outputs/apk/androidTest/debug/work-debug-androidTest.apk" \
  "$scratch/prepared/"

# Verify with the maintained Android certification-path library at its reviewed revision.
step=verifier_source
verifier_commit=621149c4ebaeeea844d6f43098687c73c4d370a3
verifier="$scratch/keyattestation"
git init -q "$verifier"
git -C "$verifier" fetch --quiet --depth=1 https://github.com/android/keyattestation.git "$verifier_commit"
test "$(git -C "$verifier" rev-parse FETCH_HEAD)" = "$verifier_commit"
git -C "$verifier" checkout --quiet --detach FETCH_HEAD
printf '\ndistributionSha256Sum=5b9c5eb3f9fc2c94abaea57d90bd78747ca117ddbbf96c859d3741181a12bf2a\n' \
  >> "$verifier/gradle/wrapper/gradle-wrapper.properties"
cp "$scratch/scripts/work-qualification/QualificationVerifier.kt" "$verifier/src/main/kotlin/"
cat >> "$verifier/build.gradle.kts" <<'GRADLE'

apply(plugin = "application")
extensions.configure<JavaApplication> {
    mainClass.set("app.secpal.qualification.QualificationVerifierKt")
}
GRADLE
step=verifier_build_and_tests
cd "$verifier"
./gradlew --no-daemon --max-workers=2 test installDist >&2
step=verifier_artifact_collection
mv "$verifier/build/install/keyattestation" "$scratch/prepared/verifier"

step=artifact_receipt
python3 - "$scratch/prepared" "$work_commit" "$harness" "$verifier_commit" <<'PY'
import hashlib
import json
from pathlib import Path
import sys
directory, work, harness, verifier = sys.argv[1:]
directory = Path(directory)
def digest(filename):
    with (directory / filename).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()
info = {
    "work_source": work,
    "qualification_source": harness,
    "attestation_verifier_source": verifier,
    "work_apk_sha256": digest("work-debug.apk"),
    "instrumentation_apk_sha256": digest("work-debug-androidTest.apk"),
}
(directory / "build.json").write_text(json.dumps(info, indent=2) + "\n", encoding="utf-8")
PY
trap - ERR
python3 "$scratch/scripts/work-qualification/qualify.py" --self-test
if [[ "$prepare_only" == true ]]; then
  python3 "$scratch/scripts/work-qualification/qualify.py" \
    --inspect-apks --prepared "$scratch/prepared" --build-tools "$build_tools"
else
  python3 "$scratch/scripts/work-qualification/qualify.py" \
    --prepared "$scratch/prepared" --adb "$sdk/platform-tools/adb" --build-tools "$build_tools" --evidence "$evidence" &
  trial=$!
  interrupt() {
    kill -TERM "$trial" 2>/dev/null || true
    wait "$trial" || true
    exit "$1"
  }
  trap 'interrupt 130' INT
  trap 'interrupt 143' TERM
  wait "$trial"
fi
