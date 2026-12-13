#!/usr/bin/env python3
"""Seed a pulled AndroidAIHarness Room DB for device smoke tests.

Usage:
  python scripts/seed-device-db.py <db-path> [--inspect]

This is a test utility, not production code: it writes provider/model/session rows
directly so chat can be verified on a device without fighting the soft keyboard.
"""

import sqlite3
import sys
import time
import uuid


def inspect(db):
    con = sqlite3.connect(db)
    try:
        tables = [
            r[0]
            for r in con.execute(
                "select name from sqlite_master where type='table' order by name"
            )
        ]
        for table in tables:
            cols = [r[1] for r in con.execute(f"PRAGMA table_info({table})")]
            count = con.execute(f"select count(*) from {table}").fetchone()[0]
            print(f"{table} ({count}): {', '.join(cols)}")
    finally:
        con.close()


def seed(db):
    now = int(time.time() * 1000)
    provider_id = "p-device-ollama"
    model_id = "m-device-q35"
    session_id = "s-device-chat"
    con = sqlite3.connect(db)
    try:
        con.execute("PRAGMA foreign_keys=ON")
        con.execute(
            "insert or ignore into providers"
            "(id,name,api_type,base_url,key_ref,headers_json,created_at) "
            "values(?,?,?,?,?,?,?)",
            (
                provider_id,
                "LocalOllama",
                "openai",
                "http://127.0.0.1:11434/v1",
                None,
                "{}",
                now,
            ),
        )
        con.execute(
            "insert or ignore into models"
            "(id,provider_id,model_id,display_name,capabilities_json,user_overrides_json,"
            "enabled,added_at) values(?,?,?,?,?,?,?,?)",
            (
                model_id,
                provider_id,
                "Q3.5-9B:latest",
                "Qwen3.5 9B",
                '{"tools":true,"thinking":{"form":"NONE","levels":[],"defaultLevel":"MEDIUM"},"source":"USER_MANUAL"}',
                "{}",
                1,
                now,
            ),
        )
        con.execute(
            "insert or ignore into sessions"
            "(id,assistant_id,title,model_ref,settings_json,pinned,created_at,updated_at) "
            "values(?,?,?,?,?,?,?,?)",
            (
                session_id,
                None,
                "真机聊天验证",
                model_id,
                "{}",
                0,
                now,
                now,
            ),
        )
        con.commit()
        print(f"seeded provider={provider_id} model={model_id} session={session_id}")
    finally:
        con.close()


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)
    path = sys.argv[1]
    if "--inspect" in sys.argv:
        inspect(path)
    else:
        seed(path)
        inspect(path)
