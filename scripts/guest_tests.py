#!/usr/bin/env python3
"""Runs the guest scenarios end to end: CLI or MCP, Guest Bridge, transport, RuntimeService, Service.

The same scenarios run over several transports:

  unix      Bridge on the Android side, local socket. Checks Bridge and protocol only.
  loopback  Bridge on the Android side, vsock loopback. Same kernel, still no virtual machine.
  vm        Bridge in a Linux virtual machine with its own kernel, virtio-vsock to the Android host.
            QEMU emulates the CPU in software, because the emulator offers no KVM. This is not AVF.
  avf       Bridge in a Linux virtual machine that an app already runs with AVF, see CONTRIBUTING.md.
            Only runs when it is asked for, with the CID of the machine.

Needs a device with `adb root`, the fixtures of device_tests.py in /data/local/tmp/ars and, for vm,
network access on the device for the first run. Large downloads stay on the device.
"""

import argparse
import json
import os
import pathlib
import queue
import subprocess
import sys
import threading
import time
import traceback

ROOT = pathlib.Path(__file__).resolve().parent.parent
TARGET = "aarch64-unknown-linux-musl"
BINARIES = ["guest-bridge", "runtime-cli", "runtime-mcp", "guest-testkit", "host-gateway"]
ALPINE = "/data/local/ars-alpine"
WORK = f"{ALPINE}/ars"
BIN = f"{WORK}/bin"
RUNTIME = "com.kylinos.ai.capability"
CID = 42
PORT, COMMAND_PORT = 7100, 7200
LOCAL = "/data/local/tmp/ars-bridge.sock"


def host(*command, check=True):
    result = subprocess.run([str(c) for c in command], text=True, capture_output=True)
    if check and result.returncode:
        raise RuntimeError(f"{command}: {result.stdout}{result.stderr}")
    return result.stdout.strip()


def shell(command, check=True):
    return host("adb", "shell", command, check=check)


def quote(word):
    return "'" + word.replace("'", "'\\''") + "'"


def eventually(what, condition, seconds=20):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if result := condition():
            return result
        time.sleep(0.1)
    raise AssertionError(f"timed out waiting until {what}")


def expect(actual, expected, what=""):
    if actual != expected:
        raise AssertionError(f"{what}: expected {expected!r}, got {actual!r}")


