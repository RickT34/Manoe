"""Per-worker Android app catalog and operator-approved local APKs."""

import hashlib
import json
import os
import re
import secrets
import stat
import subprocess
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path

from .ime import APK, PACKAGE as IME_PACKAGE, apk_digest

DIRECTORY = Path("/opt/droidbox/apks")
MAX_APK = 256 * 1024 * 1024
PACKAGE = re.compile(r"[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)*")


class AppError(Exception):
    pass


def current(device):
    app = device.app_current()
    return {"package": app.get("package"), "activity": app.get("activity")}


def shell(device, *argv):
    r = device.adb_device.shell2(list(argv), timeout=15)
    if r.returncode:
        raise AppError("Android command failed")
    return r.output.strip()


@contextmanager
def staged(device, content):
    remote = "/data/local/tmp/droidbox-" + secrets.token_hex(16) + ".apk"
    try:
        device.adb_device.sync.push(content, remote, mode=0o400, check=True)
        yield remote
    finally:
        shell(device, "rm", "-f", remote)


def approved(package):
    entries = os.getenv("DROIDBOX_INSTALL_APKS", "").split(",")
    expected = [entry.split("=", 1)[1] for entry in entries if entry.startswith(package + "=")]
    if not PACKAGE.fullmatch(package) or len(expected) != 1 or not re.fullmatch("[a-f0-9]{64}", expected[0]):
        raise AppError("APK not approved")
    try:
        directory = os.open(DIRECTORY, os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            fd = os.open(package + ".apk", os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
        finally:
            os.close(directory)
        with os.fdopen(fd, "rb") as source:
            info = os.fstat(fd)
            if not stat.S_ISREG(info.st_mode) or not 0 < info.st_size <= MAX_APK:
                raise AppError("invalid APK")
            data = source.read(MAX_APK + 1)
        if len(data) != info.st_size or hashlib.sha256(data).hexdigest() != expected[0]:
            raise AppError("unapproved APK digest")
        with tempfile.NamedTemporaryFile(suffix=".apk") as apk:
            apk.write(data)
            apk.flush()
            badging = subprocess.run(["aapt", "dump", "badging", apk.name], timeout=8,
                                     stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=True)
        if not badging.stdout.startswith(f"package: name='{package}' ".encode()):
            raise AppError("APK package mismatch")
        return data
    except (OSError, subprocess.SubprocessError):
        raise AppError("APK unavailable or invalid") from None


def fingerprint(device, user):
    """One read-only round trip. Include installation paths to catch same-version updates."""
    if not re.fullmatch("[0-9]{1,9}", user):
        raise AppError("invalid Android user")
    script = (f"cmd package list packages -f --show-versioncode --user {user}"
              " && echo __CONFIG__ && cmd activity get-config")
    result = device.adb_device.shell2(script, timeout=5)
    packages, sep, config = result.output.partition("\n__CONFIG__\n")
    if result.returncode or not sep or not config.startswith("config:"):
        return None
    paths = {}
    for line in packages.splitlines():
        match = re.fullmatch(r"package:(/.+)=([\w.]+) versionCode:\d+", line)
        if not match or match[2] in paths:
            return None
        paths[match[2]] = match[1]
    if not paths:
        return None
    return hashlib.sha256(result.output.encode()).digest(), paths


@contextmanager
def helper(device, stamp):
    # The opted-in IME includes the same catalog entry point. Verify before each use.
    path = stamp[1].get(IME_PACKAGE, "") if stamp else ""
    if re.fullmatch(r"/data/app/[A-Za-z0-9~_.=+/-]+/base\.apk", path):
        digest = apk_digest(APK)
        if shell(device, "sha256sum", path).startswith(digest + " "):
            yield path
            return
    with staged(device, APK) as remote:
        yield remote


class Catalog:
    def __init__(self):
        self.user = None
        self.expires = 0
        self.labels = {}
        self.stamp = None

    def load(self, device, user, validate, *, fresh=False):
        warm = not fresh and self.user == user and time.monotonic() < self.expires
        if warm and not validate:
            return self.labels
        stamp = fingerprint(device, user)
        if warm and stamp and stamp == self.stamp and time.monotonic() < self.expires:
            return self.labels
        self.expires = 0
        if not APK.is_file():
            raise AppError("app catalog helper unavailable")
        with helper(device, stamp) as path:
            output = shell(device, "env", "CLASSPATH=" + path, "app_process", "/",
                           "io.droidbox.ime.AppCatalog", user)
        try:
            if len(output) > 2_000_000:
                raise ValueError
            apps = json.loads(output)
            if not isinstance(apps, list) or not 1 <= len(apps) <= 2048:
                raise ValueError
            labels = {}
            for app in apps:
                pkg, names = app["package"], app["labels"]
                if (not PACKAGE.fullmatch(pkg) or pkg in labels or not isinstance(names, list)
                        or not names or not all(isinstance(s, str) and len(s) <= 256 for s in names)):
                    raise ValueError
                labels[pkg] = names
        except (ValueError, TypeError, KeyError):
            raise AppError("incomplete catalog") from None
        if stamp and (labels.keys() != stamp[1].keys() or fingerprint(device, user) != stamp):
            raise AppError("catalog changed during lookup")
        self.stamp = stamp
        self.labels, self.user, self.expires = labels, user, time.monotonic() + 30
        return labels

    def run(self, device, action, package=None, name=None, query=None):
        if package is not None and not PACKAGE.fullmatch(package):
            raise AppError("invalid package")
        if action == "current":
            return current(device)
        user = shell(device, "am", "get-current-user")
        if not re.fullmatch("[0-9]{1,9}", user):
            raise AppError("invalid Android user")
        if action == "install":
            data = approved(package)
            with staged(device, data) as path:
                reply = shell(device, "pm", "install", "-R", "--user", user, path)
            self.expires = 0
            if reply != "Success":
                raise AppError("install not confirmed")
            return {"ok": True, "package": package}
        if action in ("list", "running"):
            labels = self.load(device, user, False)
            running = set(device.app_list_running()) if action == "running" else None
            needle = (query or "").casefold()
            rows = [{"package": pkg, "labels": names} for pkg, names in sorted(labels.items())
                    if (running is None or pkg in running)
                    and any(needle in s.casefold() for s in [pkg, *names])]
            return {"apps": rows[:200], "total": len(rows)}
        if name is not None:
            # Package paths, versions and device configuration can stay fixed as labels change.
            labels = self.load(device, user, validate=True, fresh=action != "info")
            matches = [pkg for pkg, names in labels.items() if name in names]
            if len(matches) != 1:
                raise AppError("expected one exact app name")
            package = matches[0]
        if not package or shell(device, "am", "get-current-user") != user:
            raise AppError("missing target or user changed")
        if action == "info":
            versions = shell(device, "pm", "list", "packages", "--show-versioncode",
                             "--user", user, package)
            version = re.search(r"^package:" + re.escape(package) + r" versionCode:(\d+)", versions, re.M)
            if not version:
                raise AppError("package not found")
            return {"package": package, "version_code": int(version[1]),
                    "labels": self.load(device, user, False).get(package, [])}
        if action in ("stop", "restart"):
            installed = shell(device, "pm", "list", "packages", "--user", user, package)
            if "package:" + package not in installed.splitlines():
                raise AppError("package not found")
            shell(device, "am", "force-stop", "--user", user, package)
            dump = shell(device, "dumpsys", "package", package)
            section = re.search(r"(?m)^[ \t]*Package \[" + re.escape(package)
                                + r"\][^\n]*\n([\s\S]*?)(?=^[ \t]*Package \[|\Z)", dump)
            state = re.search(r"(?m)^[ \t]*User " + user + r":([^\n]*)", section[1]) if section else None
            if not state or not all(re.search(r"\b" + flag + r"=true\b", state[1])
                                    for flag in ("installed", "stopped")):
                raise AppError("stop not confirmed")
        if action in ("open", "restart"):
            device.app_start(package)
            if not device.app_wait(package, timeout=10, front=True):
                raise AppError("launch not confirmed")
        return {"package": package, "ok": True}
