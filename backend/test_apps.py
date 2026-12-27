import hashlib
import json
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

from droidbox import apps


@pytest.fixture
def phone(tmp_path, monkeypatch):
    monkeypatch.delenv("DROIDBOX_INSTALL_APKS", raising=False)
    apk = tmp_path / "helper.apk"
    apk.write_bytes(b"sample")
    monkeypatch.setattr(apps, "APK", apk)
    monkeypatch.setattr(apps, "DIRECTORY", tmp_path)
    d = Mock()
    d.apps = [{"package": "com.zhihu.android", "labels": ["Zhihu", "知乎"]}]
    d.config = "config: zh-rCN"
    d.path = "/data/app/one"
    d.app_list_running.return_value = ["com.zhihu.android"]

    def command(args, timeout):
        if isinstance(args, str):
            assert args.startswith("cmd package list packages -f --show-versioncode --user 0")
            packages = [f"package:{d.path}/base.apk={app['package']} versionCode:42" for app in d.apps]
            output = "\n".join([*packages, "__CONFIG__", d.config])
        elif args[0] == "env":
            assert args[-2:] == ["io.droidbox.ime.AppCatalog", "0"]
            output = json.dumps(d.apps)
        elif args[:2] == ["am", "get-current-user"]:
            output = "0"
        elif args[:2] == ["pm", "install"]:
            assert args[2:5] == ["-R", "--user", "0"]
            output = "Success"
        elif args[:2] == ["pm", "list"]:
            output = "package:com.zhihu.android versionCode:42"
        else:
            assert args[0] == "rm" or args[:2] == ["am", "force-stop"]
            output = ""
        return SimpleNamespace(returncode=0, output=output)

    d.adb_device.shell2.side_effect = command
    return d


def test_chinese_catalog_and_exact_mutation_refresh(phone):
    apps_ = apps.Catalog()
    assert apps_.run(phone, "list", query="知")["apps"] == phone.apps
    assert apps_.run(phone, "running", query="zhihu")["apps"] == phone.apps
    assert apps_.run(phone, "info", package="com.zhihu.android")["version_code"] == 42
    assert phone.adb_device.sync.push.call_count == 1
    apps_.run(phone, "open", name="知乎")
    phone.app_start.assert_called_once_with("com.zhihu.android")
    assert phone.adb_device.sync.push.call_count == 2
    phone.apps.append({"package": "com.fake", "labels": ["知乎"]})
    for name in ("知乎", "知"):
        with pytest.raises(apps.AppError, match="exact"):
            apps_.run(phone, "restart", name=name)
    assert phone.app_start.call_count == 1
    assert not any(call.args[0][:2] == ["am", "force-stop"]
                   for call in phone.adb_device.shell2.call_args_list)


@pytest.mark.parametrize("action", ["open", "stop", "restart"])
def test_label_only_duplicate_blocks_mutation(phone, action):
    phone.apps.append({"package": "com.second", "labels": ["Other"]})
    catalog = apps.Catalog()
    assert catalog.run(phone, "list", query="知乎")["total"] == 1
    phone.apps[1]["labels"] = ["知乎"]
    with pytest.raises(apps.AppError, match="expected one exact app name"):
        catalog.run(phone, action, name="知乎")
    phone.app_start.assert_not_called()
    assert not any(c.args[0][:2] == ["am", "force-stop"]
                   for c in phone.adb_device.shell2.call_args_list)


def test_read_only_warm_label_check_and_invalidation(phone):
    catalog = apps.Catalog()
    catalog.run(phone, "list")
    for _ in range(5):
        catalog.run(phone, "info", name="知乎")
    assert phone.adb_device.sync.push.call_count == 1
    phone.path = "/data/app/reinstalled"
    catalog.run(phone, "info", name="知乎")
    phone.config = "config: en-rUS"
    catalog.run(phone, "info", name="Zhihu")
    catalog.expires = 0
    catalog.run(phone, "info", name="Zhihu")
    assert phone.adb_device.sync.push.call_count == 4
    phone.config = "malformed"
    catalog.run(phone, "info", name="Zhihu")
    catalog.run(phone, "info", name="Zhihu")
    assert phone.adb_device.sync.push.call_count == 6


