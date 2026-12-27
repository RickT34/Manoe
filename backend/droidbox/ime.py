"""DroidBox IME protocol and temporary selection, owned by the device lane."""

import asyncio
import base64
import hashlib
import re
import secrets
from pathlib import Path

PACKAGE = "io.droidbox.ime"
COMPONENT = PACKAGE + "/.DroidBoxIme"
APK = Path("/app/droidbox-ime.apk")
COMPONENT_RE = re.compile(r"[a-zA-Z0-9_.]+/[a-zA-Z0-9_.]+")
REJECTIONS = {"not_ready", "stale_focus", "unsupported", "invalid", "duplicate"}


class InputError(Exception):
    """Only static codes may cross the process boundary."""


def edit_args(text, clear):
    try:
        raw = text.encode("utf-8")
    except UnicodeError:
        raise InputError("invalid_text") from None
    if len(raw) > 8192 or (not raw and not clear):
        raise InputError("invalid_length")
    return {"action": "clear" if not raw else ("replace" if clear else "insert"),
            "payload": base64.urlsafe_b64encode(raw).decode().rstrip("=")}


def bundle(output):
    match = re.fullmatch(r"(?:Result:\s*)?Bundle\[\{([^{}]+)\}\]", output.strip())
    if not match:
        raise InputError("unknown")
    values = {}
    for part in match[1].split(","):
        key, _, value = part.strip().partition("=")
        if key in values or key not in ("code", "focus"):
            raise InputError("unknown")
        values[key] = value
    code = values.get("code")
    if code == "ready" and re.fullmatch("[0-9a-f]{32}", values.get("focus", "")):
        return code, values["focus"]
    if set(values) == {"code"} and code in REJECTIONS | {"verified", "accepted", "action_accepted"}:
        return code, None
    raise InputError("unknown")


def provider(user, method):
    return ["content", "call", "--user", user, "--uri", "content://" + PACKAGE,
            "--method", method]


def editor(dump):
    # Compare editor identity without retaining surrounding text or window titles.
    block = re.search(r"\b(?:mCurAttribute|curEditorInfo)\s*[:=](.*?)(?:\n\s*(?:m[A-Z]|cur[A-Z])|\Z)", dump, re.S)
    if not block:
        raise InputError("no_editor")
    dump = block[1]
    match = re.search(r"\bpackageName=([\w.]+)\s+.*?fieldId=([-\w]+)", dump)
    field = re.search(r"\binputType=(0x[0-9a-fA-F]+|\d+)", dump)
    if not match or not field or not int(field[1], 0) or match[1] == "null":
        raise InputError("no_editor")
    autofill = re.search(r"\bautofillId=([-\w:]+)", dump)
    return match[1], match[2], field[1], autofill[1] if autofill else None


def dispatch(device, args):
    """One pinned mutation. Never derive shell arguments from unencoded text."""
    user = args["user"]
    shell = device.adb_device.shell2

    def read(*cmd):
        result = shell(list(cmd), timeout=5)
        if result.returncode:
            raise InputError("unknown")
        return result.output.strip()

    if (read("am", "get-current-user") != user or
            list(editor(read("dumpsys", "input_method"))) != args["editor"]):
        raise InputError("stale_focus")
    cmd = provider(user, args["action"])
    cmd += ["--extra", "request_id:s:" + secrets.token_hex(16),
            "--extra", "focus:s:" + args["focus"]]
    if args["payload"]:
        cmd += ["--extra", "payload:s:" + args["payload"]]
    action = args.get("editor_action", "none")
    if action != "none":
        if action not in {"search", "done", "go", "next", "send", "enter"} or not args["payload"]:
            raise InputError("unsupported")
        cmd += ["--extra", "editor_action:s:" + action]
    code, _ = bundle(read(*cmd))
    if action != "none":
        if code in REJECTIONS:
            raise InputError(code)
        if code != "action_accepted" and not (action == "enter" and code == "verified"):
            raise InputError("unknown")
        return {"ok": True, "method": "ime", "status": code, "editor_action": action}
    if code not in ("verified", "accepted"):
        raise InputError(code if code in REJECTIONS else "unknown")
    return {"ok": True, "method": "ime", "status": code}


