"""Shared pairing storage and local operator CLI."""

import argparse
import hashlib
import ipaddress
import os
import secrets
import ssl
import sqlite3
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import urlencode, urlsplit

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

from .public import origin as configured_origin


def digest(value):
    return hashlib.sha256(value.encode()).digest()


def origin_host(origin):
    u = urlsplit(origin)
    if (u.scheme != "https" or not u.hostname or u.username is not None or u.path
            or u.query or u.fragment or u.port == 0 or origin != "https://" + u.netloc
            or any(c.isspace() or c in "\\%" for c in origin)):
        raise ValueError("expected HTTPS origin without path")
    return u.hostname


class TLSIdentityError(ValueError):
    """Only emit fixed diagnostics. Paths and key material must not enter logs."""


def validate_identity(origin, cert, key):
    try:
        host = origin_host(origin)
        leaf = x509.load_pem_x509_certificate(cert.read_bytes())
        names = leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
        try:
            address = ipaddress.ip_address(host)
        except ValueError:
            dns = host.encode("idna").decode("ascii").lower()
            labels = dns.split(".")
            if not all(labels) or "*" in dns:
                raise TLSIdentityError("Invalid Agent hostname")
            allowed = {dns}
            if len(labels) >= 3:
                allowed.add("*." + ".".join(labels[1:]))
            matches = any(name.lower() in allowed for name in names.get_values_for_type(x509.DNSName))
        else:
            matches = address in names.get_values_for_type(x509.IPAddress)
        if not matches:
            raise TLSIdentityError("Agent TLS certificate SAN does not cover the configured origin")
        now = datetime.now(timezone.utc)
        if not leaf.not_valid_before_utc <= now or leaf.not_valid_after_utc <= now + timedelta(seconds=120):
            raise TLSIdentityError("Agent TLS certificate outside pairing validity window")
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, key, password=lambda: "")
        return leaf.fingerprint(hashes.SHA256()).hex()
    except TLSIdentityError:
        raise
    except (OSError, ValueError, x509.ExtensionNotFound, x509.DuplicateExtension):
        raise TLSIdentityError("Invalid Agent TLS certificate, SAN or private key") from None


def certificates(directory, origin):
    try:
        cert, key = _files(directory, origin)
    except (OSError, ValueError):
        raise TLSIdentityError("Invalid Agent origin or incomplete TLS configuration") from None
    validate_identity(origin, cert, key)
    return cert, key