@pytest.mark.parametrize("verified", [True, False])
def test_installed_helper_reused_only_with_current_digest(phone, verified, monkeypatch):
    path = "/data/app/one/base.apk"
    phone.apps.append({"package": apps.IME_PACKAGE, "labels": ["IME"]})
    original = phone.adb_device.shell2.side_effect

    def command(args, timeout):
        if args == ["sha256sum", path]:
            digest = apps.apk_digest(apps.APK) if verified else "wrong"
            return SimpleNamespace(returncode=0, output=digest + "  " + path)
        if args[0] == "env":
            assert (args[1] == "CLASSPATH=" + path) is verified
        return original(args, timeout)

    phone.adb_device.shell2.side_effect = command
    catalog = apps.Catalog()
    catalog.run(phone, "list")
    catalog.run(phone, "open", name="Zhihu")
    assert sum(c.args[0][0] == "env" for c in phone.adb_device.shell2.call_args_list) == 2
    assert phone.adb_device.sync.push.call_count == (0 if verified else 2)
    assert sum(c.args[0][0] == "sha256sum" for c in phone.adb_device.shell2.call_args_list) == 2


@pytest.mark.parametrize("package", ["../../evil", "a.b;id", "com.foo\n", "-r", "x$(whoami)"])
def test_package_injection_blocked(phone, package):
    with pytest.raises(apps.AppError):
        apps.Catalog().run(phone, "open", package=package)
    phone.adb_device.shell2.assert_not_called()
    phone.app_start.assert_not_called()


@pytest.mark.parametrize("action", ["stop", "restart"])
@pytest.mark.parametrize("state", [None, "", "User 0: installed=true stopped=false",
                                   "User 1: installed=true stopped=true", "User 0: installed=false stopped=true"])
def test_stop_unverified_never_launches(phone, action, state):
    shell = phone.adb_device.shell2
    def command(args, timeout):
        responses = {"am": "0", "pm": "package:com.test.extra" if state is None else "package:com.test",
                     "dumpsys": f"Package [com.test] (abc):\n  {state}\nPackage [other]:\n  User 0: installed=true stopped=true"}
        return SimpleNamespace(returncode=0, output=responses[args[0]])
    shell.side_effect = command
    with pytest.raises(apps.AppError, match="package not found|stop not confirmed"):
        apps.Catalog().run(phone, action, package="com.test")
    assert sum(c.args[0][:2] == ["am", "force-stop"] for c in shell.call_args_list) == int(state is not None)
    phone.app_start.assert_not_called()


def test_restart_verified_stop(phone):
    phone.adb_device.shell2.side_effect = [
        SimpleNamespace(returncode=0, output=out) for out in
        ["0", "0", "package:com.test", "", "  Package [com.test] (abc):\n    User 0: installed=true hidden=false stopped=true"]]
    assert apps.Catalog().run(phone, "restart", package="com.test")["ok"]
    phone.app_start.assert_called_once_with("com.test")


def test_install_allowlist_and_integrity(phone, monkeypatch, tmp_path):
    package = "com.test"
    apk = tmp_path / "com.test.apk"
    helper = tmp_path / "helper.apk"
    c = apps.Catalog()
    with pytest.raises(apps.AppError, match="not approved"):
        c.run(phone, "install", package)
    digest = hashlib.sha256(helper.read_bytes()).hexdigest()
    monkeypatch.setenv("DROIDBOX_INSTALL_APKS", package + "=" + digest)
    apk.symlink_to(helper)
    with pytest.raises(apps.AppError, match="unavailable"):
        c.run(phone, "install", package)
    apk.unlink()
    apk.write_bytes(b"other")
    with pytest.raises(apps.AppError, match="digest"):
        c.run(phone, "install", package)
    apk.write_bytes(helper.read_bytes())
    aapt = Mock(return_value=SimpleNamespace(stdout=b"package: name='com.other' "))
    monkeypatch.setattr(apps.subprocess, "run", aapt)
    with pytest.raises(apps.AppError, match="mismatch"):
        c.run(phone, "install", package)
    phone.adb_device.sync.push.assert_not_called()
    aapt.return_value.stdout = b"package: name='com.test' versionCode='1'"
    assert c.run(phone, "install", package)["ok"]
    phone.adb_device.sync.push.assert_called_once()
    assert phone.adb_device.sync.push.call_args.args[0] == b"sample"
    assert sum(a.args[0][:2] == ["pm", "install"] for a in phone.adb_device.shell2.call_args_list) == 1