class Guest:
    """One way to run guest programs, with the Bridge between them and the host."""

    def __init__(self, transport, cid=CID):
        self.transport = transport
        self.machine = transport in ("vm", "avf")
        self.cid = cid
        self.identity = {"unix": "guest:local-test", "loopback": "guest:cid-1", "vm": f"guest:cid-{cid}", "avf": f"guest:cid-{cid}"}[transport]
        self.endpoint = f"unix:{LOCAL}" if not self.machine else "unix:/run/agent-runtime/bridge.sock"

    def start_gateway(self):
        listen = f"tcp:127.0.0.1:{PORT} --guest local-test" if self.transport == "unix" else f"vsock:any:{PORT}"
        shell(f"nohup {BIN}/host-gateway --listen {listen} >{WORK}/gateway.log 2>&1 &")

    def stop_gateway(self):
        shell("pkill -9 host-gateway", check=False)

    def start(self):
        self.stop()
        shell(f"am start-foreground-service -n {RUNTIME}/.android.RuntimeService")
        self.start_gateway()
        if self.transport == "vm":
            # The Download directory of the first user. It is only mounted while it is needed, so that deleting the
            # directory of these tests cannot delete it as well.
            shell(f"mkdir -p {WORK}/shared && mount -o bind /data/media/0/Download {WORK}/shared")
            # The sandbox and the file handles of virtiofsd need more than the chroot has.
            shell(f"PATH=/usr/bin:/bin chroot {ALPINE} /usr/bin/virtiofsd --socket-path=/ars/shared.sock --shared-dir=/ars/shared "
                  f"--sandbox=none --inode-file-handles=never </dev/null >{WORK}/shared.log 2>&1 &")
            eventually("the directory can be shared", lambda: shell(f"ls {WORK}/shared.sock", check=False).startswith("/"))
            shell(f"PATH=/usr/bin:/bin chroot {ALPINE} /usr/bin/qemu-system-aarch64 -M virt -cpu cortex-a72 -accel tcg,thread=multi "
                  f"-object memory-backend-memfd,id=memory,size=256M,share=on -numa node,memdev=memory "
                  f"-chardev socket,id=shared,path=/ars/shared.sock -device vhost-user-fs-pci,chardev=shared,tag=Download "
                  f"-smp 2 -m 256 -nographic -no-reboot -kernel /boot/vmlinuz-virt -initrd /ars/guest.cpio.gz "
                  f"-append 'console=ttyAMA0 quiet panic=1' -device vhost-vsock-pci,guest-cid={CID} </dev/null >{WORK}/vm.log 2>&1 &")
        elif not self.machine:
            connect = f"tcp:127.0.0.1:{PORT}" if self.transport == "unix" else f"vsock:1:{PORT}"
            shell(f"nohup {BIN}/guest-bridge --connect {connect} --listen unix:{LOCAL} >{WORK}/bridge.log 2>&1 &")
        eventually("the Bridge serves clients", lambda: self.cli("info")[0] == 0, 60)

    def stop(self):
        shell(f"pkill -9 guest-bridge; pkill -9 qemu-system; pkill -9 host-gateway; pkill -9 virtiofsd; rm -f {WORK}/shared.sock; "
              f"while umount {WORK}/shared 2>/dev/null; do :; done", check=False)

    def command(self, *words):
        """The adb command line that runs a program inside the guest."""
        program = " ".join(quote(w) for w in words)
        if self.machine:
            return ["adb", "shell", f"{BIN}/guest-testkit run vsock:{self.cid}:{COMMAND_PORT} {program}"]
        return ["adb", "shell", f"RUNTIME_ENDPOINT={self.endpoint} {BIN}/{program}"]

    def digest(self, path):
        """What the Agent finds under a path that it was given."""
        words = ["sha256sum", path]
        if self.machine:
            return host("adb", "shell", f"{BIN}/guest-testkit run vsock:{self.cid}:{COMMAND_PORT} {' '.join(map(quote, words))}", check=False).split(" ")[0]
        return shell(" ".join(map(quote, words)), check=False).split(" ")[0]

    def cli(self, *arguments):
        """Returns the exit code and the printed JSON objects."""
        result = subprocess.run(self.command("runtime-cli", *arguments), text=True, capture_output=True)
        return result.returncode, [json.loads(line) for line in result.stdout.splitlines() if line.startswith("{")]

    def call(self, service, capability, arguments=None, *options, version="1.0"):
        code, lines = self.cli("call", f"fixture.{service}", capability, version, json.dumps(arguments or {}, ensure_ascii=False), *options)
        if not lines:
            raise AssertionError(f"no answer, exit code {code}")
        return code, lines[0]

    def background(self, *arguments):
        return subprocess.Popen(self.command("runtime-cli", *arguments), text=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)

    def bench(self, kind, *arguments):
        result = subprocess.run(self.command("guest-testkit", kind, self.endpoint, *map(str, arguments)), text=True, capture_output=True)
        return json.loads(result.stdout)


class Mcp:
    """Minimal MCP client over the stdio of the adapter."""

    def __init__(self, guest, *options):
        self.process = subprocess.Popen(guest.command("runtime-mcp", *options), text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE, bufsize=1)
        self.answers, self.notices, self.next = {}, queue.Queue(), 0
        threading.Thread(target=self._read, daemon=True).start()
        self.request("initialize", {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "test", "version": "1"}})
        self.notify("notifications/initialized", {})

    def _read(self):
        for line in self.process.stdout:
            message = json.loads(line)
            if "id" in message:
                self.answers[message["id"]] = message
            else:
                self.notices.put(message)

    def _send(self, message):
        self.process.stdin.write(json.dumps({"jsonrpc": "2.0", **message}) + "\n")
        self.process.stdin.flush()

    def notify(self, method, params):
        self._send({"method": method, "params": params})

    def begin(self, method, params):
        self.next += 1
        self._send({"id": self.next, "method": method, "params": params})
        return self.next

    def result(self, number, seconds=30):
        message = eventually(f"MCP request {number} is answered", lambda: self.answers.get(number), seconds)
        if "error" in message:
            raise AssertionError(message["error"])
        return message["result"]

    def request(self, method, params, seconds=30):
        return self.result(self.begin(method, params), seconds)

    def tools(self):
        return {tool["name"]: tool for tool in self.request("tools/list", {})["tools"]}

    def notice(self, method, seconds=20):
        while True:
            message = self.notices.get(timeout=seconds)
            if message["method"] == method:
                return message.get("params")

    def close(self):
        self.process.stdin.close()
        self.process.wait(10)


