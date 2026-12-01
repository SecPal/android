#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 SecPal Contributors
# SPDX-License-Identifier: AGPL-3.0-or-later

"""One-shot Work qualification from a trusted host outside the Android device."""

import argparse
import base64
from contextlib import contextmanager
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import subprocess
import tempfile
import time
from urllib.request import Request, parse_http_list, urlopen
from zipfile import BadZipFile, ZipFile


STATUS_URL = "https://android.googleapis.com/attestation/status"
DOMAIN = b"SecPal work endpoint proof v1\0"
RUNNER = "io.secpal.test/androidx.test.runner.AndroidJUnitRunner"
TEST = "app.secpal.WorkEndpointHardwareQualificationTest"
TEST_METHOD = "exchangeWithQualificationVerifier"
TEST_DESCRIPTOR = ("L" + TEST.replace(".", "/") + ";").encode()
INSTRUMENTATION_CLASSES = {
    ("L" + RUNNER.split("/", 1)[1].replace(".", "/") + ";").encode(),
    b"Landroidx/test/ext/junit/runners/AndroidJUnit4;",
    b"Landroidx/test/platform/app/InstrumentationRegistry;",
    b"Lorg/junit/Test;",
    b"Lorg/junit/runner/JUnitCore;",
    TEST_DESCRIPTOR,
}
PACKAGES = ("io.secpal", "io.secpal.test")
MAX_INPUT = 4 * 1024 * 1024
ANDROID_USER = r"(?:0|[1-9][0-9]*)"
PACKAGE_LINE = re.compile(rb"package:([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)*)")
USER_LINE = re.compile(r"[ \t]+UserInfo\{(" + ANDROID_USER + r"):[^\r\n]*:[0-9a-fA-F]+\}(?: running)?")
PACKAGE_MANAGER_FAILURE = (
    b"Error:", b"Failure [", b"Exception occurred while executing", b"java.lang.SecurityException:",
)


class QualificationError(Exception):
    pass


def require(condition, label):
    if not condition:
        raise QualificationError(label)


