"""Check Room's drawer query against the old visibility rule on synthetic data."""
import argparse
from pathlib import Path
import re
import sqlite3
from statistics import median
from time import perf_counter


DB = Path(__file__).resolve().parents[2] / "src/android/app/src/main/java/com/rikkaminis/app/data/db"
OLD = "SELECT session_id, COUNT(*) FROM messages GROUP BY session_id"


def drawer_query():
    source = (DB / "ChatDao.kt").read_text(encoding="utf-8")
    query = source.split("const val SESSION_IDS_WITH_MESSAGES_SQL =", 1)[1].split("\n\n", 1)[0]
    return "".join(re.findall(r'"([^"]*)"', query))


def elapsed(db, sql):
    times = []
    for _ in range(21):
        start = perf_counter()
        db.execute(sql).fetchall()
        times.append((perf_counter() - start) * 1000)
    return median(times)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--benchmark", action="store_true")
    args = parser.parse_args()
    query = drawer_query()
    db = sqlite3.connect(":memory:")
    db.executescript("""
        PRAGMA foreign_keys = ON;
        CREATE TABLE sessions(id TEXT PRIMARY KEY, last_message TEXT);
        CREATE TABLE messages(
            session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
            sort_order INTEGER NOT NULL
        );
        CREATE UNIQUE INDEX by_session ON messages(session_id, sort_order);
    """)
    plan = [row[3] for row in db.execute("EXPLAIN QUERY PLAN " + query)]
    if not any("SEARCH" in step and "by_session" in step for step in plan):
        raise AssertionError(plan)

    def check(stage, members):
        expected = sorted(members)
        counted = sorted(sid for sid, count in db.execute(OLD) if count > 0)
        actual = sorted(sid for sid, in db.execute(query))
        if counted != expected or actual != expected:
            raise AssertionError(f"{stage}: session IDs or multiplicities changed")

    check("empty database", [])
    for populated, n in ((100, 1), (900, 5), (900, 100)):
        db.execute("DELETE FROM sessions")
        db.executemany("INSERT INTO sessions(id) VALUES (?)", ((str(i),) for i in range(1000)))
        check("empty sessions", [])
        members = {str(i) for i in range(populated)}
        db.executemany("INSERT INTO messages VALUES (?, ?)",
                       ((str(i), j) for i in range(populated) for j in range(n)))
        check("initial messages", members)
        if args.benchmark:
            print(f"{populated}/1000 sessions, {populated*n} messages, "
                  f"median ms: count={elapsed(db, OLD):.3f}, "
                  f"exists={elapsed(db, query):.3f}")

        # A preview can make a drawer row visible, but cannot confer message membership.
        db.execute("UPDATE sessions SET last_message = 'preview' WHERE id IN ('0', '999')")
        check("preview on populated and empty sessions", members)
        db.execute("DELETE FROM messages WHERE session_id = '0' AND sort_order > 0")
        check("one message remaining", members)
        db.execute("DELETE FROM messages WHERE session_id = '0' AND sort_order = 0")
        members.remove('0')
        check("last message deleted, preview remains", members)
        db.execute("DELETE FROM sessions WHERE id = '1'")
        members.remove('1')
        check("cascading session deletion", members)
    print("PASS drawer membership and indexed lookup")


if __name__ == "__main__":
    main()