def install(name):
    if "Success" not in shell(f"pm install -r -d /data/local/tmp/ars/{name}.apk"):
        raise RuntimeError(f"cannot install {name}")


def runtime_dump():
    return shell(f"dumpsys activity service {RUNTIME}/.android.RuntimeService", check=False)


def invocations(fixture):
    output = shell(f"content call --uri content://com.example.fixture.{fixture}.control --method stats")
    return int(output.split("invocations=")[1].split(",")[0].split("}")[0])


# Scenarios. Each starts with a connected Bridge and the fixtures alpha and beta.

def discover_and_call(guest):
    """The guest finds and calls the same capabilities, and the host decides who the caller is."""
    code, lines = guest.cli("discover")
    expect(code, 0)
    expect([s["serviceId"] for s in lines[0]["result"]["services"]], ["fixture.alpha", "fixture.beta"])
    code, answer = guest.call("alpha", "echo", {"text": "你好"}, "--session", "agent-1", "--project", "p1")
    data = answer["result"]["data"]
    expect((code, data["callerId"], data["sessionId"], data["projectId"], data["input"]["text"]), (0, guest.identity, "agent-1", "p1", "你好"))


def stable_receipts(guest):
    """Refusals and failures keep their code and impact on the way to the guest."""
    for arguments, expected in [
        (("nobody", "echo"), (1, "error", "CAPABILITY_UNAVAILABLE", "not_started")),
        (("alpha", "size", {"bytes": -1}), (1, "error", "INVALID_REQUEST", "not_started")),
        (("alpha", "session.act"), (1, "error", "INVALID_REQUEST", "not_started")),
        (("alpha", "fail", {"execution": "partial"}), (1, "error", "FIXTURE_FAILED", "partial")),
        (("alpha", "fail"), (1, "error", "FIXTURE_FAILED", None)),
        (("alpha", "work", {"millis": 5000}, "--timeout", "300"), (3, "unknown", "DEADLINE_EXCEEDED", None)),
    ]:
        code, answer = guest.call(*arguments)
        expect((code, answer["status"], answer["error"]["code"], answer["error"].get("execution")), expected, arguments)
    code, answer = guest.call("alpha", "size", {"bytes": 200000})
    expect(len(answer["result"]["data"]["text"]), 200000, "large result")


def events_in_order(guest):
    """Events cross the transport without gaps and the end is announced."""
    code, lines = guest.cli("call", "fixture.alpha", "watch", "1.0", '{"count":200,"intervalMillis":10}', "--events", "1000")
    expect([line["sequence"] for line in lines if "sequence" in line], list(range(1, 201)))
    expect(lines[-1]["subscriptionClosed"]["reason"], "COMPLETED")


def exclusive_between_agents(guest):
    """Two Agents in one guest are two holders."""
    code, opened = guest.call("alpha", "session.open", {}, "--session", "A")
    expect(code, 0)
    code, refused = guest.call("beta", "session.act", {}, "--session", "B")
    expect((refused["error"]["code"], refused["error"]["execution"]), ("RESOURCE_BUSY", "not_started"))
    expect(guest.call("alpha", "session.close", {"id": opened["sessionRef"]["id"]}, "--session", "A")[0], 0)
    eventually("B gets the resource", lambda: guest.call("beta", "session.act", {}, "--session", "B")[0] == 0)


def lost_receipt(guest):
    """A job whose receipt was lost is found again with its key."""
    arguments = {"millis": 60000, "loseReceipt": True}
    code, lost = guest.call("alpha", "job.start", arguments, "--key", "guest-key")
    expect((code, lost["error"]["code"]), (3, "SERVICE_DISCONNECTED"))
    jobs = [guest.call("alpha", "job.start", arguments, "--key", "guest-key")[1]["jobRef"]["jobId"] for _ in range(2)]
    expect(jobs[0], jobs[1])
    expect(guest.call("alpha", "job.start", {"millis": 1}, "--key", "guest-key")[1]["error"]["code"], "IDEMPOTENCY_CONFLICT")
    code, lines = guest.cli("cancel-job", "fixture.alpha", jobs[0])
    expect(lines[0]["result"]["cancelAccepted"], True)


