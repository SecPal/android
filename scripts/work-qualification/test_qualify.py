# SPDX-FileCopyrightText: 2026 SecPal Contributors
# SPDX-License-Identifier: AGPL-3.0-or-later

from datetime import datetime, timezone
from email.message import Message
from io import BytesIO
from pathlib import Path
from subprocess import CompletedProcess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import qualify


class InstrumentationDexTest(unittest.TestCase):
    runner = b"Landroidx/test/runner/AndroidJUnitRunner;"
    probe = b"Lapp/secpal/WorkEndpointHardwareQualificationTest;"

    def test_requires_definitions_in_test_apk_and_excludes_them_from_work_apk(self):
        def fake_dexdump(_label, _tool, dex):
            return CompletedProcess([], 0, dex.read_bytes(), b"")

        def declared(descriptor):
            return b"  Class descriptor  : '" + descriptor + b"'\n"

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
                archive.writestr("classes2.dex", declared(self.runner))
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
