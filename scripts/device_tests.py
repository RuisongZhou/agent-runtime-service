#!/usr/bin/env python3
"""Builds, installs and runs the device tests, and writes a report.

Uses `adb` from PATH with the usual ANDROID_SERIAL and ANDROID_ADB_SERVER_PORT variables. The device
needs no root. All fixture packages and the data of the Runtime on it are removed.
"""

import argparse
import json
import os
import pathlib
import re
import subprocess
import sys
import tempfile
import time
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
FIXTURES = ["alpha", "alphaNext", "beta", "raw", "duplicate", "broken", "futureSpi", "untrusted", "exposed", "liar"]
RUNTIME = "com.kylinos.ai.capability"
TEST_APP = "com.kylinos.ai.capability.devicetests.test"
RUNNER = f"{TEST_APP}/androidx.test.runner.AndroidJUnitRunner"
REMOTE = "/data/local/tmp/ars"
# Package prefixes the Runtime APK may contain: itself, the contract and general-purpose libraries.
ALLOWED_CLASSES = ("com.kylinos.ai.capability.", "kotlin.", "kotlinx.serialization.", "org.intellij.lang.annotations.", "org.jetbrains.annotations.")


def run(*command, check=True, **options):
    result = subprocess.run([str(c) for c in command], text=True, capture_output=True, **options)
    if check and result.returncode != 0:
        sys.exit(f"{' '.join(map(str, command))} failed:\n{result.stdout[-3000:]}{result.stderr[-3000:]}")
    return result.stdout


def adb(*arguments, check=True, **options):
    return run("adb", *arguments, check=check, **options)


def build_tools():
    sdk = pathlib.Path(os.environ["ANDROID_HOME"])
    return max((sdk / "build-tools").iterdir(), key=lambda p: [int(n) for n in re.findall(r"\d+", p.name)])


def output(module):
    root = os.environ.get("ORG_GRADLE_PROJECT_buildRoot")
    return (pathlib.Path(root) / module if root else ROOT / module / "build") / "outputs/apk"


def check_runtime_apk(apk):
    """Design §20.2, item 1: what the APK really contains and how it looks for Services."""
    tools = build_tools()
    with tempfile.TemporaryDirectory() as directory:
        run("unzip", "-q", apk, "classes*.dex", "-d", directory)
        dump = "".join(run(tools / "dexdump", dex) for dex in pathlib.Path(directory).glob("*.dex"))
    classes = {name.replace("/", ".") for name in re.findall(r"Class descriptor\s*: 'L([^;]+);'", dump)}
    foreign = sorted(c for c in classes if not c.startswith(ALLOWED_CLASSES))
    sdks = sorted(c for c in classes if c.startswith(("com.kylinos.ai.capability.service.", "com.kylinos.ai.capability.client.")))
    interfaces = sorted(c for c in classes if re.search(r"\.I[A-Z]\w+$", c) and c.startswith(RUNTIME + "."))
    manifest = run(tools / "aapt2", "dump", "xmltree", "--file", "AndroidManifest.xml", apk)
    queries = manifest.split("E: queries", 1)[1].split("E: application", 1)[0]
    problems = []
    if foreign or sdks:
        problems.append(f"unexpected classes: {(foreign + sdks)[:5]}")
    if "com.kylinos.ai.capability.action.CAPABILITY_SERVICE" not in queries or "E: package" in queries:
        problems.append("the manifest must query Services by action only")
    return {
        "test": "ApkCheck.s20_2_1_theRuntimeApkContainsOnlyTheContract",
        "status": "failed" if problems else "passed",
        "detail": "; ".join(problems) or f"{len(classes)} classes, interfaces: {', '.join(i.rsplit('.', 1)[1] for i in interfaces)}",
    }