def mcp_tools_follow_the_catalog(guest):
    """A new capability becomes an MCP tool while adapter, Bridge and Runtime keep running."""
    mcp = Mcp(guest)
    try:
        tools = mcp.tools()
        expect("fixture_alpha__reverse" in tools, False)
        expect(tools["fixture_alpha__record_put"]["inputSchema"]["required"], ["text"])
        expect(tools["fixture_alpha__echo"]["annotations"]["readOnlyHint"], True)
        while not mcp.notices.empty():
            mcp.notices.get()
        install("alphaNext")
        mcp.notice("notifications/tools/list_changed")
        eventually("the new tool is listed", lambda: "fixture_alpha__reverse" in mcp.tools())
        result = mcp.request("tools/call", {"name": "fixture_alpha__reverse", "arguments": {"text": "ab"}})
        expect((result["isError"], result["structuredContent"]["result"]["data"]["text"]), (False, "ba"))
    finally:
        mcp.close()


def mcp_cancel_progress_and_keys(guest):
    """Cancellation, progress and idempotency keys reach the Service through MCP."""
    mcp = Mcp(guest, "--session", "mcp-agent")
    try:
        mcp.tools()
        number = mcp.begin("tools/call", {"name": "fixture_alpha__work", "arguments": {"steps": 100, "millis": 100, "progress": True}, "_meta": {"progressToken": "t1"}})
        expect(mcp.notice("notifications/progress")["progressToken"], "t1")
        mcp.notify("notifications/cancelled", {"requestId": number})
        result = mcp.result(number)
        expect((result["isError"], result["structuredContent"]["error"]["code"]), (True, "CANCELLED"))

        meta = "com.kylinos.ai.capability/idempotencyKey"
        first = mcp.request("tools/call", {"name": "fixture_alpha__record_put", "arguments": {"text": "x"}})
        again = mcp.request("tools/call", {"name": "fixture_alpha__record_put", "arguments": {"text": "x"}, "_meta": {meta: first["_meta"][meta]}})
        expect(again["structuredContent"]["result"], first["structuredContent"]["result"])
    finally:
        mcp.close()


def files_through_mcp(guest):
    """An Agent gets files and hands them over, by paths on its own system."""
    options = [] if guest.machine else ["--files", f"{WORK}/files"]
    mcp = Mcp(guest, *options)

    def call(tool, arguments):
        return mcp.request("tools/call", {"name": f"fixture_alpha__{tool}", "arguments": arguments}, 60)["structuredContent"]

    try:
        accepted = mcp.tools()["fixture_alpha__file_put"]["inputSchema"]["properties"]["doc"]
        expect(("x-file" in accepted, "Accepted: .bin, .txt." in accepted["description"]), (False, True))
        for size in (0, 1, 262_144, 262_145, 64 * 1024 * 1024):
            started = time.monotonic()
            answer = call("file_get", {"bytes": size, "name": "报告 1.bin"})
            [file] = answer["files"]
            path, digest = file.get("path"), answer["result"]["data"]["sha256"]
            expect((file["name"], file["size"], file["original"]), ("报告 1.bin", size, False), file)
            received = time.monotonic()
            expect(guest.digest(path), digest, f"{size} bytes received")
            sending = time.monotonic()
            sent = call("file_put", {"doc": path, "more": [path]})["result"]["data"]
            expect([(f["name"], f["size"], f["sha256"]) for f in sent["doc"] + sent["more"]],
                   [("报告 1.bin", size, digest), ("报告 1-2.bin", size, digest)], f"{size} bytes sent")
            print(f"         {size} bytes: received in {received - started:.2f} s, sent twice in {time.monotonic() - sending:.2f} s")

        refused = call("file_put", {"doc": path.replace(".bin", ".pdf")})
        expect((refused["error"]["code"], refused["error"]["execution"]), ("INVALID_REQUEST", "not_started"))
        # Another name each time, because the media database of Android remembers files that root deleted.
        name = f"ars-{time.time_ns()}.bin"
        shared = call("file_get", {"bytes": 1000, "name": name, "public": True})
        expect(shared["files"][0]["original"], guest.transport == "vm")
        if guest.transport == "vm":
            expect(shared["files"][0]["path"], f"/mnt/shared files/{name}")
        expect(guest.digest(shared["files"][0]["path"]), shared["result"]["data"]["sha256"])
    finally:
        mcp.close()
    kept = not guest.machine
    eventually("copies end with the session, unless the user chose their place", lambda: (guest.digest(path) == digest) == kept)
    if guest.transport == "vm":
        expect(guest.digest(f"/mnt/shared files/{name}"), shared["result"]["data"]["sha256"], "the original stays")
    shell(f"rm -rf {WORK}/files")
    shell(f"rm /sdcard/Download/{name}")