class Session:
    def __init__(self, adb, transport_id, apk=APK):
        if not re.fullmatch("[1-9][0-9]{0,19}", transport_id) or int(transport_id) >= 2**64:
            raise InputError("invalid_transport")
        self.adb = adb
        self.transport_id = transport_id
        self.apk = apk
        self.previous = None
        self.enabled_here = self.selected_here = False
        self.check_binding = None
        self.identity = None

    async def run(self, *cmd):
        if self.check_binding and not self.check_binding():
            raise InputError("device_changed")
        return (await self.adb.run("-t", self.transport_id, *cmd)).strip()

    async def shell(self, *cmd):
        return await self.run("shell", *cmd)

    async def installed(self):
        entries = await self.shell("pm", "list", "packages", "--show-versioncode",
                                   "--user", self.user, PACKAGE)
        return next((line for line in entries.splitlines()
                     if line.split(" ")[0] == "package:" + PACKAGE), None)

    async def setup(self):
        if not self.apk.is_file():
            raise InputError("apk_missing")
        entry = await self.installed()
        if entry is None:
            # -R refuses replacement, including a concurrent installation.
            if "Success" not in await self.run("install", "-R", "--user", self.user, str(self.apk)):
                raise InputError("install_failed")
            entry = await self.installed()
        if not entry or not re.search(r"\bversionCode:2\b", entry):
            raise InputError("incompatible_version")
        path = (await self.shell("pm", "path", "--user", self.user, PACKAGE)).removeprefix("package:")
        if not re.fullmatch(r"/data/app/[A-Za-z0-9~_.=+/-]+/base\.apk", path):
            raise InputError("untrusted_apk")
        digest = hashlib.sha256(self.apk.read_bytes()).hexdigest()
        if not (await self.shell("sha256sum", path)).startswith(digest + " "):
            raise InputError("untrusted_apk")

    async def setting(self, key):
        return await self.shell("settings", "--user", self.user, "get", "secure", key)

    async def selected(self):
        return await self.setting("default_input_method")

    async def identify(self):
        android_id = await self.setting("android_id")
        if (not re.fullmatch("[0-9a-f]{16}", android_id)
                or android_id in {"0000000000000000", "9774d56d682e549c"}):
            return None
        return hashlib.sha256((self.user + ":" + android_id).encode()).digest()

    async def recovered(self, transport):
        """Read-only attestation after an operator has restored the old configuration."""
        if not self.identity or transport == self.transport_id:
            return False
        other = Session(self.adb, transport)
        other.user = await other.shell("am", "get-current-user")
        if other.user != self.user or await other.identify() != self.identity:
            return False
        if await other.selected() != self.previous:
            return False
        return await other.enabled() == self.original_enabled

    async def enabled(self):
        value = await self.setting("enabled_input_methods")
        if not value or value == "null":
            raise InputError("unknown_ime_state")
        return {entry.split(";")[0] for entry in value.split(":")}

    async def change(self, action, component):
        await self.shell("ime", action, "--user", self.user, component)

    async def prepare(self, text, clear):
        args = edit_args(text, clear)
        self.user = await self.shell("am", "get-current-user")
        if not re.fullmatch("[0-9]{1,9}", self.user):
            raise InputError("invalid_user")
        original = editor(await self.shell("dumpsys", "input_method"))
        await self.setup()
        self.previous = await self.selected()
        enabled = await self.enabled()
        self.original_enabled = enabled
        self.identity = await self.identify()
        if not COMPONENT_RE.fullmatch(self.previous) or self.previous not in enabled:
            raise InputError("unknown_ime_state")
        if COMPONENT not in enabled:
            self.enabled_here = True
            await self.change("enable", COMPONENT)
            if COMPONENT not in await self.enabled():
                raise InputError("enable_failed")
        if self.previous != COMPONENT:
            if await self.selected() != self.previous:
                raise InputError("preference_changed")
            self.selected_here = True
            await self.change("set", COMPONENT)
        for attempt in range(6):
            if attempt:
                await asyncio.sleep(.15)
            if await self.selected() != COMPONENT:
                raise InputError("selection_failed")
            code, token = bundle(await self.shell(*provider(self.user, "ready")))
            if code == "ready":
                return dict(args, user=self.user, focus=token, editor=list(original))
            if code != "not_ready":
                raise InputError("provider_unavailable")
        raise InputError("not_ready")

    async def restore(self):
        # Restoration always uses the original transport, never its replacement.
        self.check_binding = None
        if not (self.enabled_here or self.selected_here):
            return
        if self.selected_here and await self.selected() == COMPONENT:
            if self.previous not in await self.enabled():
                raise InputError("restore_pending")
            if await self.selected() == COMPONENT:
                await self.change("set", self.previous)
            if await self.selected() == COMPONENT:
                raise InputError("restore_pending")
        if self.enabled_here and COMPONENT in await self.enabled():
            if await self.selected() == COMPONENT:
                raise InputError("restore_pending")
            await self.change("disable", COMPONENT)
            if COMPONENT in await self.enabled():
                raise InputError("restore_pending")
        self.enabled_here = self.selected_here = False