def _files(directory, origin):
    host = origin_host(origin)
    cert, key = os.getenv("DROIDBOX_TLS_CERT"), os.getenv("DROIDBOX_TLS_KEY")
    if bool(cert) != bool(key):
        raise ValueError("provide both TLS files")
    if cert:
        return Path(cert), Path(key)
    cert, key = directory / "agent.crt", directory / "agent.key"
    if cert.exists() or key.exists() or cert.is_symlink() or key.is_symlink():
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
    with os.fdopen(os.open(cert, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as f:
        f.write(leaf.public_bytes(serialization.Encoding.PEM))
    return cert, key


class Credentials:
    def __init__(self, db):
        self.db = db
        db.executescript("""
            CREATE TABLE IF NOT EXISTS pairing (code BLOB PRIMARY KEY, expires REAL NOT NULL);
            CREATE TABLE IF NOT EXISTS web_pairings (
                id TEXT PRIMARY KEY, code BLOB UNIQUE NOT NULL, expires REAL NOT NULL, device_id TEXT);
            CREATE TABLE IF NOT EXISTS agent_history (
                id TEXT PRIMARY KEY, last_seen INTEGER NOT NULL, metadata TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS agent_devices (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, token BLOB NOT NULL UNIQUE,
                enabled INTEGER NOT NULL DEFAULT 1);
            CREATE TABLE IF NOT EXISTS mcp_secret (slot INTEGER PRIMARY KEY, hash BLOB NOT NULL);
            CREATE TABLE IF NOT EXISTS mcp_test_secret (
                slot INTEGER PRIMARY KEY CHECK(slot=1), hash BLOB NOT NULL, expires REAL NOT NULL);
            CREATE TABLE IF NOT EXISTS mcp_keys (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                prefix TEXT NOT NULL,
                hash BLOB NOT NULL UNIQUE,
                created_at INTEGER NOT NULL,
                last_used INTEGER,
                expires_at INTEGER
            );
            CREATE TABLE IF NOT EXISTS agent_tls (slot INTEGER PRIMARY KEY, pin TEXT NOT NULL);
        """)

    def check_migration(self):
        active = self.db.execute("SELECT pin FROM agent_tls WHERE slot=1").fetchone()
        if active and active[0] and self.db.execute("SELECT 1 FROM agent_devices LIMIT 1").fetchone():
            raise TLSIdentityError("Existing pinned devices: keep DROIDBOX_AGENT_ORIGIN or revoke them before migration")

    def record_identity(self, origin, cert, key):
        pin = validate_identity(origin, cert, key) if cert else ""
        with self.db:
            if not pin:
                self.check_migration()
            self.db.execute("INSERT OR REPLACE INTO agent_tls VALUES(1, ?)", (pin,))

    def pair_link(self, origin, cert, key=None):
        with self.db:
            return self._issue(origin, cert, key)["link"]

    def cleanup(self, now):
        self.db.execute("DELETE FROM pairing WHERE expires<=?", (now,))
        self.db.execute("DELETE FROM web_pairings WHERE expires<=?", (now - 3600,))

    def _issue(self, origin, cert, key, web=False):
        pin = validate_identity(origin, cert, key or cert.with_suffix(".key")) if cert else ""
        if not pin and (not origin or configured_origin(os.environ) != origin):
            raise TLSIdentityError("Pairing origin changed. Restart Core")
        active = self.db.execute("SELECT pin FROM agent_tls WHERE slot=1").fetchone()
        if active and active[0] != pin:
            raise TLSIdentityError("Agent certificate changed on disk. Restart Core before pairing")
        code = secrets.token_urlsafe(32)
        now = time.time()
        self.cleanup(now)
        expires = now + 120
        self.db.execute("INSERT INTO pairing VALUES (?,?)", (digest(code), expires))
        result = {"link": "droidbox://pair?" + urlencode(
            dict(url=origin, pin=pin, code=code) if pin else dict(url=origin, code=code))}
        if web:
            uid = secrets.token_hex(16)
            self.db.execute("INSERT INTO web_pairings VALUES (?,?,?,NULL)", (uid, digest(code), expires))
            result.update(id=uid, status="pending", expires_at=expires, server_time=now)
        return result

    def web_pair(self, origin, cert, key=None, *, previous=None):
        # Serialize refresh with redeem even when a separate CLI connection is active.
        with self.db:
            self.db.execute("BEGIN IMMEDIATE")
            if previous and not self._cancel(previous):
                return None
            return self._issue(origin, cert, key, web=True)

    def status(self, uid):
        row = self.db.execute("SELECT expires,device_id FROM web_pairings WHERE id=?", (uid,)).fetchone()
        if not row:
            return None
        expires, device_id = row
        now = time.time()
        if device_id:
            return dict(id=uid, status="paired", device_id=device_id)
        return dict(id=uid, status="pending" if expires > now else "expired",
                    expires_at=expires, server_time=now)

    def _cancel(self, uid):
        self.db.execute("""DELETE FROM pairing WHERE code IN
            (SELECT code FROM web_pairings WHERE id=? AND device_id IS NULL)""", (uid,))
        return self.db.execute("DELETE FROM web_pairings WHERE id=? AND device_id IS NULL",
                               (uid,)).rowcount

    def cancel(self, uid):
        with self.db:
            return self._cancel(uid)

    def redeem(self, code, name):
        with self.db:
            consumed = self.db.execute("DELETE FROM pairing WHERE code=? AND expires>?",
                                       (digest(code), time.time()))
            if not consumed.rowcount:
                return None
            device_id, token = "agent_" + secrets.token_hex(16), secrets.token_urlsafe(32)
            self.db.execute("INSERT INTO agent_devices(id,name,token) VALUES (?,?,?)",
                            (device_id, name, digest(token)))
            self.db.execute("UPDATE web_pairings SET device_id=? WHERE code=?", (device_id, digest(code)))
            return {"device_id": device_id, "token": token}

    def rotate(self):
        token = secrets.token_urlsafe(32)
        with self.db:
            self.db.execute("INSERT OR REPLACE INTO mcp_secret VALUES (1,?)", (digest(token),))
            self.db.execute("DELETE FROM mcp_test_secret")
        return token

    def issue_test_token(self):
        token = secrets.token_urlsafe(32)
        with self.db:
            self.db.execute("INSERT OR REPLACE INTO mcp_test_secret VALUES (1,?,?)",
                            (digest(token), time.time() + 600))
        return token

    def list_mcp_keys(self):
        now = int(time.time())
        rows = self.db.execute("""
            SELECT id, name, prefix, created_at, last_used, expires_at
            FROM mcp_keys ORDER BY created_at DESC, id DESC
        """).fetchall()
        return [
            dict(id=uid, name=name, prefix=prefix, created_at=created_at,
                 last_used=last_used, expires_at=expires_at,
                 expired=bool(expires_at is not None and expires_at <= now))
            for uid, name, prefix, created_at, last_used, expires_at in rows
        ]

    def create_mcp_key(self, name, ttl_seconds=None):
        if not isinstance(name, str) or not 1 <= len(name.strip()) <= 80 or not name.isprintable():
            raise ValueError("invalid key name")
        if ttl_seconds is not None and (type(ttl_seconds) is not int or not 60 <= ttl_seconds <= 31536000):
            raise ValueError("invalid key ttl")
        label = name.strip()
        now = int(time.time())
        expires_at = None if ttl_seconds is None else now + ttl_seconds
        uid = "mcp_" + secrets.token_hex(16)
        token = secrets.token_urlsafe(32)
        with self.db:
            count = self.db.execute("SELECT COUNT(*) FROM mcp_keys").fetchone()[0]
            if count >= 64:
                raise ValueError("too many keys")
            self.db.execute(
                "INSERT INTO mcp_keys(id,name,prefix,hash,created_at,last_used,expires_at) VALUES (?,?,?,?,?,NULL,?)",
                (uid, label, token[:8], digest(token), now, expires_at),
            )
        return dict(id=uid, name=label, prefix=token[:8], token=token,
                    created_at=now, last_used=None, expires_at=expires_at, expired=False)

    def revoke_mcp_key(self, key_id):
        with self.db:
            return self.db.execute("DELETE FROM mcp_keys WHERE id=?", (key_id,)).rowcount

    def allows_mcp(self, token):
        hashed = digest(token)
        now = time.time()
        if self.db.execute("""
            SELECT 1 FROM mcp_secret WHERE slot=1 AND hash=?
            UNION ALL
            SELECT 1 FROM mcp_test_secret WHERE hash=? AND expires>?
        """, (hashed, hashed, now)).fetchone() is not None:
            return True
        row = self.db.execute("""
            SELECT id, last_used FROM mcp_keys
            WHERE hash=? AND (expires_at IS NULL OR expires_at>?)
        """, (hashed, int(now))).fetchone()
        if row is None:
            return False
        key_id, last_used = row
        now_i = int(now)
        if last_used is None or now_i - last_used >= 60:
            with self.db:
                self.db.execute("UPDATE mcp_keys SET last_used=? WHERE id=?", (now_i, key_id))
        return True

    def revoke(self, device_id):
        with self.db:
            self.db.execute("DELETE FROM agent_history WHERE id=?", (device_id,))
            self.db.execute("DELETE FROM web_pairings WHERE device_id=?", (device_id,))
            return self.db.execute("DELETE FROM agent_devices WHERE id=?", (device_id,)).rowcount


def main():
    import json
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=[
        "pair", "mcp-token", "mcp-test-token", "revoke", "check-tls",
        "mcp-key-create", "mcp-key-list", "mcp-key-revoke",
    ])
    parser.add_argument("target", nargs="?")
    parser.add_argument("--name")
    parser.add_argument("--ttl", type=int)
    parser.add_argument("--json", action="store_true", dest="as_json")
    args = parser.parse_args()
    origin = configured_origin(os.environ)
    if not origin:
        parser.error("Agent mode disabled")
    os.umask(0o077)
    directory = Path(os.environ.get("DROIDBOX_DATA", "/data"))
    if args.action == "check-tls":
        if os.getenv("DROIDBOX_AGENT_ORIGIN"):
            certificates(directory, origin)
        elif (directory / "devices.sqlite3").is_file():
            Credentials(sqlite3.connect(directory / "devices.sqlite3")).check_migration()
        return
    directory.mkdir(parents=True, exist_ok=True)
    store = Credentials(sqlite3.connect(directory / "devices.sqlite3"))
    if args.action == "pair":
        cert, key = certificates(directory, origin) if os.getenv("DROIDBOX_AGENT_ORIGIN") else (None, None)
        print(store.pair_link(origin, cert, key))
    elif args.action == "mcp-token":
        print(store.rotate())
    elif args.action == "mcp-test-token":
        print(store.issue_test_token())
    elif args.action == "mcp-key-create":
        name = args.name or args.target
        if not name:
            parser.error("mcp-key-create requires --name <label>")
        created = store.create_mcp_key(name, args.ttl)
        if args.as_json:
            print(json.dumps({**created, "mcp_url": f"{origin}/mcp"}, ensure_ascii=False))
        else:
            print(created["token"])
    elif args.action == "mcp-key-list":
        rows = store.list_mcp_keys()
        if args.as_json:
            print(json.dumps({"keys": rows}, ensure_ascii=False))
        else:
            for row in rows:
                status = "expired" if row["expired"] else "active"
                print(f"{row['id']}\t{row['name']}\t{row['prefix']}...\t{status}")
    elif args.action == "mcp-key-revoke":
        if not args.target or not store.revoke_mcp_key(args.target):
            parser.error("unknown mcp key")
    elif not args.target or not store.revoke(args.target):
        parser.error("unknown agent")


if __name__ == "__main__":
    try:
        main()
    except ValueError as exc:
        import sys
        print(str(exc), file=sys.stderr)
        sys.exit(78)
