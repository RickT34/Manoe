"""Local-only provisioning. No HTTP route can mint pairing or MCP credentials."""

import argparse
import hashlib
import ipaddress
import os
import secrets
import sqlite3
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import urlencode, urlsplit

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec


def digest(value):
    return hashlib.sha256(value.encode()).digest()


def origin_host(origin):
    u = urlsplit(origin)
    if (u.scheme != "https" or not u.hostname or u.username is not None or u.path
            or u.query or u.fragment or u.port == 0 or origin != "https://" + u.netloc
            or any(c.isspace() or c in "\\%" for c in origin)):
        raise ValueError("expected HTTPS origin without path")
    return u.hostname


def certificates(directory, origin):
    host = origin_host(origin)
    cert, key = os.getenv("DROIDBOX_TLS_CERT"), os.getenv("DROIDBOX_TLS_KEY")
    if bool(cert) != bool(key):
        raise ValueError("provide both TLS files")
    if cert:
        return Path(cert), Path(key)
    cert, key = directory / "agent.crt", directory / "agent.key"
    if cert.exists() or key.exists():
        if not cert.is_file() or not key.is_file():
            raise ValueError("incomplete TLS configuration")
        return cert, key
    try:
        name = x509.IPAddress(ipaddress.ip_address(host))
    except ValueError:
        name = x509.DNSName(host)
    private = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "DroidBox")])
    now = datetime.now(timezone.utc)
    leaf = (x509.CertificateBuilder().subject_name(subject).issuer_name(subject)
            .public_key(private.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(minutes=5)).not_valid_after(now + timedelta(days=365))
            .add_extension(x509.SubjectAlternativeName([
                name, x509.IPAddress(ipaddress.ip_address("127.0.0.1")), x509.DNSName("localhost")
            ]), critical=False).sign(private, hashes.SHA256()))
    with os.fdopen(os.open(key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as f:
        f.write(private.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                      serialization.NoEncryption()))
    cert.write_bytes(leaf.public_bytes(serialization.Encoding.PEM))
    return cert, key


class Credentials:
    def __init__(self, db):
        self.db = db
        db.executescript("""
            CREATE TABLE IF NOT EXISTS pairing (code BLOB PRIMARY KEY, expires REAL NOT NULL);
            CREATE TABLE IF NOT EXISTS agent_devices (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, token BLOB NOT NULL UNIQUE,
                enabled INTEGER NOT NULL DEFAULT 1);
            CREATE TABLE IF NOT EXISTS mcp_secret (slot INTEGER PRIMARY KEY, hash BLOB NOT NULL);
        """)

    def pair_link(self, origin, cert):
        origin_host(origin)
        pin = x509.load_pem_x509_certificate(cert.read_bytes()).fingerprint(hashes.SHA256()).hex()
        code = secrets.token_urlsafe(32)
        with self.db:
            self.db.execute("DELETE FROM pairing WHERE expires<=?", (time.time(),))
            self.db.execute("INSERT INTO pairing VALUES (?,?)", (digest(code), time.time()+120))
        return "droidbox://pair?" + urlencode(dict(url=origin, pin=pin, code=code))

    def redeem(self, code, name):
        with self.db:
            consumed = self.db.execute("DELETE FROM pairing WHERE code=? AND expires>?",
                                       (digest(code), time.time()))
            if not consumed.rowcount:
                return None
            device_id, token = "agent_" + secrets.token_hex(16), secrets.token_urlsafe(32)
            self.db.execute("INSERT INTO agent_devices(id,name,token) VALUES (?,?,?)",
                            (device_id, name, digest(token)))
            return {"device_id": device_id, "token": token}

    def rotate(self):
        token = secrets.token_urlsafe(32)
        with self.db:
            self.db.execute("INSERT OR REPLACE INTO mcp_secret VALUES (1,?)", (digest(token),))
        return token

    def revoke(self, device_id):
        with self.db:
            return self.db.execute("DELETE FROM agent_devices WHERE id=?", (device_id,)).rowcount


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["pair", "mcp-token", "revoke"])
    parser.add_argument("device_id", nargs="?")
    args = parser.parse_args()
    origin = os.environ.get("DROIDBOX_AGENT_ORIGIN")
    if not origin:
        parser.error("Agent mode disabled")
    os.umask(0o077)
    directory = Path(os.environ.get("DROIDBOX_DATA", "/data"))
    store = Credentials(sqlite3.connect(directory / "devices.sqlite3"))
    if args.action == "pair":
        cert, _ = certificates(directory, origin)
        print(store.pair_link(origin, cert))
    elif args.action == "mcp-token":
        print(store.rotate())
    elif not store.revoke(args.device_id):
        parser.error("unknown agent")


if __name__ == "__main__":
    main()
