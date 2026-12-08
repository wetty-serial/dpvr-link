#!/usr/bin/env python3
"""DPVR Link (dev.dpvr.g5) dev helper. Standard library only; Linux / macOS / Windows.

  g5.py build                 ./gradlew :app:assembleDebug
  g5.py install               install the debug APK and grant runtime permissions
  g5.py op <op> [--cmd 0x45] [--ei key value]...
                              send an op to the debug adb receiver, then print the G5App log
  g5.py log [--clear]         print (or clear) the G5App log
  g5.py state                 G5 BR/EDR / LE link state and bonded-device count

Env: ANDROID_SERIAL (adb target, required when several devices are attached),
     ADB (default "adb"), G5_WAIT (seconds to wait after an op, default 4).
"""
import os
import re
import subprocess
import sys
import time

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "..", ".."))
APK = os.path.join(ROOT, "app", "build", "outputs", "apk", "debug", "app-debug.apk")
ADB = os.environ.get("ADB", "adb")
PKG = "dev.dpvr.g5"
PERMS = ["BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "ACCESS_FINE_LOCATION", "POST_NOTIFICATIONS"]


def adb(*args, check=False):
    serial = os.environ.get("ANDROID_SERIAL")
    cmd = [ADB, *(["-s", serial] if serial else []), *args]
    r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if check and r.returncode != 0:
        sys.exit(f"FAIL adb {' '.join(args)}: {r.stderr.strip()}")
    return r.stdout


def log(clear=False):
    if clear:
        adb("logcat", "-c")
        return
    print(adb("logcat", "-d", "-s", "G5App:I").rstrip())


def op_extras(rest):
    """--cmd 0x45 -> --ei cmd 69 ; --ei key value passes through (hex allowed)."""
    out, i = [], 0
    while i < len(rest):
        if rest[i] == "--cmd":
            out += ["--ei", "cmd", str(int(rest[i + 1], 0))]
            i += 2
        elif rest[i] == "--ei":
            out += ["--ei", rest[i + 1], str(int(rest[i + 2], 0))]
            i += 3
        elif rest[i] == "--es":
            out += ["--es", rest[i + 1], rest[i + 2]]
            i += 3
        else:
            sys.exit(f"unknown arg: {rest[i]}")
    return out


def main(argv):
    if not argv:
        sys.exit(__doc__)
    cmd, rest = argv[0], argv[1:]
    if cmd == "build":
        gradlew = "gradlew.bat" if os.name == "nt" else "./gradlew"
        subprocess.run([gradlew, ":app:assembleDebug"], cwd=ROOT, check=True, shell=os.name == "nt")
        print("OK " + APK)
        return
    if adb("get-state").strip() != "device":
        sys.exit("FAIL adb: no device (set ANDROID_SERIAL, or reconnect wireless debugging)")
    if cmd == "install":
        print(adb("install", "-r", APK, check=True).strip())
        for p in PERMS:
            adb("shell", "pm", "grant", PKG, "android.permission." + p)
    elif cmd == "op":
        if not rest:
            sys.exit("usage: g5.py op <op> [--cmd 0xNN] [--ei key value]")
        adb("logcat", "-c")
        adb("shell", "am", "broadcast", "-a", "dev.dpvr.g5.DEBUG", "-p", PKG,
            "--es", "op", rest[0], *op_extras(rest[1:]))
        time.sleep(float(os.environ.get("G5_WAIT", "4")))
        log()
    elif cmd == "log":
        log(clear="--clear" in rest)
    elif cmd == "state":
        out = adb("shell", "dumpsys bluetooth_manager")
        m = re.search(r"Bonded devices: \d+", out)
        print(m.group(0) if m else "bonded ?")
        g5 = [l for l in out.splitlines() if "DPVR" in l and "ACL" in l]
        m = re.search(r"ACL BR/EDR:. LE:.", g5[0]) if g5 else None
        print(m.group(0) if m else "G5: not bonded / no ACL line")
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
