"""Bounded operations against the container's shared adb server."""

import asyncio
import re

from .execution import Error


def address(value):
    host, _, port = value.rpartition(":")
    if (not 1 <= len(host) <= 253 or
            not all(re.fullmatch(r"[a-zA-Z0-9](?:[a-zA-Z0-9_-]{0,61}[a-zA-Z0-9])?", label)
                    for label in host.split(".")) or
            not re.fullmatch(r"[1-9][0-9]{0,4}", port) or int(port) > 65535):
        raise Error("expected host:port", 422)
    return value.lower()


def transport_key(serial):
    if ":" in serial:
        try:
            return address(serial)
        except Error:
            pass
    return serial


def hardware_id(properties):
    props = dict(re.findall(r"^\[([^]]+)\]: \[([^\]]*)\]$", properties, re.M))
    model = " ".join(props.get(k, "") for k in (
        "ro.hardware", "ro.product.name", "ro.product.model", "ro.product.device",
        "ro.product.manufacturer", "ro.build.fingerprint",
    )).lower()
    if (props.get("ro.kernel.qemu") == "1" or
            any(word in model for word in ("redroid", "generic", "ranchu", "goldfish", "emulator"))):
        return None
    for key in ("ro.boot.serialno", "ro.serialno"):
        serial = props.get(key, "").lower()
        if (re.fullmatch(r"[a-z0-9_-]{6,64}", serial) and len(set(serial)) >= 4
                and not serial.startswith(("unknown", "android", "redroid", "emulator", "012345", "123456"))
                and serial not in {"default", "serialno", "generic", "abcdef", "abcdef0123456789"}):
            return serial
    return None


class Adb:
    async def run(self, *args):
        process = await asyncio.create_subprocess_exec(
            "adb", *args, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
        )
        try:
            async with asyncio.timeout(15 if args[2:3] == ("install",) else 4):
                output, _ = await process.communicate()
        finally:
            if process.returncode is None:
                try:
                    process.kill()
                except ProcessLookupError:
                    pass
                await process.wait()
        if process.returncode:
            raise OSError("adb unavailable")
        return output.decode(errors="replace")

    async def devices(self):
        result = {}
        for line in (await self.run("devices", "-l")).splitlines()[1:]:
            fields = line.split()
            if len(fields) >= 2:
                raw = fields[0]
                transport = next((f.split(":", 1)[1] for f in fields[2:]
                                  if f.startswith("transport_id:")), "")
                if not re.fullmatch(r"[1-9][0-9]{0,19}", transport) or int(transport) >= 2**64:
                    transport = None
                result[transport_key(raw)] = (fields[1], transport, raw)
        return result

    async def identity(self, transport_id):
        return hardware_id(await self.run("-t", transport_id, "shell", "getprop"))

    async def connect(self, target):
        await self.run("connect", address(target))

    async def disconnect(self, target):
        address(target)
        await self.run("disconnect", target)

    async def reconnect(self, transport_id):
        await self.run("-t", transport_id, "reconnect")
