# SPDX-FileCopyrightText: 2026 SecPal Contributors
# SPDX-License-Identifier: AGPL-3.0-or-later

from datetime import datetime, timezone
from email.message import Message
from io import BytesIO
import os
from pathlib import Path
import signal
from subprocess import CompletedProcess, run
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch
from zipfile import ZipFile

import qualify


class RunnerSourceTest(unittest.TestCase):
    def test_exact_published_signed_runner_is_required_before_device_work(self):
        source = Path(__file__).with_name("run.bash").read_bytes()
        with TemporaryDirectory() as directory:
            root = Path(directory)
            repo = root / "trial"
            repo.mkdir()
            runner = repo / "scripts" / "work-qualification" / "run.bash"
            runner.parent.mkdir(parents=True)
            runner.write_bytes(source)
            run(["git", "init", "-q", repo], check=True)
            run(["git", "-C", repo, "add", "."], check=True)
            run(["git", "-C", repo, "-c", "user.name=Fixture",
                 "-c", "user.email=fixture@example.test", "-c", "commit.gpgsign=false",
                 "commit", "-qm", "Fixture"], check=True)
            head = run(["git", "-C", repo, "rev-parse", "HEAD"], check=True,
                       capture_output=True, text=True).stdout.strip()
            gh = root / "gh"
            gh.write_text("""#!/bin/sh
case "$1:$2" in
    api:repos/SecPal/android/commits/"$TRIAL_HEAD") printf '%s\\n' "$TRIAL_SIGNATURE" ;;
    pr:view) printf '%s\\n' "$TRIAL_HEAD" ;;
    *) exit 2 ;;
esac
""")
            gh.chmod(0o700)
            environment = dict(os.environ, PATH=f"{root}:{os.environ['PATH']}",
                               JAVA_HOME=str(root), ANDROID_SDK_ROOT=str(root), TRIAL_HEAD=head)
            for expected, verified, stage in (
                ("0" * 40, "true", "qualification_revision"),
                (head, "false", "qualification_revision"),
                (head, "true", "qualification_toolchain"),
            ):
                with self.subTest(stage=stage, signature=verified):
                    trial = run(["bash", runner, root / "result.json", head, expected],
                                env=dict(environment, TRIAL_SIGNATURE=verified),
                                capture_output=True, text=True)
                    self.assertNotEqual(trial.returncode, 0)
                    self.assertIn(f"Work qualification stopped: {stage}\n", trial.stderr)


class InstrumentationDexTest(unittest.TestCase):
    runner = b"Landroidx/test/runner/AndroidJUnitRunner;"
    probe = b"Lapp/secpal/WorkEndpointHardwareQualificationTest;"

    def test_requires_definitions_in_test_apk_and_excludes_them_from_work_apk(self):
        def fake_dexdump(_label, _tool, _annotations, dex):
            return CompletedProcess([], 0, dex.read_bytes(), b"")

        def declared(descriptor):
            return b"Class #0            -\n  Class descriptor  : '" + descriptor + b"'\n"

        with TemporaryDirectory() as directory, patch.object(qualify, "run", side_effect=fake_dexdump):
            work = Path(directory) / "work.apk"
            test = Path(directory) / "test.apk"
            with ZipFile(work, "w") as archive:
                archive.writestr("classes.dex", declared(b"Lapp/secpal/MainActivity;"))
            with ZipFile(test, "w") as archive:
                archive.writestr("classes.dex", declared(self.probe) + b"String reference: " + self.runner)
            with self.assertRaisesRegex(qualify.QualificationError, "^instrumentation_dex$"):
                qualify.verify_instrumentation_classes(Path(directory), work, test)
            with ZipFile(test, "a") as archive:
                archive.writestr("classes2.dex", b"".join(
                    declared(descriptor) for descriptor in sorted(qualify.INSTRUMENTATION_CLASSES - {self.probe})
                ))
            with self.assertRaisesRegex(qualify.QualificationError, "^instrumentation_dex_method$"):
                qualify.verify_instrumentation_classes(Path(directory), work, test)
            annotations = (b"Class #0 annotations:\n"
                           b"Annotations on method #18 'exchangeWithQualificationVerifier'\n"
                           b"  VISIBILITY_SYSTEM Ldalvik/annotation/Throws; value={ Ljava/lang/Exception; }\n"
                           b"  VISIBILITY_RUNTIME Lorg/junit/Test;\n")
            method = (b"      name          : 'exchangeWithQualificationVerifier'\n"
                      b"      type          : '()V'\n"
                      b"      access        : 0x0001 (PUBLIC)\n")
            with ZipFile(test, "w") as archive:
                archive.writestr("classes.dex", annotations + declared(self.probe) + method)
                archive.writestr("classes2.dex", b"".join(
                    declared(descriptor) for descriptor in sorted(qualify.INSTRUMENTATION_CLASSES - {self.probe})
                ))
            qualify.verify_instrumentation_classes(Path(directory), work, test)
            with ZipFile(work, "a") as archive:
                archive.writestr("classes2.dex", declared(self.runner))
            with self.assertRaisesRegex(qualify.QualificationError, "^instrumentation_dex_isolation$"):
                qualify.verify_instrumentation_classes(Path(directory), work, test)