def transport_loss(guest):
    """A broken transport leaves sent calls unknown. The Bridge reconnects and repeats nothing."""
    before = invocations("alpha")
    running = guest.background("call", "fixture.alpha", "session.act", "1.0", '{"millis":10000}', "--session", "A", "--timeout", "30000")
    eventually("the call is running", lambda: invocations("alpha") == before + 1)
    guest.stop_gateway()
    answer = json.loads(running.stdout.readline())
    expect((running.wait(20), answer["status"], answer["error"]["code"]), (3, "unknown", "CONNECTION_LOST"))
    code, lines = guest.cli("health", "fixture.alpha")
    if lines:
        expect((lines[0]["error"]["code"], lines[0]["error"]["execution"]), ("CONNECTION_LOST", "not_started"))
    guest.start_gateway()
    eventually("the Bridge is back", lambda: guest.cli("health", "fixture.alpha")[1][:1] and guest.cli("health", "fixture.alpha")[0] == 0)
    code, refused = guest.call("beta", "session.act", {}, "--session", "B")
    expect(refused["error"]["code"], "RESOURCE_BUSY", "the lost connection did not free the resource")
    eventually("the action ends and frees it", lambda: guest.call("beta", "session.act", {}, "--session", "B")[0] == 0)
    expect(invocations("alpha"), before + 1, "nothing was repeated")


def runtime_restart(guest):
    """After a Runtime restart the Bridge connects to the new instance by itself."""
    old = guest.cli("info")[1][0]["instanceId"]
    shell(f"am force-stop {RUNTIME}; am start-foreground-service -n {RUNTIME}/.android.RuntimeService")

    def renewed():
        code, lines = guest.cli("info")
        return code == 0 and lines[0]["instanceId"] != old

    eventually("a new instance answers", renewed)
    expect(guest.call("alpha", "echo")[0], 0)


def guest_stops(guest):
    """The host only notices the disconnect, keeps holds and accepts the next machine."""
    if not guest.machine:
        return "needs a virtual machine"
    if guest.transport == "avf":
        return "only the app that runs the machine can start it again"
    expect(guest.call("alpha", "session.open", {}, "--session", "A")[0], 0)
    shell("pkill -9 qemu-system")
    eventually("the Runtime noticed", lambda: "connections=0 " in runtime_dump())
    if "system.ui hold-" not in runtime_dump():
        raise AssertionError("the hold was dropped with the machine")
    guest.start()
    expect(guest.call("beta", "session.act", {}, "--session", "B")[1]["error"]["code"], "RESOURCE_BUSY")
    expect(guest.call("alpha", "session.act", {}, "--session", "A")[0], 0, "the same Agent continues after the restart")
    return None


SCENARIOS = [discover_and_call, stable_receipts, events_in_order, exclusive_between_agents, lost_receipt, mcp_tools_follow_the_catalog,
             mcp_cancel_progress_and_keys, files_through_mcp, transport_loss, runtime_restart, guest_stops]


def prepare(options):
    host("adb", "root")
    time.sleep(1)
    host("adb", "wait-for-device")
    if not options.no_build:
        subprocess.run(["cargo", "build", "--quiet", "--locked", "--release", "--target", TARGET], cwd=ROOT / "guest", check=True)
    shell(f"mkdir -p {BIN}")
    Guest("vm").stop()
    release = pathlib.Path(os.environ.get("CARGO_TARGET_DIR", ROOT / "guest/target")) / TARGET / "release"
    for name in BINARIES:
        host("adb", "push", release / name, f"{BIN}/{name}")
    if "vm" in options.transport:
        host("adb", "push", ROOT / "scripts/guest_vm/init", ROOT / "scripts/guest_vm/make_initramfs.sh", f"{WORK}/")
        if not shell(f"ls {ALPINE}/usr/bin/qemu-system-aarch64", check=False).startswith("/"):
            sys.exit(f"no QEMU in {ALPINE}, run scripts/guest_vm/prepare.sh first")
        # Mounts do not survive a reboot of the device.
        shell(f"mountpoint -q {ALPINE}/dev || mount -o bind /dev {ALPINE}/dev; mountpoint -q {ALPINE}/proc || mount -t proc proc {ALPINE}/proc")
        shell(f"PATH=/usr/sbin:/usr/bin:/sbin:/bin TMPDIR=/tmp chroot {ALPINE} /bin/sh /ars/make_initramfs.sh /ars/bin /ars/guest.cpio.gz")


