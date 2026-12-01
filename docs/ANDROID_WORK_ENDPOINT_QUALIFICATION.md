<!--
SPDX-FileCopyrightText: 2026 SecPal Contributors
SPDX-License-Identifier: CC0-1.0
-->

# Physical Android Work endpoint qualification

This procedure prepares isolated endpoint evidence for [ADR-026][adr].
It requires an authorized physical Android device, an approved build and
signing identity for the trial, and an off-device verifier. Record the
source SHA, Android version, model, build scope, attestation trust source,
and result. Keep certificates and transcripts private, and omit device
serials, IMEIs, keys, credentials and full transcripts from shared evidence.

## Exchange profile

The verifier creates a 32-byte cryptographically random enrollment
challenge, represented as canonical unpadded base64url. It retains the
expected test origin, package and signing certificate identity, and
expiration in its own state. The instrumented client generates a separate
P-256 signing key in Android Keystore and returns the leaf-first certificate
chain as base64url DER. This trial uses an ephemeral alias limited to the
qualification run.

Verify the certificate path and certificate revocation off-device using
the approved attestation roots. Check the trusted attestation extension
binding to the issued challenge, hardware-enforced generated signing key,
algorithm and digest, locked verified boot and the qualified application
identity. Verify the trusted device scope using the actual evidence.
Software attestation and unsupported or unverifiable evidence are denied.
Application signing identifies the trial build. The attested hardware key
identifies the endpoint.

After accepting enrollment, the verifier issues a second independent
32-byte challenge. It binds that challenge in server state to the exact
key, credential context, test audience and simulated request. The client
signs the ASCII bytes for `SecPal work endpoint proof v1`, one zero byte,
then the 32 challenge bytes. The response is a base64url DER ECDSA
signature using SHA-256. The verifier checks the signed challenge against
that context and consumes it atomically at most once before returning
success. Expired challenges, changed request or credential contexts,
replays and substitutions fail. Production endpoint approval, revocation
and User or membership authorization remain separate from this trial.

## Opt-in instrumentation

Use the `io.secpal` Work application owned by #717 and its isolated local
test signing. Install only the approved Work debug and instrumentation
APKs on the selected physical device. Standard instrumentation omits the
opt-in argument. Record the trial package and verified test certificate
identity. A Work debug profile is scoped to the isolated trial.

```bash
adb -s "$serial" shell am instrument -w -r --user "$android_user" \
  -e class 'app.secpal.WorkEndpointHardwareQualificationTest#exchangeWithQualificationVerifier' \
  -e secpalWorkQualification enroll \
  -e secpalWorkEnrollmentNonce "$enrollment_nonce" \
  io.secpal.test/androidx.test.runner.AndroidJUnitRunner
```

The host reads the AndroidX start and pass events for the exact method
and requires a successful instrument command completion. Only the single
`secpalWorkQualificationResult` status bundle between those events can
supply verifier input. Keep any local inspection of raw output in private
storage under a restrictive umask.
The enrollment result has `version` and `attestation_chain`. Repeat the
command with action `prove`, the same enrollment nonce and a separately
issued `secpalWorkProofNonce`. The proof result has `version` and
`signature_der`. Run the same command with action `discard` and the
enrollment nonce to remove the lab key.

Verify the physical positive case and denial of a replay, expired
or wrong request context, missing or tampered certificate evidence and
unsupported software identity. Retain the bounded result and remove lab
transcripts according to the test environment's retention policy.
Compilation of this probe and any synthetic test results are source
evidence. The independent physical result gates the supported proof profile.

## Local execution on 840G11