class DeviceInventoryTest(unittest.TestCase):
    def setUp(self):
        self.device = object.__new__(qualify.Device)
        self.device.adb = Path("/fixture/adb")
        self.device.serial = "fixture"
        self.device.user = "10"

    def test_package_entries_accept_diagnostic_words_inside_names(self):
        output = b"package:android\r\npackage:com.vendor.errorreport\r\npackage:com.example.ExceptionReporter\r\n"
        with patch.object(qualify, "run", return_value=CompletedProcess([], 0, output, b"")):
            self.assertEqual(self.device.packages("10"), {
                "android", "com.vendor.errorreport", "com.example.ExceptionReporter",
            })

    def test_command_failures_and_malformed_output_are_distinct(self):
        for result, label in [
            (CompletedProcess([], 1, b"", b"adb: device offline"), "android_packages_command"),
            (CompletedProcess([], 0, b"Error: user does not exist\n", b""), "android_packages_command"),
            (CompletedProcess([], 0, b"package:android\n", b"Error: unavailable\n"), "android_packages_command"),
            (CompletedProcess([], 0, b"", b""), "android_packages_output"),
            (CompletedProcess([], 0, b"package:android\npackage:bad name\n", b""), "android_packages_output"),
            (CompletedProcess([], 0, b"package:android\ntruncated-record\n", b""), "android_packages_output"),
        ]:
            with self.subTest(label=label), patch.object(qualify, "run", return_value=result):
                with self.assertRaisesRegex(qualify.QualificationError, f"^{label}$"):
                    self.device.packages("10")

    def test_all_users_are_checked_and_package_names_are_exact(self):
        inventory = {
            "0": b"package:android\npackage:io.secpal.other\n",
            "10": b"package:android\npackage:com.vendor.errorreport\n",
            "12": b"package:android\n",
        }
        users = "Users:\r\n\tUserInfo{0:Owner:13} running\r\n\tUserInfo{10:Arbeit:30} running\r\n\tUserInfo{12:Test:10}\r\n"
        read_users = []

        def result(_label, _adb, _selection, _serial, *command, **_kwargs):
            if command == ("shell", "pm", "list", "users"):
                stdout = users.encode()
            elif command[:4] == ("shell", "pm", "list", "packages"):
                self.assertEqual(command[4:5], ("--user",))
                self.assertEqual(command[6:], ("-u",))
                read_users.append(command[5])
                stdout = inventory[command[5]]
            else:
                stdout = {
                    "ro.build.version.sdk": b"36\n", "ro.product.model": b"Test Device\n",
                    "ro.kernel.qemu": b"\n",
                }[command[-1]]
            return CompletedProcess([], 0, stdout, b"")

        with patch.object(qualify, "run", side_effect=result):
            self.assertEqual(self.device.preflight(), ("Test Device", 36))
            self.assertEqual(read_users, ["0", "10", "12"])
            for existing in (b"io.secpal", b"io.secpal.test"):
                inventory["12"] = b"package:android\npackage:" + existing + b"\n"
                with self.assertRaisesRegex(qualify.QualificationError, "^existing_work_package$"):
                    self.device.preflight()
            for incomplete in ("invalid user record", "UserInfo{12:Duplicate:10}"):
                users += f"\t{incomplete}\n"
                with self.assertRaisesRegex(qualify.QualificationError, "^android_users_output$"):
                    self.device.preflight()


