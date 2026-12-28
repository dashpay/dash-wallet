#!/usr/bin/env python3
"""TM-11c/d. Wipe only a disposable MetadataReset AVD. Publish on testnet and restore a new wallet."""
import argparse
import os
import re
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

PKG = "hashengineering.darkcoin.wallet_test"
TEST = "de.schildbach.wallet.service.platform.TxMetadataResetTest"
CREATE = "org.dashfoundation.dashsdk.documents.DocumentTransactions.create"
DAO = "de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao_Impl.removeSnapshot"
RUNNER = f"{PKG}.test/androidx.test.runner.AndroidJUnitRunner"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--owner", required=True)
    parser.add_argument("--run", type=uuid.UUID, default=uuid.uuid4())
    parser.add_argument("--wipe-disposable", action="store_true", required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial) or not re.fullmatch(r"[1-9A-HJ-NP-Za-km-z]{32,44}", args.owner):
        parser.error("Expected an emulator serial and a base58 testnet identity ID")
    adb = ["adb", "-s", args.serial]
    run = str(args.run)

    def device(*cmd):
        return subprocess.check_output([*adb, *cmd], text=True, timeout=20).strip()

    def guard():
        if device("shell", "getprop", "ro.boot.qemu.avd_name") != "MetadataReset":
            raise RuntimeError("Expected a disposable AVD named MetadataReset")

    def gate(name):
        guard()
        device("shell", "run-as", PKG, "touch", f"cache/reset-{name}-{run}")

    def events():
        return device("logcat", "-d", "-s", "TxResetTest:I").splitlines()

    def logs():
        return "\n".join(line for line in events() if line not in previous)

    def check_no_create():
        if re.search("Breakpoint hit:.*" + re.escape(CREATE), out.read_text()):
            raise RuntimeError("A second create started after the reset fence")

    def wait(pattern, read, timeout=90, monitor_create=False):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            finished = test.poll() is not None
            match = re.search(pattern, read())
            if monitor_create:
                check_no_create()
            if match:
                print(match[0], flush=True)
                return match
            if finished:
                raise RuntimeError("Test stopped before " + pattern)
            time.sleep(.15)
        raise TimeoutError(pattern)

    guard()
    previous = set(events())
    if any(run in line and "Armed " not in line for line in previous):
        parser.error("Run already advanced past setup. Do not replay a publish.")
    instr = [*adb, "shell", "am", "instrument", "-w", "-e", "class", TEST,
             "-e", "resetRun", run, "-e", "resetOwner", args.owner, "-e", "resetPhase"]
    with tempfile.TemporaryDirectory() as folder:
        out = Path(folder) / "jdb.log"
        result = Path(folder) / "arm.log"
        arm = [*instr, "arm", "-e", "resetConfirm", "wipe-disposable-" + run, RUNNER]
        with result.open("w") as report_file, subprocess.Popen(arm, stdout=report_file) as test:
            pid, baseline, original = wait(
                "Armed " + run + r" pid=(\d+) baseline=([0-9a-f]{64}) walletHash=([0-9a-f]{64})", logs, 180
            ).groups()
            port = device("forward", "tcp:0", "jdwp:" + pid)
            try:
                # On a busy emulator adb may advertise JDWP before it accepts a handshake.
                # Retry attachment only while the worker is still behind its start gate.
                for _ in range(5):
                    with out.open("w") as log:
                        debugger = subprocess.Popen(
                            [os.environ.get("JDB", "jdb"), "-attach", "localhost:" + port],
                            stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT, text=True
                        )
                    try:
                        debugger.wait(timeout=2)
                    except subprocess.TimeoutExpired:
                        break
                    time.sleep(1)
                else:
                    guard()
                    device("shell", "am", "force-stop", PKG)
                    raise RuntimeError("Debugger could not connect before publication")
                with debugger:
                    def command(line):
                        debugger.stdin.write(line + "\n")
                        debugger.stdin.flush()

                    try:
                        # Suspend only the Room acknowledgement thread so the real reset can run.
                        command("stop thread in " + DAO)
                        wait("Set breakpoint " + re.escape(DAO), out.read_text, 90)
                        gate("publish")
                        wait("Breakpoint hit:.*" + re.escape(DAO), out.read_text, 600)
                        # A second create, even one that never reaches Platform, fails this test.
                        command("stop thread in " + CREATE)
                        wait("Set breakpoint " + re.escape(CREATE), out.read_text, 60)
                        gate("wipe")
                        digest = wait("First receipt " + run + r" hash=([0-9a-f]{64})", logs, 150)[1]
                        wait("Fenced " + run, logs, 20)
                        command("clear " + DAO)
                        command("resume")
                        wait("Wipe complete " + run, logs, 320, monitor_create=True)
                        if debugger.poll() is None:
                            try:
                                command("exit")
                            except BrokenPipeError:
                                pass
                        debugger.wait(timeout=10)
                    except BaseException:
                        print(out.read_text()[-1000:], flush=True)
                        if test.poll() is None and device("shell", "pidof", "-s", PKG) == pid:
                            guard()
                            device("shell", "am", "force-stop", PKG)
                        raise
                    finally:
                        debugger.terminate()
                test.wait(timeout=30)
                if "OK (1 test)" not in result.read_text():
                    raise RuntimeError("Reset assertions failed")
            finally:
                device("forward", "--remove", "tcp:" + port)
                print(result.read_text())
    replacement = None
    for phase in ("empty", "restore", "restart"):
        guard()
        report = subprocess.check_output([*instr, phase, "-e", "resetHash", digest,
                                          "-e", "resetBaseline", baseline, RUNNER], text=True, timeout=360)
        print(report)
        if "OK (1 test)" not in report or f"Verified {phase} {run}" not in logs():
            raise RuntimeError(f"{phase} verification failed")
        if phase != "empty":
            wallets = re.findall("Replacement " + run + r" walletHash=([0-9a-f]{64}) denied old owner", logs())
            if not wallets or wallets[-1] == original or (replacement and replacement != wallets[-1]):
                raise RuntimeError("Unexpected replacement wallet")
            replacement = wallets[-1]


if __name__ == "__main__":
    main()