Use the protected merge of [Android PR #718][work-app] and the signed
qualification revision published by [Android #959][qualification]. Obtain both
exact commits before running. The runner matches its current checkout
against the published SHA provided by the operator, verifies both GitHub
signatures and the protected Work merge, and records both source revisions in
the resulting evidence. It builds from fresh Git archives and overlays
only the reviewed instrumentation, using Node 26, JDK 21, the Android
SDK platform 36 with build tools 36.0.0, Platform Tools, Python 3.11 or
later, OpenSSL, Bash, Git, and authenticated GitHub CLI.

Connect one authorized physical device by USB. Use Android 12 or later
with Google-rooted hardware key attestation, supported model-property
attestation and a locked bootloader running Verified Boot. Enable USB
debugging, unlock the test device and accept the workstation's ADB prompt.
Use a dedicated device on which neither Work APK is present in any Android
user. The runner checks each user's package inventory, including retained
uninstalled packages. Keep user and package configuration stable throughout
the trial.

After checking out the exact signed qualification revision and fetching
the protected Work source, run the following command on 840G11. Keep
`JAVA_HOME` and `ANDROID_SDK_ROOT` set to the accepted local toolchain.
Choose an evidence path inside a private directory on the workstation.
Set `qualification_sha` to the exact approved runner SHA from the handoff.

```bash
work_sha=$(gh pr view 718 -R SecPal/android --json state,mergeCommit \
  --jq 'select(.state == "MERGED") | .mergeCommit.oid')
git fetch origin "$work_sha"
bash scripts/work-qualification/run.bash \
  /absolute/private/work-evidence.json "$work_sha" "$qualification_sha"
```

The two APKs are `work-debug.apk` and `work-debug-androidTest.apk`. Both
use a fresh local Work debug keystore generated in the disposable build
directory by the existing Work Gradle task. APK identity, instrumentation
target, signing certificate and artifact digests are verified before
installation. DEX inspection requires runtime definitions for the AndroidX
runner, AndroidX test support, JUnit and the exact public `@Test` method.
Those test classes must be absent from the Work APK. Android instrumentation
executes in the Work application context and checks that context before
opening Android Keystore. The probe adds no privileged permissions. The
temporary keys and APKs are removed at exit. No production private signing
key is needed. The same runner's
`--prepare-only WORK_CANDIDATE_SHA` mode validates the local build and
verifier without a device and produces preparation evidence only.

The off-device verifier uses Google's Android Key Attestation library at
`621149c4ebaeeea844d6f43098687c73c4d370a3` (v0.4) with its pinned Google
trust anchors. The workstation obtains Google's current X.509 status list
over HTTPS and rejects certificates listed as revoked or suspended. Google
defines the update interval via HTTP `Cache-Control`. The runner checks the
provider's explicit `max-age` against the response's corrected age from
`Date`, `Age` and request timing, then accounts for elapsed time through
verification. An expired or unverifiable response stops qualification.
Retrieval time, response date, cache age and the response digest are recorded
separately. The provider does not publish an authenticated per-response
publication timestamp in the status JSON.

To check the canonical response from the workstation before connecting the
device, run `python3 scripts/work-qualification/qualify.py --check-status`.
The physical runner retrieves and verifies the response again.
[Android verification guidance][android] · [HTTP caching][http-caching]

The verifier applies the exact app version and signer, generated P-256
signing key, hardware security level, verified and locked boot, fresh
enrollment challenge and hardware-attested device model. It rejects
missing and altered certificates, a denied certificate, a different
signer and a different enrollment challenge. The subsequent proof uses
an independent short-lived challenge, an exact verifier-held context and
the attested key. Negative tests cover invalid context, altered signature,
another key, expiry and replay.

The local run stops any still-running qualification process before
`discard`, confirms the alias is absent, uninstalls the trial APKs, and
verifies their absence in every Android user. After an interrupt, let the
runner finish the bounded cleanup. A cleanup diagnostic retains the
original failure when both operations fail. If the device disconnects or
the host cannot finish cleanup, reconnect the same device, confirm no
unrelated Work installation appeared, and remove and verify the trial
packages before another run. Disable USB debugging and withdraw the
workstation's ADB authorization after the trial if it was enabled only
for this work.

Return the bounded JSON summary to #959 for independent review. The
adjacent `*.private.json` contains the certificate chain and protocol
transcript for replay of the verification by an authorized reviewer.
Both files are created with restrictive permissions. Keep the private
copy on 840G11 or transfer it only through the approved private evidence
channel. Do not attach it to the public issue or PR. Delete the private
copy after accepted verification and according to its retention policy.
The isolated trial does not enroll or approve a production endpoint.

[adr]: https://github.com/SecPal/.github/blob/507472e82c1c1fc1ffeb113c694cb219354f08ad/docs/adr/20261002-client-trust-offline-recovery-adr026.md
[work-app]: https://github.com/SecPal/android/pull/718
[qualification]: https://github.com/SecPal/android/issues/959
[android]: https://developer.android.com/privacy-and-security/security-key-attestation
[http-caching]: https://www.rfc-editor.org/rfc/rfc9111.html#section-4.2