class InstrumentationResultTest(unittest.TestCase):
    test_class = b"app.secpal.WorkEndpointHardwareQualificationTest"
    method = b"exchangeWithQualificationVerifier"
    selector = (b"INSTRUMENTATION_STATUS: class=" + test_class
                + b"\nINSTRUMENTATION_STATUS: numtests=1"
                + b"\nINSTRUMENTATION_STATUS: test=" + method + b"\n")
    started = selector + b"INSTRUMENTATION_STATUS_CODE: 1\n"
    passed = selector + b"INSTRUMENTATION_STATUS_CODE: 0\n"
    finished = b"INSTRUMENTATION_RESULT: stream=\nTime: 0.044\n\nOK (1 test)\n\nINSTRUMENTATION_CODE: -1\n"
    evidence = (b'INSTRUMENTATION_STATUS: secpalWorkQualificationResult={"version":1,"signature_der":"AB"}'
                b"\nINSTRUMENTATION_STATUS_CODE: 2\n")

    def setUp(self):
        self.device = object.__new__(qualify.Device)
        self.device.adb = Path("/fixture/adb")
        self.device.serial = "fixture"
        self.device.user = "10"

    def invoke(self, action, output, *, code=0, stderr=b""):
        with patch.object(qualify, "run", return_value=CompletedProcess([], code, output, stderr)) as run:
            result = self.device.instrument(action, "A" * 43, "B" * 42 + "A" if action == "prove" else None)
            self.assertIn(self.test_class.decode() + "#" + self.method.decode(), run.call_args.args)
            return result

    def test_exact_started_and_passed_method_admits_only_bound_evidence(self):
        self.assertIsNone(self.invoke("discard", (self.started + self.passed + self.finished).replace(b"\n", b"\r\n")))
        self.assertEqual(self.invoke("prove", self.started + self.evidence + self.passed + self.finished),
                         {"version": 1, "signature_der": "AB"})

    def test_terminal_status_and_stream_are_insufficient_without_test_completion(self):
        cases = [
            (b"INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0\n", "completion"),
            (self.finished, "test"),
            (self.started + self.finished, "test"),
            (self.started + self.passed.replace(self.method, b"wrongMethod") + self.finished, "test"),
            (self.started + self.passed.replace(b"CODE: 0", b"CODE: -4") + self.finished, "test"),
            (self.started + self.passed, "completion"),
            (self.started + self.evidence + self.passed + self.finished, "evidence"),
        ]
        for output, label in cases:
            with self.subTest(label=label), self.assertRaisesRegex(
                qualify.QualificationError, f"^instrumentation_discard_{label}$",
            ):
                self.invoke("discard", output)

    def test_failed_transport_and_malformed_or_ambiguous_evidence_stay_closed(self):
        with self.assertRaisesRegex(qualify.QualificationError, "^instrumentation_discard_command$"):
            self.invoke("discard", self.finished, code=1, stderr=b"adb: device offline")
        for evidence in (b"", self.evidence * 2, self.evidence.replace(b'{"version":1,"signature_der":"AB"}', b"{")):
            with self.subTest(evidence=evidence), self.assertRaisesRegex(
                qualify.QualificationError, "^instrumentation_prove_evidence$",
            ):
                self.invoke("prove", self.started + evidence + self.passed + self.finished)


class TrialCleanupTest(unittest.TestCase):
    def setUp(self):
        self.device = Mock(user="10")
        self.device.users.return_value = ["0", "10"]
        self.device.packages.side_effect = lambda user, **_kw: self.packages if user == "10" else set()
        self.device.call.side_effect = self.call
        self.packages = set()
        self.operations = []
        self.fail_install = None

    def call(self, operation, *args, **_kwargs):
        self.operations.append((operation, *args))
        if operation == "install":
            package = args[-1]
            self.packages.add(package)
            if package == self.fail_install:
                raise qualify.QualificationError("install_interrupted")
        elif operation == "uninstall":
            self.packages.remove(args[0])
        elif operation == "shell":
            self.assertEqual(args, ("am", "force-stop", "--user", "10", "io.secpal"))
        else:
            self.fail(operation)
        return b"Success\n"

    def trial(self):
        return qualify.installed_trial(self.device, *qualify.PACKAGES, "nonce")

    def test_interruption_after_launch_stops_discards_and_removes_both_packages(self):
        with self.assertRaisesRegex(qualify.QualificationError, "^interrupted$"), self.trial():
            qualify.interrupt_trial(signal.SIGTERM, None)
        self.device.instrument.assert_called_once_with("discard", "nonce")
        self.assertEqual(self.operations[-3:], [
            ("shell", "am", "force-stop", "--user", "10", "io.secpal"),
            ("uninstall", "io.secpal.test"), ("uninstall", "io.secpal"),
        ])
        self.assertFalse(self.packages)

    def test_initial_error_survives_discard_failure_and_uninstall_still_runs(self):
        self.device.instrument.side_effect = qualify.QualificationError("instrumentation_discard_completion")
        with self.assertRaisesRegex(
            qualify.QualificationError,
            r"^instrumentation_enroll_completion; device_cleanup_required \(instrumentation_discard_completion\)$",
        ), self.trial():
            raise qualify.QualificationError("instrumentation_enroll_completion")
        self.assertFalse(self.packages)

    def test_partial_install_is_removed_without_launching_discard(self):
        self.fail_install = "io.secpal.test"
        with self.assertRaisesRegex(qualify.QualificationError, "^install_interrupted$"), self.trial():
            self.fail("A failed install must prevent the trial")
        self.device.instrument.assert_not_called()
        self.assertFalse(self.packages)


