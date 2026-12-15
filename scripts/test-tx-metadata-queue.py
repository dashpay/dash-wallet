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
DAO = "de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao_Impl.removeSnapshot"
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
    args = parser.parse_args()
    if not re.fullmatch(r"[1-9A-HJ-NP-Za-km-z]{32,44}", args.owner):
        parser.error("--owner must be a base58 testnet identity ID")
    adb = [os.environ.get("ADB", "adb"), "-s", args.serial]

    def device(*cmd):
        return subprocess.check_output([*adb, *cmd], text=True).strip()

    def logs():
        return device("logcat", "-d", "-s", "TxMetadataQueueTest:I")

    run = str(args.run)
    instr = [*adb, "shell", "am", "instrument", "-w", "-e", "class", TEST + "RecoveryTest",
             "-e", "queueRun", run, "-e", "queueOwner", args.owner]
    print(f"Testnet queue run {run}", flush=True)
    with tempfile.TemporaryDirectory() as tmp:
        out = Path(tmp) / "debugger.log"
        with subprocess.Popen([*instr, "-e", "queuePhase", "submit", RUNNER]) as submit:
            pid = wait_for(rf"Ready run={run} pid=(\d+)", logs, submit, 300).group(1)
            port = device("forward", "tcp:0", "jdwp:" + pid)
            try:
                with out.open("w") as log, subprocess.Popen(
                    [os.environ.get("JDB", "jdb"), "-attach", "localhost:" + port],
                    stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT, text=True
                ) as debugger:
                    released = False
                    try:
                        def command(line):
                            debugger.stdin.write(line + "\n")
                            debugger.stdin.flush()

                        command("stop in " + DAO)
                        wait_for("Set breakpoint " + re.escape(DAO), out.read_text, debugger, 60)
                        released = True
                        device("shell", "run-as", PKG, "touch", "cache/queue-armed-" + run)
                        wait_for("Breakpoint hit:.*" + re.escape(DAO), out.read_text, debugger, 600)
                        command("where")
                        wait_for(r"SdkTxMetadataPublisher\$publish", out.read_text, debugger, 15)
                        # The native create returned. Room has not entered the acknowledgement method.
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
                submit.wait(timeout=30)
            finally:
                device("forward", "--remove", "tcp:" + port)

    def apk(package):
        return device("shell", "pm", "path", package).splitlines()[0].removeprefix("package:")

    cp = apk(PKG + ".test") + ":" + apk(PKG)
    stopped = device("shell", "run-as", PKG, "env", "CLASSPATH=" + cp, "app_process", "/",
                     TEST + "Checkpoint", args.owner, run)
    print(stopped, flush=True)
    checkpoint = re.fullmatch(r"queueRows=4 queueRowIds=(\d+,\d+) queueHash=([0-9a-f]{64})", stopped)
    if not checkpoint:
        raise RuntimeError("Missing stopped-process checkpoint")
    result = subprocess.check_output([*instr, "-e", "queuePhase", "verify", "-e", "queueRowIds",
                                      checkpoint[1], "-e", "queueHash", checkpoint[2], RUNNER], text=True)
    print(result)
    if "OK (1 test)" not in result:
        raise RuntimeError("Restart verification failed")
    current = logs().split("Ready run=" + run)[-1]
    for line in current.splitlines():
        if any(tag in line for tag in ("Enqueued work=", "Resumed work=", "Verified batch=")):
            print(line)


if __name__ == "__main__":
    main()