def reset(guest):
    guest.stop()
    for name in ("alpha", "beta", "raw"):
        shell(f"pm uninstall com.example.fixture.{name}", check=False)
    shell(f"pm clear {RUNTIME}")
    # Writes an empty hold record before any Service is installed.
    shell(f"am start-foreground-service -n {RUNTIME}/.android.RuntimeService")
    time.sleep(1)
    install("alpha")
    install("beta")
    guest.start()


def measure(guest):
    reset(guest)
    report = {"machine": {"unix": "none", "loopback": "none", "vm": "QEMU TCG, 2 cores, 256 MiB", "avf": "AVF"}[guest.transport]}
    report["warm"] = guest.bench("bench", "fixture.alpha", 1000, 1)
    report["warm16KiB"] = guest.bench("bench", "fixture.alpha", 300, 1, 16384)
    report["parallel8"] = guest.bench("bench", "fixture.alpha", 300, 8)
    report["parallel32"] = guest.bench("bench", "fixture.alpha", 100, 32)
    report["events"] = guest.bench("bench-events", "fixture.alpha", 1000)
    report["files64MiB"] = guest.bench("bench-files", "fixture.alpha", 10, 64 * 1024 * 1024)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--transport", action="append", choices=["unix", "loopback", "vm", "avf"], help="may be repeated, default all but avf")
    parser.add_argument("--cid", type=int, help="for avf: the machine, from /apex/com.android.virt/bin/vm list")
    parser.add_argument("--scenario", help="run only this scenario")
    parser.add_argument("--measure", action="store_true", help="measure latencies instead of running the scenarios")
    parser.add_argument("--no-build", action="store_true")
    parser.add_argument("--report", type=pathlib.Path)
    options = parser.parse_args()
    if "avf" in (options.transport or []) and options.cid is None:
        parser.error("avf needs --cid")
    options.transport = options.transport or ["unix", "loopback", "vm"]
    options.report = options.report or ROOT / ("out/guest-performance.json" if options.measure else "out/guest-tests.json")
    prepare(options)

    results, measurements = [], {}
    for transport in options.transport:
        guest = Guest(transport, options.cid if transport == "avf" else CID)
        try:
            if options.measure:
                measurements[transport] = measure(guest)
                print(transport, json.dumps(measurements[transport], indent=2))
                continue
            for scenario in SCENARIOS:
                if options.scenario and scenario.__name__ != options.scenario:
                    continue
                entry = {"test": scenario.__name__, "transport": transport, "about": scenario.__doc__.strip()}
                started = time.monotonic()
                try:
                    reset(guest)
                    skipped = scenario(guest)
                    entry |= {"status": "skipped", "detail": skipped} if skipped else {"status": "passed"}
                except Exception as error:
                    traceback.print_exc()
                    logs = "".join(shell(f"tail -5 {WORK}/{log}.log", check=False) + "\n" for log in ("gateway", "bridge", "vm"))
                    entry |= {"status": "failed", "detail": f"{type(error).__name__}: {error}", "logs": logs}
                entry["seconds"] = round(time.monotonic() - started, 1)
                results.append(entry)
                print(f"{entry['status']:8} {transport:8} {entry['test']}" + (f"\n         {entry['detail']}" if entry.get("detail") else ""), flush=True)
        finally:
            guest.stop()

    options.report.parent.mkdir(parents=True, exist_ok=True)
    kernels = {"android": shell("uname -r")}
    if "vm" in options.transport:
        kernels["guest"] = shell(f"grep -a 'GUEST: kernel' {WORK}/vm.log | tail -1", check=False)
    options.report.write_text(json.dumps({"kernels": kernels, "commit": host("git", "-C", ROOT, "rev-parse", "HEAD"), "results": measurements or results}, indent=2, ensure_ascii=False))
    failed = sum(r["status"] == "failed" for r in results)
    print(f"report: {options.report}")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