class StatusFreshnessTest(unittest.TestCase):
    received = datetime(2026, 12, 1, 13, 30, tzinfo=timezone.utc)

    def headers(self, cache="public, max-age=86400", age="21600",
                date="Tue, 01 Dec 2026 07:30:00 GMT"):
        headers = Message()
        if cache is not None:
            headers["Cache-Control"] = cache
        if date is not None:
            headers["Date"] = date
        if age is not None:
            headers["Age"] = age
        headers["Last-Modified"] = "Tue, 24 Nov 2026 20:18:00 GMT"
        return headers

    def test_provider_fresh_cached_response_can_be_older_than_one_hour(self):
        receipt, deadline = qualify.status_freshness(self.headers(), self.received, 10, 12)
        self.assertEqual(receipt["age_at_receipt_seconds"], 21602)
        self.assertEqual(receipt["max_age_seconds"], 86400)
        self.assertEqual(deadline, 12 + 86400 - 21602)

    def test_expired_or_ambiguous_provider_metadata_is_rejected(self):
        cases = [
            self.headers(age="86400"),
            self.headers(cache="max-age=21600", age=None),
            self.headers(cache="max-age=21601"),
            self.headers(cache="max-age=86400, max-age=60"),
            self.headers(cache="max-age=86400, no-cache"),
            self.headers(cache="max-age=-1"),
            self.headers(cache=None),
            self.headers(date=None),
            self.headers(date="Tue, 01 Dec 2026 13:31:01 GMT"),
            self.headers(age="no"),
        ]
        duplicate = self.headers()
        duplicate["Age"] = "1"
        for headers in [*cases, duplicate]:
            with self.subTest(headers=list(headers.items())):
                with self.assertRaisesRegex(qualify.QualificationError, "^status_freshness$"):
                    qualify.status_freshness(headers, self.received, 10, 12)

    def test_exact_status_resource_and_body_are_required(self):
        body = b'{"entries":{"12ab":{"status":"REVOKED"},"23cd":{"status":"SUSPENDED"}}}'
        headers = self.headers()

        class Reply(BytesIO):
            status = 200

            def __init__(self, payload, url):
                super().__init__(payload)
                self.headers = headers
                self.url = url

            def geturl(self):
                return self.url

        with patch.object(qualify, "datetime", wraps=datetime) as clock:
            clock.now.return_value = self.received
            with patch.object(qualify, "urlopen", return_value=Reply(body, qualify.STATUS_URL)):
                denied, received, receipt, _ = qualify.revocations()
                self.assertEqual(denied, ["12ab", "23cd"])
                self.assertEqual(received, body)
                self.assertEqual(len(receipt["sha256"]), 64)
            for payload, url, label in [
                (body, "https://example.invalid/attestation/status", "status_origin"),
                (b'{"entries":{"ab":{"status":"UNKNOWN"}}}', qualify.STATUS_URL, "status_entry"),
                (b'{"entries":{},"entries":{}}', qualify.STATUS_URL, "duplicate_json_field"),
                (b'[]', qualify.STATUS_URL, "status_schema"),
            ]:
                with patch.object(qualify, "urlopen", return_value=Reply(payload, url)):
                    with self.assertRaisesRegex(qualify.QualificationError, f"^{label}$"):
                        qualify.revocations()


if __name__ == "__main__":
    unittest.main()
