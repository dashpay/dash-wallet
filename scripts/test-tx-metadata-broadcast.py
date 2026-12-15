#!/usr/bin/env python3
"""Interrupt the signed broadcast RPC from the opt-in testnet debug APK."""
import argparse
import os
import re
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

PKG = "hashengineering.darkcoin.wallet_test"
TEST = "de.schildbach.wallet.service.platform.TxMetadataQueueRecoveryTest"
RUNNER = PKG + ".test/androidx.test.runner.AndroidJUnitRunner"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--owner", required=True)
    parser.add_argument("--upstream", required=True, help="HTTPS URL of a testnet DAPI node")
    parser.add_argument("--cut", required=True, choices=["accepted", "missing"])
    args = parser.parse_args()
    if not re.fullmatch(r"[1-9A-HJ-NP-Za-km-z]{32,44}", args.owner):
        parser.error("--owner must be a base58 testnet identity")
    run = str(uuid.uuid4())
    print("Testnet run", run, flush=True)
    adb = [os.environ.get("ADB", "adb"), "-s", args.serial]

    def device(*cmd):
        return subprocess.check_output([*adb, *cmd], text=True).strip()

    if any(line.split()[1:2] == ["tcp:18443"] for line in device("reverse", "--list").splitlines()):
        parser.error("The emulator already has a reverse mapping for the test relay port")

    instr = [*adb, "shell", "am", "instrument", "-w", "-e", "class", TEST,
             "-e", "queueRun", run, "-e", "queueOwner", args.owner]
    def logs():
        return device("logcat", "-d", "-s", "TxMetadataQueueTest:I", "SdkTxMetadataPublisher:I",
                      "PlatformSynchronizationService:I")

    with tempfile.TemporaryDirectory() as directory:
        trace = Path(directory) / "relay.log"
        report = Path(directory) / "test.log"
        script = Path(__file__).with_name("tx-metadata-broadcast-relay.mjs")
        with trace.open("w") as output, subprocess.Popen(
            ["node", str(script), args.upstream], stdin=subprocess.PIPE,
            stdout=output, stderr=subprocess.STDOUT, text=True
        ) as relay:
            def wait(text, read, proc, seconds):
                until = time.monotonic() + seconds
                while time.monotonic() < until:
                    if text in read():
                        return
                    if proc.poll() is not None:
                        break
                    time.sleep(0.25)
                raise RuntimeError("Missing " + text)
            def control(command):
                relay.stdin.write(command + "\n")
                relay.stdin.flush()
            mapped = False
            try:
                wait("READY", trace.read_text, relay, 10)
                device("reverse", "tcp:18443", "tcp:18443")
                mapped = True
                phase = "broadcastSubmit" if args.cut == "accepted" else "missingBroadcast"
                with report.open("w") as out, subprocess.Popen(
                    [*instr, "-e", "queuePhase", phase, RUNNER], stdout=out
                ) as test:
                    try:
                        wait("Ready run=" + run, logs, test, 300)
                        control(args.cut)
                        wait("ARMED " + args.cut, trace.read_text, relay, 5)
                        device("shell", "run-as", PKG, "touch", "cache/queue-armed-" + run)
                        wait("CUT ", trace.read_text, test, 240)
                        if args.cut == "accepted":
                            wait("http=200 grpc=0", trace.read_text, relay, 60)
                        wait("Broadcast held run=" + run, logs, test, 600)
                        # Require the native create verdict for this process as well as the durable journal.
                        recent = logs().split("Ready run=" + run)[-1]
                        if "delivery=MAYBE_SENT" not in recent or "retryUnsent=false" not in recent:
                            raise RuntimeError("Missing ambiguous native create result")
                        control("reconnect")
                        if args.cut == "missing":
                            wait("Pending txMetadata ciphertext is absent from owner history",
                                 lambda: logs().split("Broadcast held run=" + run)[-1], test, 590)
                            device("shell", "run-as", PKG, "touch", "cache/queue-lookup-" + run)
                        test.wait(timeout=600)
                        if "OK (1 test)" not in report.read_text():
                            raise RuntimeError("Queue assertions failed")
                    finally:
                        if test.poll() is None:
                            device("shell", "am", "force-stop", PKG)
                if args.cut == "accepted":
                    result = subprocess.check_output([*instr, "-e", "queuePhase", "verify", RUNNER], text=True)
                    if "OK (1 test)" not in result:
                        raise RuntimeError(result)
                events = trace.read_text()
                expected = 2 if args.cut == "accepted" else 0
                if "UNEXPECTED" in events or events.count("UPSTREAM ") != expected or events.count("http=200 grpc=0") != expected:
                    raise RuntimeError("Unexpected broadcasts during recovery")
                for line in logs().split("Ready run=" + run)[-1].splitlines():
                    if any(tag in line for tag in ("TxMetadataQueueTest", "txMetadata create failed", "absent from owner history")):
                        print(line)
            finally:
                if report.exists():
                    print(report.read_text())
                print(trace.read_text())
                relay.terminate()
                if mapped:
                    device("reverse", "--remove", "tcp:18443")


if __name__ == "__main__":
    main()
