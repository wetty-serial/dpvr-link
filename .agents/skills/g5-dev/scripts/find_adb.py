#!/usr/bin/env python3
"""Find the wireless-debugging port of an Android phone and `adb connect` to it. Standard library only.

  find_adb.py <phone-ip> [<fallback-ip>...]

Wireless debugging picks a new port after reboot / Wi-Fi reconnect. This scans TCP 30000-50000
on each IP in order and tries `adb connect` on open ports.
Prints "OK ip:port" (exit 0), "NO_PORT" (exit 3: wireless debugging off), "NO_ADB" (exit 4),
or "UNREACHABLE" (exit 2).
"""
import asyncio
import socket
import subprocess
import sys

LO, HI = 30000, 50000


async def probe(ip, port, sem, found):
    async with sem:
        try:
            _, w = await asyncio.wait_for(asyncio.open_connection(ip, port), 1.5)
            w.close()
            found.append(port)
        except Exception:
            pass


async def scan(ip):
    sem, found = asyncio.Semaphore(800), []
    await asyncio.gather(*(probe(ip, p, sem, found) for p in range(LO, HI)))
    return sorted(found)


def reachable(ip):
    # Any TCP answer (even RST) proves the host is up; ping may be blocked.
    for port in (5555, 80):
        try:
            socket.create_connection((ip, port), 2).close()
            return True
        except ConnectionRefusedError:
            return True
        except OSError:
            continue
    return False


def main(ips):
    if not ips:
        sys.exit(__doc__)
    ip = next((i for i in ips if reachable(i)), None)
    if ip is None:
        print("UNREACHABLE")
        sys.exit(2)
    ports = asyncio.run(scan(ip))
    if not ports:
        print("NO_PORT (wireless debugging off, or phone not on this network)")
        sys.exit(3)
    for p in ports:
        target = f"{ip}:{p}"
        subprocess.run(["adb", "connect", target], capture_output=True, text=True, timeout=15)
        st = subprocess.run(["adb", "-s", target, "get-state"], capture_output=True, text=True, timeout=10).stdout.strip()
        if st == "device":
            print(f"OK {target}")
            sys.exit(0)
        print(f"port {p}: state={st or 'none'}")
    print("NO_ADB")
    sys.exit(4)


if __name__ == "__main__":
    main(sys.argv[1:])
