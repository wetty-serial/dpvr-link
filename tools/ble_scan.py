import asyncio, sys
from bleak import BleakScanner
async def main():
    seen = {}
    def cb(d, adv):
        seen[d.address] = (d.name or adv.local_name, adv.rssi, list(adv.service_uuids), {k: v.hex() for k, v in adv.manufacturer_data.items()})
    async with BleakScanner(cb):
        await asyncio.sleep(float(sys.argv[1]) if len(sys.argv) > 1 else 12)
    for a, (n, r, u, m) in sorted(seen.items(), key=lambda x: -x[1][1]):
        print(f"{a}  rssi={r}  name={n}  uuids={u}  mfr={m}")
asyncio.run(main())
