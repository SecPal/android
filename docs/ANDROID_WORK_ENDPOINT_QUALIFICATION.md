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
adb -s "$serial" shell am instrument -w \
  -e class app.secpal.WorkEndpointHardwareQualificationTest \
  -e secpalWorkQualification enroll \
  -e secpalWorkEnrollmentNonce "$enrollment_nonce" \
  io.secpal.test/androidx.test.runner.AndroidJUnitRunner
```

Capture the instrumentation output into a private file with a restrictive
umask. The `secpalWorkQualificationResult` instrumentation status contains
the verifier input. Check that the selected test passed before using it.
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

[adr]: https://github.com/SecPal/.github/blob/507472e82c1c1fc1ffeb113c694cb219354f08ad/docs/adr/20261002-client-trust-offline-recovery-adr026.md
