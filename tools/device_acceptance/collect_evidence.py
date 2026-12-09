#!/usr/bin/env python3
"""Read-only, test-account-only adb evidence. Collection success is not case PASS."""
import argparse
import datetime as dt
import hashlib
import json
import pathlib
import re
import subprocess
import sys

PACKAGE = "com.lab.ringcollect"
PERMISSIONS = ("BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "POST_NOTIFICATIONS", "CAMERA")


def utc():
    return dt.datetime.now(dt.timezone.utc).isoformat()


class Collector:
    def __init__(self, directory, adb="adb", serial=None, timeout=15, runner=subprocess.run):
        self.directory = pathlib.Path(directory)
        self.adb, self.serial, self.timeout, self.runner = adb, serial, timeout, runner
        self.commands = []
        self.artifacts = []
        self.installed_build_identity = "not_verified"
        self.device_api = None

    def run(self, args, selected=True):
        command = [self.adb] + (["-s", self.serial] if selected else []) + args
        entry = {"arguments": (["-s", "[selected-device]"] if selected else []) + args,
                 "started_utc": utc(), "status": "pending"}
        self.commands.append(entry)
        try:
            result = self.runner(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                 timeout=self.timeout, check=False)
            entry.update(returncode=result.returncode, status="ok" if result.returncode == 0 else "failed")
            if result.returncode != 0:
                raise RuntimeError("adb command failed; raw stderr intentionally not retained")
            return result.stdout
        except subprocess.TimeoutExpired:
            entry["status"] = "timeout"
            raise RuntimeError("adb command timed out") from None
        except OSError:
            entry["status"] = "unavailable"
            raise RuntimeError("adb executable unavailable") from None
        finally:
            entry["finished_utc"] = utc()

    def select(self):
        output = self.run(["devices"], selected=False).decode("utf-8", "replace")
        devices = []
        for line in output.splitlines():
            match = re.fullmatch(r"([A-Za-z0-9_.:-]{1,128})\s+(device|offline|unauthorized)", line.strip())
            if match:
                devices.append(match.groups())
        if self.serial:
            matches = [state for serial, state in devices if serial == self.serial]
            if matches != ["device"]:
                raise RuntimeError("selected device missing, offline or unauthorized")
        else:
            if len(devices) != 1 or devices[0][1] != "device":
                raise RuntimeError("exactly one ready device required; use --serial to select explicitly")
            self.serial = devices[0][0]

    def write(self, name, data):
        if isinstance(data, dict):
            data = (json.dumps(data, ensure_ascii=False, indent=2) + "\n").encode()
        with (self.directory / name).open("xb") as stream:
            stream.write(data)
        self.artifacts.append({"file": name, "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()})

    def snapshot(self, capture=False, screenshot=False, apk_sha256=None):
        self.select()
        api = self.run(["shell", "getprop", "ro.build.version.sdk"]).decode("utf-8", "replace").strip()
        if not re.fullmatch(r"\d{1,3}", api):
            raise RuntimeError("device API unavailable")
        self.device_api = int(api)
        if self.device_api < 32:
            raise RuntimeError("unsupported device API; this standard app requires API 32 or newer")
        package = self.run(["shell", "dumpsys", "package", PACKAGE]).decode("utf-8", "replace")
        version = re.search(r"\bversionCode=(\d+)", package)
        if not version:
            raise RuntimeError("standard app package not installed or version unavailable")
        if apk_sha256:
            self.installed_build_identity = "failed"
            paths = self.run(["shell", "pm", "path", PACKAGE]).decode("utf-8", "replace").splitlines()
            if len(paths) != 1 or not paths[0].startswith("package:"):
                raise RuntimeError("APK identity requires exactly one installed base.apk; split/unknown packages unsupported")
            apk_path = paths[0][len("package:"):]
            if (len(apk_path) > 512 or not re.fullmatch(r"/(?:data/app|mnt/expand)/[A-Za-z0-9_./=+~-]+/base[.]apk", apk_path)
                    or any(part in (".", "..", "") for part in apk_path.split("/")[1:])):
                raise RuntimeError("unsafe or unrecognized installed APK path")
            raw_digest = self.run(["shell", "sha256sum", apk_path]).decode("utf-8", "replace").strip()
            digest = re.fullmatch(r"([A-Fa-f0-9]{64})[ \t]+[*]?" + re.escape(apk_path), raw_digest)
            if not digest:
                raise RuntimeError("installed APK digest unavailable or unrecognized")
            if digest.group(1).lower() != apk_sha256:
                raise RuntimeError("installed APK SHA256 does not match expected standard release")
            self.installed_build_identity = "verified_sha256"
        permissions = {}
        for permission in PERMISSIONS:
            matches = re.findall(r"android\.permission\." + permission + r":\s*granted=(true|false)\b", package)
            permissions[permission] = sorted(set(matches)) or ["unknown"]
        bluetooth = self.run(["shell", "dumpsys", "bluetooth_manager"]).decode("utf-8", "replace")
        states = re.findall(r"(?mi)^\s*(?:enabled|state)\s*[:=]\s*(true|false|ON|OFF|TURNING_ON|TURNING_OFF|\d+)\s*$", bluetooth)
        self.write("state.json", {"device_api": int(api), "package": PACKAGE,
                   "version_code": int(version.group(1)), "permissions": permissions,
                   "bluetooth_state_tokens": sorted(set(states)) or ["unknown"],
                   "device_serial_sha256": hashlib.sha256(self.serial.encode()).hexdigest()})
        if capture:
            pid_output = self.run(["shell", "pidof", PACKAGE]).decode("utf-8", "replace").strip()
            if not re.fullmatch(r"[1-9]\d*", pid_output):
                raise RuntimeError("exactly one running app PID required; manually open standard app then retry")
            # Never dump the entire buffer; only this process, at most 200 lines, then whitelist.
            logs = self.run(["logcat", "-d", "-t", "200", "--pid=" + pid_output, "-v", "brief"]).decode("utf-8", "replace")
            if self.run(["shell", "pidof", PACKAGE]).decode("utf-8", "replace").strip() != pid_output:
                raise RuntimeError("app PID changed during capture; manually verify recovery and use a new case ID")
            codes = ("TIMEOUT", "DISCONNECTED", "PERMISSION_DENIED", "BT_OFF", "BATCH_INCOMPLETE",
                     "OWNER_BOUNDARY_REQUIRED", "GATT_ERROR", "REJECTED", "Unsupported", "CONFIRMED")
            self.write("log_summary.json", {"pid": int(pid_output), "maximum_lines": 200,
                       "source": "app PID only", "raw_retained": False,
                       "event_counts": {code: len(re.findall(r"\b" + code + r"\b", logs)) for code in codes},
                       "limitation": "Counts are diagnostic hints, not protocol capability or case verdict."})
            if screenshot:
                png = self.run(["exec-out", "screencap", "-p"])
                if not png.startswith(b"\x89PNG\r\n\x1a\n"):
                    raise RuntimeError("screenshot did not return PNG")
                self.write("test_account_screen.png", png)


def main(argv=None, runner=subprocess.run):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=("prepare", "capture"))
    parser.add_argument("--output", required=True, type=pathlib.Path)
    parser.add_argument("--case", required=True, help="Unique case/checkpoint ID, e.g. DEV-001-allow")
    parser.add_argument("--serial")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--timeout", type=float, default=15)
    parser.add_argument("--test-account", action="store_true", help="Confirm only test account/synthetic or self-test data")
    parser.add_argument("--checkpoint", default="manual-pending", help="ASCII checkpoint ID only, not free text, identifiers or secrets")
    parser.add_argument("--apk-sha256", help="Expected signed standard APK SHA256; omitted means installed build is not verified")
    parser.add_argument("--screenshot", action="store_true", help="Explicit test-account screenshot; visually check before sharing")
    args = parser.parse_args(argv)
    if not args.test_account:
        parser.error("--test-account is required; never collect real participant evidence")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,79}", args.case):
        parser.error("--case must be a safe identifier of at most 80 characters")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,79}", args.checkpoint):
        parser.error("--checkpoint must be an ASCII short ID, not free text")
    if args.apk_sha256 and not re.fullmatch(r"[A-Fa-f0-9]{64}", args.apk_sha256):
        parser.error("--apk-sha256 must contain exactly 64 hexadecimal characters")
    if not 0 < args.timeout <= 120 or (args.screenshot and args.phase != "capture"):
        parser.error("timeout must be 0..120 seconds; screenshots require capture")
    if args.serial and not re.fullmatch(r"[A-Za-z0-9_.:-]{1,128}", args.serial):
        parser.error("invalid device serial")
    directory = args.output / args.case / args.phase
    try:
        directory.mkdir(parents=True, exist_ok=False)
    except FileExistsError:
        print("Evidence directory exists; use a new case ID. Nothing overwritten.", file=sys.stderr)
        return 2
    except OSError:
        print("Cannot create evidence directory; collection failed.", file=sys.stderr)
        return 2
    collector = Collector(directory, args.adb, args.serial, args.timeout, runner)
    manifest = {"schema": 1, "started_utc": utc(), "phase": args.phase, "case": args.case,
                "package": PACKAGE, "test_account_confirmed": True, "case_result": "pending",
                "manual_checkpoint": args.checkpoint, "collection_status": "pending",
                "expected_apk_sha256": args.apk_sha256.lower() if args.apk_sha256 else None,
                "limitations": ["No manual case verdict or firmware capability inferred.",
                                "No raw logcat, database, credentials or exports collected."]}
    result = 0
    try:
        collector.snapshot(args.phase == "capture", args.screenshot,
                           args.apk_sha256.lower() if args.apk_sha256 else None)
        manifest["collection_status"] = "collected"
    except RuntimeError as error:
        manifest.update(collection_status="failed", error=str(error))
        result = 1
    except OSError:
        manifest.update(collection_status="failed", error="Evidence file write/read failed; raw OS details omitted")
        result = 1
    finally:
        manifest.update(finished_utc=utc(), commands=collector.commands, artifacts=collector.artifacts,
                        installed_build_identity=collector.installed_build_identity,
                        device_api=collector.device_api,
                        device_support=("unknown" if collector.device_api is None else
                                        "unsupported" if collector.device_api < 32 else "api_compatible"))
        try:
            with (directory / "manifest.json").open("x", encoding="utf-8") as stream:
                json.dump(manifest, stream, ensure_ascii=False, indent=2)
                stream.write("\n")
        except OSError:
            print("Cannot write evidence manifest; collection failed. No existing evidence was overwritten.", file=sys.stderr)
            return 1
    print(str(directory / "manifest.json"))
    return result


if __name__ == "__main__":
    sys.exit(main())