def run(label, *command, timeout=60, expected=True):
    try:
        result = subprocess.run(
            command, capture_output=True, timeout=timeout, check=False,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        raise QualificationError(label) from error
    if expected:
        require(result.returncode == 0, label)
    return result


def decode(token, maximum):
    require(isinstance(token, str) and len(token) <= 2 * maximum, "encoding")
    require(re.fullmatch(r"[A-Za-z0-9_-]+", token), "encoding")
    value = base64.urlsafe_b64decode(token + "=" * (-len(token) % 4))
    require(len(value) <= maximum and encode(value) == token, "encoding")
    return value


def encode(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode("ascii")


def json_object(items):
    result = dict(items)
    require(len(result) == len(items), "duplicate_json_field")
    return result


def document(payload):
    require(len(payload) <= MAX_INPUT, "input_size")
    return json.loads(payload, object_pairs_hook=json_object)


def status_freshness(headers, received, started, received_monotonic):
    directives = []
    for header in headers.get_all("Cache-Control", []):
        for directive in parse_http_list(header):
            name, _, value = directive.partition("=")
            directives.append((name.strip().lower(), value.strip()))
    max_ages = [value for name, value in directives if name == "max-age"]
    dates = headers.get_all("Date", [])
    ages = headers.get_all("Age", [])
    require(len(max_ages) == 1 and len(dates) == 1 and len(ages) <= 1
            and not any(name in {"no-cache", "no-store"} for name, _ in directives),
            "status_freshness")
    # Google specifies an explicit max-age for clients. Do not infer a
    # publication time from HTTP Date, Age, Expires or Last-Modified.
    max_age = re.fullmatch(r'([0-9]{1,10})|"([0-9]{1,10})"', max_ages[0])
    age = ages[0].strip() if ages else "0"
    require(max_age is not None and re.fullmatch(r"[0-9]{1,10}", age), "status_freshness")
    try:
        date = parsedate_to_datetime(dates[0])
        require(date.utcoffset() is not None, "status_freshness")
        apparent_age = (received - date).total_seconds()
    except (ValueError, TypeError, OverflowError) as error:
        raise QualificationError("status_freshness") from error
    require(apparent_age >= -60, "status_freshness")
    age_at_receipt = max(apparent_age, int(age) + (received_monotonic - started))
    lifetime = int(max_age[1] or max_age[2])
    require(0 <= age_at_receipt < lifetime, "status_freshness")
    return {
        "retrieved_utc": received.isoformat(),
        "response_date_utc": date.astimezone(timezone.utc).isoformat(),
        "age_header_seconds": int(age) if ages else None,
        "age_at_receipt_seconds": age_at_receipt,
        "max_age_seconds": lifetime,
    }, received_monotonic + lifetime - age_at_receipt


def revocations():
    request = Request(STATUS_URL, headers={
        "Accept": "application/json",
        "Cache-Control": "no-cache",
    })
    started = time.monotonic()
    with urlopen(request, timeout=30) as response:
        require(response.geturl() == STATUS_URL and response.status == 200, "status_origin")
        receipt, deadline = status_freshness(
            response.headers, datetime.now(timezone.utc), started, time.monotonic(),
        )
        body = response.read(MAX_INPUT + 1)
    data = document(body)
    require(isinstance(data, dict) and set(data) == {"entries"}
            and isinstance(data["entries"], dict), "status_schema")
    for serial, item in data["entries"].items():
        require(re.fullmatch(r"[a-f1-9][a-f0-9]*", serial) and isinstance(item, dict)
                and item.get("status") in {"REVOKED", "SUSPENDED"}, "status_entry")
    require(time.monotonic() < deadline, "status_freshness")
    receipt["sha256"] = hashlib.sha256(body).hexdigest()
    return sorted(data["entries"]), body, receipt, deadline


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def artifact_identity(tools, path, package):
    badging = run("apk_identity", tools / "aapt2", "dump", "badging", path).stdout.decode()
    match = re.search(r"^package: name='([^']+)' versionCode='([0-9]*)'", badging, re.M)
    require(match and match[1] == package, "apk_package")
    if package == PACKAGES[1]:
        manifest = run("instrumentation_manifest", tools / "aapt2", "dump", "xmltree",
                       "--file", "AndroidManifest.xml", path).stdout.decode()
        entries = re.findall(r"^\s*E: instrumentation[^\n]*\n((?: +A:[^\n]*\n)+)", manifest, re.M)
        require(len(entries) == 1
                and re.search(r':name\([^)]+\)="androidx\.test\.runner\.AndroidJUnitRunner"', entries[0])
                and re.search(r':targetPackage\([^)]+\)="io\.secpal"', entries[0]),
                "instrumentation_target")
    else:
        require(match[2] and int(match[2]) > 0, "apk_version")
    signed = run("apk_signature", tools / "apksigner", "verify", "--print-certs", path)
    signers = re.findall(rb"^Signer #[0-9]+ certificate SHA-256 digest: ([a-f0-9]{64})$",
                         signed.stdout, re.M)
    require(len(signers) == 1, "apk_signer_count")
    return int(match[2] or "0"), signers[0].decode()


def dex_definitions(dump):
    sections = re.split(rb"^Class #([0-9]+)( annotations:| +-)\n", dump, flags=re.M)
    annotations = {}
    definitions = {}
    for index, kind, block in zip(sections[1::3], sections[2::3], sections[3::3]):
        if kind == b" annotations:":
            annotations[index] = block
            continue
        descriptor = re.search(rb"^  Class descriptor\s*:\s*'(L[^'\r\n]+;)'$", block, re.M)
        require(descriptor is not None and descriptor[1] not in definitions, "apk_dex")
        has_test = False
        if descriptor[1] == TEST_DESCRIPTOR:
            method = TEST_METHOD.encode()
            annotated = re.search(
                rb"^Annotations on method #[0-9]+ '" + method + rb"'\n((?:  VISIBILITY[^\n]+\n)+)",
                annotations.get(index, b""), re.M,
            )
            has_test = bool(
                annotated and b"  VISIBILITY_RUNTIME Lorg/junit/Test;\n" in annotated[1]
                and re.search(rb"^      name +: '" + method + rb"'\n"
                              rb"      type +: '\(\)V'\n"
                              rb"      access +: 0x0001 \(PUBLIC\)$", block, re.M)
            )
        definitions[descriptor[1]] = has_test
    require(definitions, "apk_dex")
    return definitions


def defined_dex_classes(tools, apk):
    with ZipFile(apk) as archive, tempfile.TemporaryDirectory(prefix="work-dex.") as directory:
        dex_files = [
            entry for entry in archive.infolist()
            if re.fullmatch(r"classes(?:[2-9]|[1-9][0-9]+)?\.dex", entry.filename)
        ]
        require(dex_files and len({entry.filename for entry in dex_files}) == len(dex_files), "apk_dex")
        classes = {}
        dex = Path(directory) / "classes.dex"
        for entry in dex_files:
            with archive.open(entry) as source, dex.open("wb") as target:
                shutil.copyfileobj(source, target)
            dump = run("dexdump", tools / "dexdump", "-a", dex).stdout
            definitions = dex_definitions(dump)
            require(classes.keys().isdisjoint(definitions), "apk_dex")
            classes.update(definitions)
        return classes


def verify_instrumentation_classes(tools, work, test):
    test_classes = defined_dex_classes(tools, test)
    work_classes = defined_dex_classes(tools, work)
    require(INSTRUMENTATION_CLASSES <= test_classes.keys(), "instrumentation_dex")
    require(test_classes[TEST_DESCRIPTOR], "instrumentation_dex_method")
    require(INSTRUMENTATION_CLASSES.isdisjoint(work_classes), "instrumentation_dex_isolation")


def instrumentation_result(output, action):
    label = "instrumentation_" + action
    require(len(output) <= MAX_INPUT, label + "_output")
    # AOSP am instrument -r emits status bundles followed by numeric status codes.
    # AndroidX reports the exact method at both its START (1) and OK (0) events.
    parts = re.split(rb"^INSTRUMENTATION_STATUS_CODE: (-?[0-9]+)\r?$", output, flags=re.M)
    require(re.findall(rb"^INSTRUMENTATION_CODE: ([^\r\n]+)", output, re.M) == [b"-1"]
            and parts[-1].strip().splitlines()[-1:] == [b"INSTRUMENTATION_CODE: -1"]
            and not re.search(rb"^(?:INSTRUMENTATION_FAILED:|onError:|INSTRUMENTATION_RESULT: shortMsg=)",
                              output, re.M), label + "_completion")
    codes = parts[1::2]
    require([code for code in codes if code != b"2"] == [b"1", b"0"],
            label + "_test")
    fields = {
        b"class": TEST.encode(),
        b"test": TEST_METHOD.encode(),
        b"numtests": b"1",
    }
    for block, code in zip(parts[::2], codes):
        if code in (b"1", b"0"):
            for name, value in fields.items():
                require(re.findall(rb"^INSTRUMENTATION_STATUS: " + name + rb"=(.*?)\r?$", block, re.M)
                        == [value], label + "_test")
    statuses = rb"^INSTRUMENTATION_STATUS: secpalWorkQualificationResult=(.*?)\r?$"
    values = re.findall(statuses, output, re.M)
    if action == "discard":
        require(codes == [b"1", b"0"] and not values, label + "_evidence")
        return None
    require(codes == [b"1", b"2", b"0"] and len(values) == 1
            and re.findall(statuses, parts[2], re.M) == values, label + "_evidence")
    try:
        result = document(values[0])
    except (QualificationError, ValueError) as error:
        raise QualificationError(label + "_evidence") from error
    require(isinstance(result, dict), label + "_evidence")
    return result


class Device:
    def __init__(self, adb):
        self.adb = adb
        lines = run("adb_devices", adb, "devices", "-l").stdout.decode().splitlines()
        require(lines and lines[0] == "List of devices attached", "adb_devices_output")
        connected = [line.split() for line in lines[1:] if line.strip()]
        require(len(connected) == 1 and len(connected[0]) >= 2
                and connected[0][1] == "device", "one_authorized_device_required")
        self.serial = connected[0][0]
        require(re.fullmatch(rb"usb:[^\s]+", self.call("get-devpath").strip()), "physical_usb_required")
        user = self.call("shell", "am", "get-current-user").strip().decode()
        require(re.fullmatch(ANDROID_USER, user), "android_user")
        self.user = user

    def call(self, *args, timeout=60, label=None):
        return run(label or "adb_" + args[0], self.adb, "-s", self.serial, *args,
                   timeout=timeout).stdout

    def property(self, name):
        return self.call("shell", "getprop", name).decode().strip()

    def package_manager_list(self, inventory, *options):
        label = "android_" + inventory + "_command"
        result = run(label, self.adb, "-s", self.serial, "shell", "pm", "list",
                     inventory, *options, expected=False)
        lines = result.stdout.splitlines()
        require(result.returncode == 0 and not result.stderr.strip()
                and not any(line.lstrip().startswith(PACKAGE_MANAGER_FAILURE) for line in lines),
                label)
        return lines

    def packages(self, user, *, include_uninstalled=False):
        options = ("--user", user, "-u") if include_uninstalled else ("--user", user)
        lines = self.package_manager_list("packages", *options)
        entries = [PACKAGE_LINE.fullmatch(line) for line in lines]
        require(entries and all(entries), "android_packages_output")
        return {entry[1].decode("ascii") for entry in entries}

    def users(self):
        lines = self.package_manager_list("users")
        require(lines and lines[0] == b"Users:", "android_users_output")
        try:
            entries = [USER_LINE.fullmatch(line.decode("utf-8")) for line in lines[1:]]
        except UnicodeDecodeError as error:
            raise QualificationError("android_users_output") from error
        require(entries and all(entries), "android_users_output")
        users = [entry[1] for entry in entries]
        require(len(set(users)) == len(users) and self.user in users, "android_users_output")
        return users

    def preflight(self):
        require(all(not set(PACKAGES).intersection(self.packages(user, include_uninstalled=True))
                    for user in self.users()),
                "existing_work_package")
        sdk = self.property("ro.build.version.sdk")
        model = self.property("ro.product.model")
        require(re.fullmatch(r"[0-9]{2,3}", sdk) and int(sdk) >= 31, "android_12_or_later_required")
        require(re.fullmatch(r"[A-Za-z0-9 .()+_-]{1,100}", model), "device_model")
        require(self.property("ro.kernel.qemu") in {"", "0"}, "emulator_or_invalid_property")
        return model, int(sdk)

    def instrument(self, action, enrollment, proof=None):
        args = ["shell", "am", "instrument", "-w", "-r", "--user", self.user,
                "-e", "class", TEST + "#" + TEST_METHOD, "-e", "secpalWorkQualification", action,
                "-e", "secpalWorkEnrollmentNonce", enrollment]
        if proof is not None:
            args += ["-e", "secpalWorkProofNonce", proof]
        label = "instrumentation_" + action + "_command"
        result = run(label, self.adb, "-s", self.serial, *args, RUNNER, timeout=90)
        require(result.returncode == 0 and not result.stderr.strip(), label)
        return instrumentation_result(result.stdout, action)


def verify_attestation(directory, verifier, chain, nonce, signer, version, model, denied):
    require(isinstance(chain, list) and 2 <= len(chain) <= 8, "chain_length")
    for certificate in chain:
        decode(certificate, 8192)
    incoming = directory / "verify.json"
    incoming.write_text(json.dumps({
        "chain": chain, "nonce": nonce, "signer": signer, "version": version,
        "model": model, "denied": denied,
    }), encoding="utf-8")
    try:
        output = run("attestation_rejected", verifier, incoming).stdout
    finally:
        incoming.unlink()
    verified = document(output)
    public = directory / "verified-key.der"
    public.write_bytes(decode(verified.pop("public_key_der"), 1024))
    public_pem = directory / "verified-key.pem"
    public_pem.write_bytes(run("attested_p256_public_key", "openssl", "pkey", "-pubin",
                               "-inform", "DER", "-in", public, "-pubout").stdout)
    return public_pem, verified


class Proof:
    def __init__(self, directory, key, now=time.monotonic):
        self.key = key
        self.nonce = secrets.token_bytes(32)
        self.now = now
        self.expires = self.now() + 120
        self.context = (secrets.token_bytes(32), "isolated-work-qualification",
                        "POST /work-qualification/proof", digest(key))
        self.consumed = False
        self.message = directory / "proof-input"
        self.signature = directory / "proof-signature"
        self.message.write_bytes(DOMAIN + self.nonce)

    def verify(self, signature, context):
        if self.consumed or self.now() >= self.expires or context != self.context:
            return False
        self.signature.write_bytes(signature)
        checked = run("proof_signature", "openssl", "dgst", "-sha256", "-verify", self.key,
                      "-signature", self.signature, self.message, expected=False)
        if checked.returncode != 0:
            return False
        self.consumed = True
        return True

    def verify_with_negative_cases(self, signature):
        for index in range(len(self.context)):
            wrong_context = list(self.context)
            wrong_context[index] = "substituted"
            require(not self.verify(signature, tuple(wrong_context)), "proof_context")
        tampered = signature[:-1] + bytes([signature[-1] ^ 1])
        require(not self.verify(tampered, self.context), "proof_signature_tamper")
        other_key = self.message.parent / "untrusted-key.pem"
        run("negative_key", "openssl", "genpkey", "-algorithm", "EC",
            "-pkeyopt", "ec_paramgen_curve:prime256v1", "-out", other_key)
        other_signature = run("negative_signature", "openssl", "dgst", "-sha256",
                              "-sign", other_key, self.message).stdout
        other_key.unlink()
        require(not self.verify(other_signature, self.context), "proof_wrong_key")
        original_expiry = self.expires
        self.expires = self.now()
        require(not self.verify(signature, self.context), "proof_expired")
        self.expires = original_expiry
        require(self.verify(signature, self.context), "proof_positive")
        require(not self.verify(signature, self.context), "proof_replay")


def self_test_proof(directory):
    key = directory / "synthetic.pem"
    run("synthetic_key", "openssl", "genpkey", "-algorithm", "EC",
        "-pkeyopt", "ec_paramgen_curve:prime256v1", "-out", key)
    public = directory / "synthetic-public.pem"
    run("synthetic_public_key", "openssl", "pkey", "-in", key, "-pubout", "-out", public)
    proof = Proof(directory, public)
    signature = run("synthetic_sign", "openssl", "dgst", "-sha256", "-sign", key,
                    proof.message).stdout
    proof.verify_with_negative_cases(signature)


def inspect_prepared(args):
    scope = document((args.prepared / "build.json").read_bytes())
    work = args.prepared / "work-debug.apk"
    test = args.prepared / "work-debug-androidTest.apk"
    require(scope["work_apk_sha256"] == digest(work)
            and scope["instrumentation_apk_sha256"] == digest(test), "apk_integrity")
    version, signer = artifact_identity(args.build_tools, work, PACKAGES[0])
    _, test_signer = artifact_identity(args.build_tools, test, PACKAGES[1])
    require(signer == test_signer, "instrumentation_signer")
    verify_instrumentation_classes(args.build_tools, work, test)
    return scope, work, test, version, signer


def interrupt_trial(_signum, _frame):
    raise QualificationError("interrupted")


@contextmanager
def installed_trial(device, work, test, enrollment):
    attempted = []
    ready = False
    failure = None
    try:
        for path, package in ((work, PACKAGES[0]), (test, PACKAGES[1])):
            attempted.append(package)
            installed = device.call("install", "-t", "--user", device.user, path, timeout=180,
                                    label="install_" + package)
            require(installed.splitlines()[-1:] == [b"Success"], "install_output_" + package)
            require(package in device.packages(device.user), "installed_package_" + package)
        ready = True
        yield
    except QualificationError as error:
        failure = error
        raise
    finally:
        # A terminated adb client may leave instrumentation running on the device.
        # Finish bounded cleanup on the selected user before honoring another signal.
        dispositions = {sig: signal.signal(sig, signal.SIG_IGN) for sig in (signal.SIGINT, signal.SIGTERM)}
        cleanup = []
        try:
            if ready:
                try:
                    device.call("shell", "am", "force-stop", "--user", device.user, PACKAGES[0],
                                label="stop_qualification_process")
                    device.instrument("discard", enrollment)
                except QualificationError as error:
                    cleanup.append(str(error))
            for package in reversed(attempted):
                try:
                    users = device.users()
                    require(all(package not in device.packages(user, include_uninstalled=True)
                                for user in users if user != device.user), "package_in_another_user")
                    if package in device.packages(device.user, include_uninstalled=True):
                        uninstalled = device.call("uninstall", package, label="uninstall_" + package)
                        require(uninstalled.strip() == b"Success", "uninstall_output")
                    require(all(package not in device.packages(user, include_uninstalled=True)
                                for user in device.users()), "package_cleanup")
                except QualificationError as error:
                    cleanup.append(f"{package}:{error}")
        finally:
            for sig, disposition in dispositions.items():
                signal.signal(sig, disposition)
        if cleanup:
            prefix = f"{failure}; " if failure is not None else ""
            raise QualificationError(prefix + "device_cleanup_required (" + ", ".join(cleanup) + ")")


def qualify(args, directory):
    scope, work, test, version, signer = inspect_prepared(args)
    denied, status_body, status, status_deadline = revocations()
    device = Device(args.adb)
    model, sdk = device.preflight()
    enrollment = encode(secrets.token_bytes(32))
    with installed_trial(device, work, test, enrollment):
        enrollment_expires = time.monotonic() + 120
        evidence = device.instrument("enroll", enrollment)
        require(set(evidence) == {"version", "attestation_chain"} and evidence["version"] == 1,
                "attestation_schema")
        verifier = args.prepared / "verifier" / "bin" / "keyattestation"
        require(time.monotonic() < status_deadline, "status_freshness")
        key, accepted = verify_attestation(directory, verifier, evidence["attestation_chain"],
                                           enrollment, signer, version, model, denied)
        require(time.monotonic() < enrollment_expires, "enrollment_expired")
        proof = Proof(directory, key)
        response = device.instrument("prove", enrollment, encode(proof.nonce))
        require(set(response) == {"version", "signature_der"} and response["version"] == 1,
                "proof_schema")
        signature = decode(response["signature_der"], 80)
        require(8 <= len(signature) <= 72, "ecdsa_der_size")
        proof.verify_with_negative_cases(signature)
    require(time.monotonic() < status_deadline, "status_freshness")
    summary = {
        "profile": "secpal-work-endpoint-qualification-v1",
        "scope": scope, "apk_signer_sha256": signer, "device_sdk_observed": sdk,
        "attestation": accepted, "revocation_status": status,
        "verified_utc": datetime.now(timezone.utc).isoformat(),
        "result": "physical-trial-pass", "device_cleanup": "verified",
        "denials": ["wrong_enrollment_nonce", "wrong_signer", "missing_chain",
                    "tampered_chain", "locally_denied_certificate", "wrong_proof_context",
                    "tampered_proof", "wrong_proof_key", "expired_proof", "proof_replay"],
    }
    audit = {
        "attestation": evidence,
        "enrollment_nonce": enrollment,
        "proof_nonce": encode(proof.nonce),
        "proof": response,
        "revocation_response": encode(status_body),
    }
    return summary, audit


def write_evidence(path, evidence):
    with path.open("x", encoding="utf-8") as destination:
        json.dump(evidence, destination, indent=2)
        destination.write("\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prepared", type=Path)
    parser.add_argument("--adb", type=Path)
    parser.add_argument("--build-tools", type=Path)
    parser.add_argument("--evidence", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--self-test", action="store_true")
    mode.add_argument("--inspect-apks", action="store_true")
    mode.add_argument("--check-status", action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    for sig in (signal.SIGINT, signal.SIGTERM):
        signal.signal(sig, interrupt_trial)
    try:
        with tempfile.TemporaryDirectory(prefix="secpal-work-proof.") as tmp:
            directory = Path(tmp)
            if args.self_test:
                self_test_proof(directory)
                print("Synthetic proof checks passed. Physical qualification is pending.")
                return
            if args.inspect_apks:
                scope, _, _, version, signer = inspect_prepared(args)
                print(json.dumps({**scope, "work_version_code": version, "lab_signer_sha256": signer}))
                return
            if args.check_status:
                _, _, receipt, _ = revocations()
                print(json.dumps(receipt))
                return
            require(all((args.prepared, args.adb, args.build_tools, args.evidence)), "arguments")
            private = args.evidence.with_name(args.evidence.name + ".private.json")
            require(not os.path.lexists(args.evidence) and not os.path.lexists(private),
                    "evidence_exists")
            evidence, audit = qualify(args, directory)
            write_evidence(private, audit)
            write_evidence(args.evidence, evidence)
            print("Isolated physical trial completed. Submit the bounded evidence for independent review.")
    except (QualificationError, BadZipFile, ValueError, OSError, TypeError, KeyError) as error:
        label = str(error) if isinstance(error, QualificationError) else "unavailable_or_invalid_input"
        parser.exit(1, "Work qualification stopped: " + label + "\n")


if __name__ == "__main__":
    main()