def sign_with_other_key(apk, directory):
    """The untrusted fixture gets a key that exists only for this run."""
    key = directory / "untrusted.jks"
    keytool = pathlib.Path(os.environ["JAVA_HOME"]) / "bin/keytool" if "JAVA_HOME" in os.environ else "keytool"
    run(keytool, "-genkeypair", "-keystore", key, "-storepass", "untrusted", "-keypass", "untrusted", "-alias", "untrusted",
        "-keyalg", "EC", "-validity", "1", "-dname", "CN=Untrusted")
    signed = directory / "untrusted.apk"
    run(build_tools() / "apksigner", "sign", "--ks", key, "--ks-pass", "pass:untrusted", "--out", signed, apk)
    return signed


def install():
    runtime = output("runtime-service") / "debug/runtime-service-debug.apk"
    # Debug builds also contain stubs of newer platform classes, the release build is what ships.
    report = [check_runtime_apk(output("runtime-service") / "release/runtime-service-release-unsigned.apk")]
    # The Runtime defines the permissions, so it goes first.
    adb("install", "-r", "-d", runtime)
    tests = output("testing/device-tests") / "androidTest/debug/device-tests-debug-androidTest.apk"
    adb("install", "-r", "-d", tests)
    with zipfile.ZipFile(tests) as apk:
        if "lib/arm64-v8a/libavf_payload.so" in apk.namelist():
            for permission in ("MANAGE_VIRTUAL_MACHINE", "USE_CUSTOM_VIRTUAL_MACHINE"):
                adb("shell", "pm", "grant", TEST_APP, f"android.permission.{permission}", check=False)
    adb("shell", f"rm -rf {REMOTE} && mkdir -p {REMOTE}")
    adb("push", runtime, f"{REMOTE}/runtime.apk")
    with tempfile.TemporaryDirectory() as directory:
        for name in FIXTURES:
            apk = output("testing/fixture-service") / name / "debug" / f"fixture-service-{name}-debug.apk"
            if name == "untrusted":
                apk = sign_with_other_key(apk, pathlib.Path(directory))
            adb("push", apk, f"{REMOTE}/{name}.apk")
    return report


