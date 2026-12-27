"""Persistent device preferences and transport aliases."""

import sqlite3
from uuid import uuid4

from .adb import address
from .execution import Error


class Registry:
    def __init__(self, path, configured):
        self.db = sqlite3.connect(path)
        self.db.row_factory = sqlite3.Row
        self.db.executescript("""
            CREATE TABLE IF NOT EXISTS devices(
                id TEXT PRIMARY KEY, hardware TEXT UNIQUE,
                name TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1
            );
            CREATE TABLE IF NOT EXISTS aliases(
                serial TEXT PRIMARY KEY, device TEXT REFERENCES devices(id),
                source TEXT NOT NULL
            );
            UPDATE aliases SET source='removed' WHERE source='env';
        """)
        for serial in configured.replace(",", " ").split():
            self.add(address(serial), "env")

    def add(self, serial, source="web"):
        with self.db:
            self.db.execute("""
                INSERT INTO aliases(serial,source) VALUES(?,?)
                ON CONFLICT(serial) DO UPDATE SET source=excluded.source
                WHERE aliases.source!='env'
            """, (serial, source))
            return self.identify(serial, None)

    def remove(self, serial):
        with self.db:
            removed = self.db.execute("""
                UPDATE aliases SET source='removed' WHERE serial=? AND source='web'
            """, (serial,))
            if not removed.rowcount:
                raise Error("target is not Web-managed", 404)

    def identify(self, serial, hardware):
        with self.db:
            old = self.db.execute("""
                SELECT devices.* FROM aliases JOIN devices ON aliases.device=devices.id
                WHERE serial=?
            """, (serial,)).fetchone()
            known = self.db.execute("SELECT id FROM devices WHERE hardware=?", (hardware,)).fetchone()
            if known:
                device_id = known["id"]
            elif old and (not hardware or old["hardware"] in (None, hardware)):
                device_id = old["id"]
                if hardware and not old["hardware"]:
                    self.db.execute("UPDATE devices SET hardware=? WHERE id=?", (hardware, device_id))
            else:
                device_id = uuid4().hex
                self.db.execute("INSERT INTO devices(id,hardware) VALUES(?,?)", (device_id, hardware))
            self.db.execute("""
                INSERT INTO aliases VALUES(?,?,'adb')
                ON CONFLICT(serial) DO UPDATE SET device=excluded.device
            """, (serial, device_id))
            return device_id

    def aliases(self):
        return {row["serial"]: row["source"] for row in self.db.execute("SELECT * FROM aliases")}

    def devices(self):
        devices = {}
        for row in self.db.execute("""
            SELECT id,name,enabled,serial,source FROM devices JOIN aliases ON aliases.device=id
            WHERE source!='removed' ORDER BY aliases.rowid
        """):
            item = devices.setdefault(row["id"], {
                "id": row["id"], "name": row["name"] or row["serial"],
                "enabled": bool(row["enabled"]), "aliases": [], "removable": [],
            })
            item["aliases"].append(row["serial"])
            if row["source"] == "web":
                item["removable"].append(row["serial"])
        return devices

    def edit(self, device_id, name=None, enabled=None):
        with self.db:
            self.db.execute("""
                UPDATE devices SET name=coalesce(?, name),enabled=coalesce(?, enabled)
                WHERE id=?
            """, (name, enabled, device_id))
