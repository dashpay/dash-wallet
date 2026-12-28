#!/usr/bin/env python3
"""Exercise the installed debug test on a disposable funded testnet wallet."""
import argparse
import os
import re
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

PKG = "hashengineering.darkcoin.wallet_test"
TEST = "de.schildbach.wallet.service.platform.TxMetadataQueue"
CREATE = "org.dashfoundation.dashsdk.documents.DocumentTransactions.create"
DAO = "de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao_Impl.acknowledgeSnapshot"
RUNNER = f"{PKG}.test/androidx.test.runner.AndroidJUnitRunner"


def wait_for(pattern, read, process, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        match = re.search(pattern, read())
        if match:
            return match
        if process.poll() is not None:
            raise RuntimeError(f"Process exited while waiting for {pattern}")
        time.sleep(0.25)
    raise TimeoutError(pattern)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--owner", required=True)
    parser.add_argument("--run", type=uuid.UUID, default=uuid.uuid4())
    parser.add_argument("--offline", action="store_true", help="disconnect at SDK create and verify recovery after reconnect")
    args = parser.parse_args()
    if not re.fullmatch(r"[1-9A-HJ-NP-Za-km-z]{32,44}", args.owner):
        parser.error("--owner must be a base58 testnet identity ID")
    adb = [os.environ.get("ADB", "adb"), "-s", args.serial]

    def device(*cmd):
        return subprocess.check_output([*adb, *cmd], text=True).strip()

    def logs():
        return device("logcat", "-d", "-s", "TxMetadataQueueTest:I")

    def network_available():
        return re.search(r"Active default network: (\S+)", device("shell", "dumpsys", "connectivity"))[1] != "none"

    def checkpoint():
        def apk(package):
            return device("shell", "pm", "path", package).splitlines()[0].removeprefix("package:")

        cp = apk(PKG + ".test") + ":" + apk(PKG)
        output = device("shell", "run-as", PKG, "env", "CLASSPATH=" + cp, "app_process", "/",
                        TEST + "Checkpoint", args.owner, run)
        print(output, flush=True)
        match = re.fullmatch(r"queueRows=4 queueRowIds=(\d+,\d+) queueHash=([0-9a-f]{64})", output)
        if not match:
            raise RuntimeError("Missing queue checkpoint")
        return match.groups()

    if args.offline:
        if device("shell", "cmd", "connectivity", "airplane-mode") != "disabled" or not network_available():
            parser.error("Start the offline test with working connectivity and airplane mode disabled")
        wifi = device("shell", "settings", "get", "global", "wifi_on")
        data = device("shell", "settings", "get", "global", "mobile_data")

    run = str(args.run)
    instr = [*adb, "shell", "am", "instrument", "-w", "-e", "class", TEST + "RecoveryTest",
             "-e", "queueRun", run, "-e", "queueOwner", args.owner]
    print(f"Testnet queue run {run}", flush=True)
    breakpoint = CREATE if args.offline else DAO
    phase = "offlineSubmit" if args.offline else "submit"
    with tempfile.TemporaryDirectory() as tmp:
        out = Path(tmp) / "debugger.log"
        submit_log = Path(tmp) / "submit.log"
        with submit_log.open("w") as output, subprocess.Popen(
            [*instr, "-e", "queuePhase", phase, RUNNER], stdout=output
        ) as submit:
            pid = wait_for(rf"Ready run={run} pid=(\d+)", logs, submit, 300).group(1)
            port = device("forward", "tcp:0", "jdwp:" + pid)
            try:
                # adb can advertise JDWP before the emulator accepts a handshake.
                # Only retry attachment while publication is still behind the gate.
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
                    debugger.stdin.close()
                    time.sleep(1)
                else:
                    if device("shell", "pidof", "-s", PKG) == pid:
                        device("shell", "am", "force-stop", PKG)
                    raise RuntimeError("Debugger could not connect before publication")
                with debugger:
                    released = False
                    try:
                        def command(line):
                            debugger.stdin.write(line + "\n")
                            debugger.stdin.flush()

                        command("stop in " + breakpoint)
                        wait_for("Set breakpoint " + re.escape(breakpoint), out.read_text, debugger, 60)
                        released = True
                        device("shell", "run-as", PKG, "touch", "cache/queue-armed-" + run)
                        wait_for("Breakpoint hit:.*" + re.escape(breakpoint), out.read_text, debugger, 600)
                        command("where")
                        wait_for(r"SdkTxMetadataPublisher\$publish", out.read_text, debugger, 15)
                        if args.offline:
                            row_ids, digest = checkpoint()
                            try:
                                device("shell", "cmd", "connectivity", "airplane-mode", "enable")
                                device("shell", "svc", "wifi", "disable")
                                device("shell", "svc", "data", "disable")
                                wait_for("offline", lambda: "" if network_available() else "offline", submit, 30)
                                device("shell", "run-as", PKG, "touch", "cache/queue-offline-" + run)
                                command("clear " + breakpoint)
                                command("cont")
                                wait_for("Offline run=" + run + " ", logs, submit, 600)
                            finally:
                                device("shell", "cmd", "connectivity", "airplane-mode", "disable")
                                device("shell", "svc", "wifi", "enable" if wifi in ("1", "2") else "disable")
                                device("shell", "svc", "data", "enable" if data == "1" else "disable")
                        else:
                            # Native create returned; Room has not entered the acknowledgement method.
                            device("shell", "am", "force-stop", PKG)
                        released = False
                    except BaseException:
                        # Keep a failed drill from resuming the paid writer when the debugger detaches.
                        if released and subprocess.run([*adb, "shell", "pidof", "-s", PKG],
                                                       capture_output=True, text=True).stdout.strip() == pid:
                            device("shell", "am", "force-stop", PKG)
                        raise
                    finally:
                        debugger.terminate()
                submit.wait(timeout=600 if args.offline else 30)
                report = submit_log.read_text()
                print(report)
                if args.offline and "OK (1 test)" not in report:
                    raise RuntimeError("Offline queue assertions failed")
            finally:
                device("forward", "--remove", "tcp:" + port)

    if not args.offline:
        row_ids, digest = checkpoint()
    hash_arg = "queueUnsentHash" if args.offline else "queueHash"
    result = subprocess.check_output([*instr, "-e", "queuePhase", "verify", "-e", "queueRowIds",
                                      row_ids, "-e", hash_arg, digest, RUNNER], text=True)
    print(result)
    if "OK (1 test)" not in result:
        raise RuntimeError("Restart verification failed")
    current = logs().split("Ready run=" + run)[-1]
    for line in current.splitlines():
        if any(tag in line for tag in ("Enqueued work=", "Offline run=", "Resumed work=", "Verified batch=")):
            print(line)


if __name__ == "__main__":
    main()
