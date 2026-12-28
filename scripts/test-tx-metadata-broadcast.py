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
    parser.add_argument("--cut", required=True, choices=["accepted", "missing", "preflight", "history"])
    parser.add_argument("--run", type=uuid.UUID, default=uuid.uuid4())
    args = parser.parse_args()
    if not re.fullmatch(r"[1-9A-HJ-NP-Za-km-z]{32,44}", args.owner):
        parser.error("--owner must be a base58 testnet identity")
    run = str(args.run)
    print("Testnet run", run, flush=True)
    adb = [os.environ.get("ADB", "adb"), "-s", args.serial]

    def device(*cmd):
        return subprocess.check_output([*adb, *cmd], text=True).strip()

    if any(line.split()[1:2] == ["tcp:18443"] for line in device("reverse", "--list").splitlines()):
        parser.error("The emulator already has a reverse mapping for the test relay port")

    instr = [*adb, "shell", "am", "instrument", "-w", "-e", "class", TEST,
             "-e", "queueRun", run, "-e", "queueOwner", args.owner]
    # A resumed fixture has the same UUID. Do not arm on a previous process's Ready line.
    start = device("shell", "date", "+%s") + ".000"
    def logs():
        return device("logcat", "-d", "-T", start, "-s", "TxMetadataQueueTest:I", "SdkTxMetadataPublisher:I",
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
                device("shell", "run-as", PKG, "rm", "-f", "cache/queue-armed-" + run)
                phase = {"accepted": "broadcastSubmit", "missing": "missingBroadcast",
                         "preflight": "contractTimeout", "history": "contractTimeout"}[args.cut]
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
                        preflight = args.cut in ("preflight", "history")
                        verdict = "Contract retry run=" if preflight else "Broadcast held run="
                        wait(verdict + run, logs, test, 600)
                        recent = logs().split("Ready run=" + run)[-1]
                        retry = "retryUnsent=true" if preflight else "retryUnsent=false"
                        stage = "owner history unavailable" if args.cut == "history" else "delivery=MAYBE_SENT"
                        if stage not in recent or retry not in recent:
                            raise RuntimeError("Unexpected native create result")
                        if preflight and ("UPSTREAM " in trace.read_text() or "UNEXPECTED" in trace.read_text()):
                            raise RuntimeError("Broadcast before the contract retry")
                        control("reconnect")
                        test.wait(timeout=600)
                        if "OK (1 test)" not in report.read_text():
                            raise RuntimeError("Queue assertions failed")
                    finally:
                        if test.poll() is None:
                            device("shell", "am", "force-stop", PKG)

                def verify(phase, *extras):
                    result = subprocess.check_output([*instr, "-e", "queuePhase", phase, *extras, RUNNER], text=True)
                    if "OK (1 test)" not in result:
                        raise RuntimeError(result)

                if args.cut == "missing":
                    # The SDK can temporarily exclude the only relay address after the cut.
                    # Restart before the retry, then require a successful lookup by the worker
                    # as well as independent reads of owner history on both sides of that retry.
                    verify("absent")
                    wait("Pending txMetadata ciphertext is absent from owner history",
                         lambda: logs().split("Broadcast held run=" + run)[-1], relay, 590)
                    verify("absent", "-e", "queueAfterLookup", "true")
                else:
                    verify("verify")
                events = trace.read_text()
                expected = 0 if args.cut == "missing" else 2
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
