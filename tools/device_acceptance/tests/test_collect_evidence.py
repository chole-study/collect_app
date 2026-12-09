import importlib.util
import json
import pathlib
import subprocess
import tempfile
import unittest
from unittest import mock

SOURCE = pathlib.Path(__file__).resolve().parents[1] / "collect_evidence.py"
SPEC = importlib.util.spec_from_file_location("collector", SOURCE)
collector = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(collector)


class FakeAdb:
    def __init__(self, devices="TEST-SERIAL\tdevice\n", fail=None, timeout=None,
                 api=33, paths="package:/data/app/~~abc/com.lab.ringcollect-x/base.apk\n", digest="a" * 64):
        self.devices, self.fail, self.timeout = devices, fail, timeout
        self.api, self.paths, self.digest = api, paths, digest
        self.calls = []

    def __call__(self, command, **kwargs):
        self.calls.append(command)
        args = command[1:]
        if args[:1] == ["-s"]:
            args = args[2:]
        text = " ".join(args)
        if self.timeout and self.timeout in text:
            raise subprocess.TimeoutExpired(command, 1, output=b"secret-payload")
        if self.fail and self.fail in text:
            return subprocess.CompletedProcess(command, 1, b"secret-data", b"upload_token=SECRET")
        if args == ["devices"]:
            result = ("List of devices attached\n" + self.devices).encode()
        elif "getprop" in args:
            result = str(self.api).encode()
        elif "path" in args:
            result = self.paths.encode()
        elif "sha256sum" in args:
            result = (self.digest + "  " + args[-1] + "\n").encode()
        elif "package" in args:
            result = b"versionCode=12 versionName=1.0\nandroid.permission.BLUETOOTH_SCAN: granted=true\nandroid.permission.CAMERA: granted=false\nparticipant=REAL-ID key=SECRET\n"
        elif "bluetooth_manager" in args:
            result = b"enabled: true\nstate: ON\naddress: AA:BB:CC:DD:EE:FF\nName: Private Phone\n"
        elif "pidof" in args:
            result = b"1234\n"
        elif args[0] == "logcat":
            result = b"TIMEOUT upload_token=SECRET participant=REAL-ID auth_id=HIDDEN AA:BB:CC:DD:EE:FF\nCONFIRMED\n"
        elif "screencap" in args:
            result = b"\x89PNG\r\n\x1a\nTEST"
        else:
            raise AssertionError("Unexpected command " + text)
        return subprocess.CompletedProcess(command, 0, result, b"")


class CollectorTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)

    def invoke(self, fake, phase="prepare", extra=()):
        return collector.main([phase, "--output", str(self.root), "--case", "DEV-001-allow",
                               "--test-account", *extra], runner=fake)

    def manifest(self, phase="prepare"):
        return json.loads((self.root / "DEV-001-allow" / phase / "manifest.json").read_text())

    def test_success_is_pending_and_hashed_without_raw_sensitive_data(self):
        fake = FakeAdb()
        self.assertEqual(0, self.invoke(fake, "capture"))
        manifest = self.manifest("capture")
        self.assertEqual("pending", manifest["case_result"])
        self.assertEqual("collected", manifest["collection_status"])
        self.assertEqual(2, len(manifest["artifacts"]))
        for artifact in manifest["artifacts"]:
            data = (self.root / "DEV-001-allow/capture" / artifact["file"]).read_bytes()
            self.assertEqual(collector.hashlib.sha256(data).hexdigest(), artifact["sha256"])
        all_text = "".join(p.read_text() for p in self.root.rglob("*.json"))
        for sensitive in ("TEST-SERIAL", "REAL-ID", "SECRET", "HIDDEN", "AA:BB:CC", "Private Phone"):
            self.assertNotIn(sensitive, all_text)
        log_call = next(c for c in fake.calls if "logcat" in c)
        self.assertIn("--pid=1234", log_call)
        self.assertIn("200", log_call)
        self.assertFalse(any("screencap" in c for c in fake.calls))

    def test_no_device_fails_and_records_pending_not_pass(self):
        self.assertEqual(1, self.invoke(FakeAdb(devices="")))
        self.assertEqual("failed", self.manifest()["collection_status"])
        self.assertEqual("pending", self.manifest()["case_result"])

    def test_multiple_devices_require_serial_even_if_only_one_ready(self):
        fake = FakeAdb(devices="ONE\tdevice\nTWO\toffline\n")
        self.assertEqual(1, self.invoke(fake))
        self.assertEqual(1, len(fake.calls))

    def test_explicit_serial_selects_from_multiple_devices(self):
        fake = FakeAdb(devices="ONE\tdevice\nTWO\tdevice\n")
        self.assertEqual(0, self.invoke(fake, extra=["--serial", "TWO"]))
        self.assertTrue(all(c[1:3] == ["-s", "TWO"] for c in fake.calls[1:]))

    def test_selected_offline_device_fails(self):
        self.assertEqual(1, self.invoke(FakeAdb(devices="ONE\toffline\n"), extra=["--serial", "ONE"]))

    def test_disconnect_mid_capture_records_command_failure_without_stderr(self):
        self.assertEqual(1, self.invoke(FakeAdb(fail="logcat"), "capture"))
        manifest = self.manifest("capture")
        self.assertEqual("failed", manifest["commands"][-1]["status"])
        self.assertNotIn("SECRET", json.dumps(manifest))

    def test_timeout_is_nonzero_and_partial_manifest_survives(self):
        self.assertEqual(1, self.invoke(FakeAdb(timeout="bluetooth_manager")))
        self.assertEqual("timeout", self.manifest()["commands"][-1]["status"])

    def test_missing_adb_is_nonzero(self):
        def missing(*args, **kwargs):
            raise FileNotFoundError()
        self.assertEqual(1, self.invoke(missing))
        self.assertEqual("unavailable", self.manifest()["commands"][0]["status"])

    def test_existing_evidence_is_not_overwritten_or_requeried(self):
        self.assertEqual(0, self.invoke(FakeAdb()))
        path = self.root / "DEV-001-allow/prepare/manifest.json"
        before = path.read_bytes()
        fake = FakeAdb()
        self.assertEqual(2, self.invoke(fake))
        self.assertEqual([], fake.calls)
        self.assertEqual(before, path.read_bytes())

    def test_screenshot_requires_explicit_option(self):
        fake = FakeAdb()
        self.assertEqual(0, self.invoke(fake, "capture", ["--screenshot"]))
        self.assertEqual(1, sum("screencap" in c for c in fake.calls))
        self.assertTrue((self.root / "DEV-001-allow/capture/test_account_screen.png").exists())

    def test_test_account_confirmation_required_before_any_adb(self):
        fake = FakeAdb()
        with self.assertRaises(SystemExit):
            collector.main(["prepare", "--output", str(self.root), "--case", "DEV-001"], runner=fake)
        self.assertEqual([], fake.calls)

    def test_pid_missing_or_multiple_never_dumps_global_logcat(self):
        fake = FakeAdb()
        def no_pid(command, **kwargs):
            if "pidof" in command:
                return subprocess.CompletedProcess(command, 0, b"123 456", b"")
            return fake(command, **kwargs)
        self.assertEqual(1, self.invoke(no_pid, "capture"))
        self.assertFalse(any("logcat" in c for c in fake.calls))

    def test_pid_change_during_capture_is_not_success(self):
        fake = FakeAdb()
        pid_calls = []
        def restarted(command, **kwargs):
            if "pidof" in command:
                pid_calls.append(1)
                return subprocess.CompletedProcess(command, 0, b"1234" if len(pid_calls) == 1 else b"5678", b"")
            return fake(command, **kwargs)
        self.assertEqual(1, self.invoke(restarted, "capture"))
        self.assertEqual("failed", self.manifest("capture")["collection_status"])
        self.assertIn("PID changed", self.manifest("capture")["error"])

    def test_no_destructive_commands(self):
        fake = FakeAdb()
        self.assertEqual(0, self.invoke(fake, "capture"))
        flattened = " ".join(" ".join(c) for c in fake.calls)
        for forbidden in ("bugreport", "pull", "install", "force-stop", "reboot", "logcat -c", "settings put", "pm clear"):
            self.assertNotIn(forbidden, flattened)

    def test_checkpoint_free_text_rejected_before_collecting_or_writing(self):
        fake = FakeAdb()
        with self.assertRaises(SystemExit):
            self.invoke(fake, extra=["--checkpoint", "upload_token=PRIVATE participant name"])
        self.assertEqual([], fake.calls)
        self.assertEqual([], list(self.root.rglob("manifest.json")))

    def test_omitted_hash_explicitly_does_not_verify_installed_build(self):
        self.assertEqual(0, self.invoke(FakeAdb()))
        self.assertEqual("not_verified", self.manifest()["installed_build_identity"])

    def test_verified_installed_base_apk_uses_read_only_device_sha256sum(self):
        fake = FakeAdb(paths="package:/data/app/~~abc==/com.lab.ringcollect-x==/base.apk\n")
        self.assertEqual(0, self.invoke(fake, extra=["--apk-sha256", "A" * 64]))
        self.assertEqual("verified_sha256", self.manifest()["installed_build_identity"])
        self.assertTrue(any("sha256sum" in c for c in fake.calls))
        self.assertFalse(any("pull" in c for c in fake.calls))

    def test_wrong_apk_hash_fails_even_when_version_code_matches(self):
        fake = FakeAdb(paths="package:/data/app/abc/app/base.apk\n", digest="b" * 64)
        self.assertEqual(1, self.invoke(fake, extra=["--apk-sha256", "a" * 64]))
        self.assertEqual("failed", self.manifest()["installed_build_identity"])

    def test_split_and_shell_injection_paths_fail_without_sha_command(self):
        for paths in ("package:/data/app/abc/app/base.apk\npackage:/data/app/abc/app/split.apk\n",
                      "package:/data/app/abc/app/base.apk;reboot\n",
                      "package:/data/app/../private/base.apk\n",
                      "package:relative/base.apk\n"):
            with self.subTest(paths=paths), tempfile.TemporaryDirectory() as tmp:
                original = self.root
                self.root = pathlib.Path(tmp)
                try:
                    fake = FakeAdb(paths=paths)
                    self.assertEqual(1, self.invoke(fake, extra=["--apk-sha256", "a" * 64]))
                    self.assertFalse(any("sha256sum" in c for c in fake.calls))
                finally:
                    self.root = original

    def test_api_below_32_is_unsupported_not_prepared(self):
        self.assertEqual(1, self.invoke(FakeAdb(api=31)))
        self.assertEqual("unsupported", self.manifest()["device_support"])

    def test_artifact_write_failure_records_safe_failure_manifest(self):
        original = pathlib.Path.open
        def failing(path, *args, **kwargs):
            if path.name == "state.json":
                raise OSError("SECRET disk error")
            return original(path, *args, **kwargs)
        with mock.patch.object(pathlib.Path, "open", failing):
            self.assertEqual(1, self.invoke(FakeAdb()))
        self.assertEqual("failed", self.manifest()["collection_status"])
        self.assertNotIn("SECRET", self.manifest()["error"])

    def test_manifest_write_failure_is_nonzero_without_traceback(self):
        original = pathlib.Path.open
        def failing(path, *args, **kwargs):
            if path.name == "manifest.json":
                raise OSError("SECRET disk error")
            return original(path, *args, **kwargs)
        with mock.patch.object(pathlib.Path, "open", failing):
            self.assertEqual(1, self.invoke(FakeAdb()))


if __name__ == "__main__":
    unittest.main()