def instrument(*arguments):
    """Runs the instrumentation in raw mode and returns one entry per test."""
    process = subprocess.Popen(["adb", "shell", "am", "instrument", "-w", "-r", *arguments, RUNNER], text=True, stdout=subprocess.PIPE)
    results, values, key, started = [], {}, None, time.monotonic()
    for line in process.stdout:
        line = line.rstrip("\n")
        if match := re.match(r"INSTRUMENTATION_STATUS: (\w+)=(.*)", line):
            key = match[1]
            values[key] = match[2]
        elif match := re.match(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", line):
            code = int(match[1])
            if code == 1:
                started = time.monotonic()
            else:
                stack = values.get("stack", "")
                # Everything before the first frame belongs to the message.
                message = re.split(r"\n\s+at ", stack)[0]
                results.append({
                    "test": f"{values['class'].rsplit('.', 1)[1]}.{values['test']}",
                    "status": {0: "passed", -3: "skipped", -4: "skipped"}.get(code, "failed"),
                    "seconds": round(time.monotonic() - started, 1),
                    **({"detail": message.replace("org.junit.AssumptionViolatedException: ", "")} if message else {}),
                    **({"stack": stack} if code not in (0, -3, -4) else {}),
                })
                print_result(results[-1])
            values, key = {}, None
        elif line.startswith("INSTRUMENTATION_"):
            key = None
            if "shortMsg" in line or "Process crashed" in line:
                results.append({"test": "instrumentation", "status": "failed", "detail": line})
                print_result(results[-1])
        elif key:
            values[key] += "\n" + line
    process.wait()
    return results


def print_result(entry):
    print(f"{entry['status']:8} {entry['test']}" + (f"\n         {entry['detail']}" if entry.get("detail") else ""), flush=True)


def reboot():
    def boot_status():
        try:
            return adb("shell", "cat /proc/sys/kernel/random/boot_id; getprop sys.boot_completed",
                       check=False, timeout=5).split()
        except subprocess.TimeoutExpired:
            return []

    before = boot_status()
    if not before:
        raise RuntimeError("could not read the device boot ID before reboot")
    try:
        adb("reboot", timeout=10)
    except (SystemExit, subprocess.TimeoutExpired) as error:
        raise RuntimeError(f"could not request the reboot: {error}") from error

    serial = os.environ.get("ANDROID_SERIAL", "")
    tcp_device = re.fullmatch(r"(?:\[[^\]]+\]|[^:\s]+):[0-9]+", serial)
    deadline = time.monotonic() + 240
    while time.monotonic() < deadline:
        status = boot_status()
        if len(status) == 2 and status[0] != before[0] and status[1] == "1":
            # The package manager answers before the user is unlocked.
            time.sleep(10)
            return
        if not status and tcp_device:
            try:
                adb("disconnect", serial, check=False, timeout=5)
                adb("connect", serial, check=False, timeout=5)
            except subprocess.TimeoutExpired:
                pass
        time.sleep(2)
    raise RuntimeError(f"no completed reboot observed on {serial or 'the selected device'} within 240 seconds")


def device_info():
    names = ["ro.build.fingerprint", "ro.build.version.sdk", "ro.product.cpu.abi"]
    info = {name: adb("shell", "getprop", name).strip() for name in names}
    info["kernel"] = adb("shell", "uname", "-r").strip()
    info["selinux"] = adb("shell", "getenforce").strip()
    return info


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--no-build", action="store_true")
    parser.add_argument("--filter", help="class or class#method within the test package, for example HoldsTest")
    parser.add_argument("--reboot", action="store_true", help="also run the reboot test, which restarts the device")
    parser.add_argument("--measure", action="store_true", help="run the performance measurements instead of the tests")
    parser.add_argument("--report", type=pathlib.Path)
    options = parser.parse_args()
    options.report = options.report or ROOT / ("out/device-performance.json" if options.measure else "out/device-tests.json")

    if not options.no_build:
        run(ROOT / "gradlew", "-q", ":runtime-service:assemble", ":testing:fixture-service:assembleDebug",
            ":testing:device-tests:assembleDebugAndroidTest", cwd=ROOT)
    device = device_info()
    report = install()
    print_result(report[0])
    package = "com.kylinos.ai.capability.devicetests"
    measurements = None
    if options.measure:
        report += instrument("-e", "class", f"{package}.PerformanceTest")
        measurements = json.loads(adb("shell", "run-as", TEST_APP, "cat", "files/performance.json", check=False) or "{}")
    elif options.filter:
        report += instrument("-e", "class", f"{package}.{options.filter}")
    else:
        report += instrument("-e", "notClass", f"{package}.RebootTest,{package}.PerformanceTest")
    if options.reboot:
        phase_one = instrument("-e", "class", f"{package}.RebootTest#phase1_leaveAHoldBehind")
        report += phase_one
        try:
            if not any(entry["test"] == "RebootTest.phase1_leaveAHoldBehind" and entry["status"] == "passed" for entry in phase_one):
                raise RuntimeError("phase 1 did not leave a hold to check after reboot")
            reboot()
        except RuntimeError as error:
            report.append({"test": "RebootTest.phase2_theRebootClearedIt", "status": "failed", "detail": str(error)})
            print_result(report[-1])
        else:
            report += instrument("-e", "class", f"{package}.RebootTest#phase2_theRebootClearedIt")

    commit = run("git", "rev-parse", "HEAD", cwd=ROOT).strip()
    changed = bool(run("git", "status", "--porcelain", "--untracked-files=no", cwd=ROOT).strip())
    options.report.parent.mkdir(parents=True, exist_ok=True)
    options.report.write_text(json.dumps({"device": device, "commit": commit, "uncommittedChanges": changed, "results": report,
                                          **({"measurements": measurements} if measurements is not None else {})}, indent=2, ensure_ascii=False))
    counts = {status: sum(r["status"] == status for r in report) for status in ("passed", "failed", "skipped")}
    print(f"{counts}, report: {options.report}")
    sys.exit(1 if counts["failed"] else 0)


if __name__ == "__main__":
    main()
