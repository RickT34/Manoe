"""TLS identity checks use temporary keys only. No listeners or Docker calls."""

import sqlite3
from datetime import datetime, timedelta, timezone
from urllib.parse import parse_qs, urlsplit

import httpx
import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

from app import production
from droidbox import agent_cli as cli, http


@pytest.fixture(autouse=True)
def isolated(tmp_path, monkeypatch):
    monkeypatch.setenv("DROIDBOX_DATA", str(tmp_path))
    monkeypatch.setenv("DROIDBOX_NO_ADB", "1")
    monkeypatch.setenv("DROIDBOX_AGENT_ORIGIN", "https://192.168.1.2:8000")
    monkeypatch.delenv("DROIDBOX_TLS_CERT", raising=False)
    monkeypatch.delenv("DROIDBOX_TLS_KEY", raising=False)


def test_compose_pinned_default_mismatch_fails_before_provisioning(tmp_path, monkeypatch):
    monkeypatch.setenv("DROIDBOX_COMPOSE", "1")
    monkeypatch.setenv("DROIDBOX_PORT", "8080")
    with pytest.raises(ValueError, match="DROIDBOX_PORT=8000"):
        production()
    assert not list(tmp_path.iterdir())


async def test_reuse_and_changed_ip_preserve_credentials(tmp_path, monkeypatch):
    core, _, tls = production()
    cert, key = tmp_path / "agent.crt", tmp_path / "agent.key"
    original = cert.read_bytes(), key.read_bytes()
    origin = "https://192.168.1.2:8000"
    assert cli.certificates(tmp_path, origin) == (cert, key)
    store = core.agents.store
    token = store.rotate()
    link = store.pair_link(origin, cert)
    code = parse_qs(urlsplit(link).query)["code"][0]
    new = "https://192.168.1.3:8000"
    monkeypatch.setenv("DROIDBOX_AGENT_ORIGIN", new)
    with pytest.raises(cli.TLSIdentityError, match="SAN"):
        production()
    with pytest.raises(cli.TLSIdentityError, match="SAN"):
        store.pair_link(new, cert)
    with pytest.raises(cli.TLSIdentityError, match="SAN"):
        store.web_pair(new, cert)
    assert (cert.read_bytes(), key.read_bytes()) == original
    assert store.db.execute("SELECT hash FROM mcp_secret").fetchone()[0] == cli.digest(token)
    assert store.redeem(code, "device")
    await core.close()


def custom(tmp_path, monkeypatch, names, *, expired=False):
    cert, key = tmp_path / "custom.pem", tmp_path / "private.pem"
    private = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "192.168.1.2")])
    now = datetime.now(timezone.utc)
    leaf = (x509.CertificateBuilder().subject_name(subject).issuer_name(subject)
            .public_key(private.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(days=2))
            .not_valid_after(now + timedelta(days=-1 if expired else 10))
            .add_extension(x509.SubjectAlternativeName(names), critical=False)
            .sign(private, hashes.SHA256()))
    cert.write_bytes(leaf.public_bytes(serialization.Encoding.PEM))
    key.write_bytes(private.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                          serialization.NoEncryption()))
    monkeypatch.setenv("DROIDBOX_TLS_CERT", str(cert))
    monkeypatch.setenv("DROIDBOX_TLS_KEY", str(key))
    return cert, key


def test_custom_dns_and_ip_types_and_key(tmp_path, monkeypatch):
    from ipaddress import ip_address
    cert, key = custom(tmp_path, monkeypatch, [
        x509.DNSName("192.168.1.2"), x509.DNSName("test.example.org"),
        x509.DNSName("*.lab.example.org"), x509.IPAddress(ip_address("192.168.1.3"))])
    for host in ("TEST.example.org", "one.lab.example.org", "192.168.1.3"):
        origin = "https://" + host
        assert cli.certificates(tmp_path, origin) == (cert, key)
        store = cli.Credentials(sqlite3.connect(":memory:"))
        assert store.pair_link(origin, cert, key).startswith("droidbox://pair?")
        store.db.close()
    for host in ("192.168.1.2", "two.one.lab.example.org", "lab.example.org", "test.example.com"):
        with pytest.raises(cli.TLSIdentityError, match="SAN"):
            cli.certificates(tmp_path, "https://" + host)
    key.write_bytes(b"not-a-secret")
    with pytest.raises(cli.TLSIdentityError) as exc:
        cli.certificates(tmp_path, "https://test.example.org")
    assert "not-a-secret" not in str(exc.value)
    custom(tmp_path, monkeypatch, [x509.DNSName("test.example.org")], expired=True)
    with pytest.raises(cli.TLSIdentityError, match="validity"):
        cli.certificates(tmp_path, "https://test.example.org")


async def test_replaced_leaf_rejected_on_refresh(tmp_path, monkeypatch):
    origin = "https://test.example.org"
    monkeypatch.setenv("DROIDBOX_AGENT_ORIGIN", origin)
    monkeypatch.setenv("DROIDBOX_PORT", "443")
    names = [x509.DNSName("test.example.org")]
    cert, key = custom(tmp_path, monkeypatch, names)
    core, _, _ = production()
    app = http.build(core, pairing=(origin, cert, key))
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://unix") as web:
        ticket = (await web.post("/pairing")).json()
        custom(tmp_path, monkeypatch, names)
        path = "/pairing/" + ticket["id"]
        for route in ("/pairing", path + "/refresh"):
            response = await web.post(route)
            assert response.status_code == 503
            assert response.json() == {"error": "tls_identity_invalid"}
        assert (await web.get(path)).json()["status"] == "pending"
        with pytest.raises(cli.TLSIdentityError, match="changed"):
            core.agents.store.pair_link(origin, cert, key)
    await core.close()
