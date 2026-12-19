"""SQLite window experiment for the storage proposal. Uses only disposable synthetic data.

Run with Python 3.11+ and SQLite with FTS5 trigram support. No Minecraft files required.
"""
from bisect import bisect_right
from math import ceil
from pathlib import Path
from random import Random
import sqlite3
import sys
from tempfile import TemporaryDirectory
from time import perf_counter

N, BLOCK, WINDOW = 1_000_000, 512, 54
ORDER = 'quantity, kind, ordinal'  # ordinal equals v in this single-scope fixture
SCAN = f'SELECT {ORDER} FROM entry WHERE scope=1 ORDER BY {ORDER} LIMIT ? OFFSET ?'
SEEK = (f'SELECT {ORDER} FROM entry WHERE scope=1 AND ({ORDER}) >= (?,?,?) '
        f'ORDER BY {ORDER} LIMIT ? OFFSET ?')


class Directory:
    """Lower bounds and a Fenwick tree. Fixed fences suffice for this short write test."""
    def __init__(self, db):
        self.fences = [key for i, key in enumerate(db.execute(SCAN, (-1, 0))) if i % BLOCK == 0]
        self.fences[0] = (0, 0, 0)
        self.counts = [0] * (1 + len(self.fences))
        for i, key in enumerate(self.fences):
            self.add(key, min(BLOCK, N - i * BLOCK))

    def add(self, key, delta):
        i = bisect_right(self.fences, key)
        while i < len(self.counts):
            self.counts[i] += delta
            i += i & -i

    def locate(self, offset):
        i = 0
        step = 1 << (len(self.fences).bit_length() - 1)
        while step:
            j = i + step
            if j < len(self.counts) and self.counts[j] <= offset:
                offset -= self.counts[j]
                i = j
            step >>= 1
        return (*self.fences[i], WINDOW, offset)


def measure(label, workload, function):
    times = []
    for arg in workload:
        start = perf_counter()
        function(arg)
        times.append((perf_counter() - start) * 1000)
    report(label, times)


def report(label, times):
    times.sort()
    print(f'{label:<34} n={len(times):3}  p50={times[ceil(len(times)*.50)-1]:9.4f} ms'
          f'  p95={times[ceil(len(times)*.95)-1]:9.4f} ms  max={times[-1]:9.4f} ms')


def check_orders(db):
    # Only the primary sort direction changes. A reversed scan would also reverse ties.
    for primary in ('quantity', 'kind', 'changed', 'name'):
        tie = 'ordinal' if primary == 'kind' else 'kind,ordinal'
        fields = f'{primary},{tie}'
        for direction in ('ASC', 'DESC'):
            order = f'{primary} {direction},{tie}'
            query = f'SELECT {fields} FROM entry WHERE scope=1'
            for offset in (0, 899_999, N - WINDOW - 1):
                expected = db.execute(f'{query} ORDER BY {order} LIMIT ? OFFSET ?',
                                      (WINDOW + 1, offset)).fetchall()
                cursor = expected[0]
                placeholders = ','.join('?' * (len(cursor) - 1))
                same = db.execute(f'''{query} AND {primary}=? AND ({tie})>({placeholders})
                                      ORDER BY {tie} LIMIT ?''', (*cursor, WINDOW)).fetchall()
                op = '<' if direction == 'DESC' else '>'
                if len(same) < WINDOW:
                    same += db.execute(f'''{query} AND {primary}{op}? ORDER BY {order} LIMIT ?''',
                                       (cursor[0], WINDOW-len(same))).fetchall()
                assert same == expected[1:], (order, offset)
    print('all 8 sort orders agree with OFFSET after updates')


def run(db):
    print(sys.version.split()[0], 'SQLite', sqlite3.sqlite_version, 'N', N)
    assert db.execute('PRAGMA journal_mode=WAL').fetchone()[0] == 'wal'
    db.executescript('''
        PRAGMA synchronous=FULL;
        PRAGMA cache_size=-32768;
        PRAGMA temp_store=FILE;
        PRAGMA mmap_size=0;
        CREATE TABLE entry(v INTEGER PRIMARY KEY, scope INTEGER, quantity INTEGER,
                           kind INTEGER, changed INTEGER, name TEXT, ordinal INTEGER);
        CREATE TABLE payload(v INTEGER PRIMARY KEY, data BLOB);
    ''')

    def insert(base, count, with_fts=False):
        bounds = (base, base + count)
        with db:
            db.execute('''WITH RECURSIVE ids(v) AS (
                SELECT ?+1 UNION ALL SELECT v+1 FROM ids WHERE v<?),
                rows AS (SELECT v, ((v * 1103515245 + 12345) >> 16) & 15 AS kind FROM ids)
                INSERT INTO entry SELECT v,1,
                CASE WHEN kind IN (0,1,2,5,6,8,15) THEN 1+((v * 48271 >> 10) & 63) ELSE 1 END,
                kind, 1800000000000+v/64, printf('debug item%02d #%d',kind,v), v FROM rows''', bounds)
            db.execute('''INSERT INTO payload SELECT v, CAST(printf('%016x%0144x',v,v) AS BLOB)
                          FROM entry WHERE v>? AND v<=?''', bounds)
            if with_fts:
                db.execute('INSERT INTO names(rowid,name) SELECT v,name FROM entry WHERE v>? AND v<=?', bounds)

    start = perf_counter()
    for base in range(0, N, 10_000):
        insert(base, 10_000)
    print(f'base load {perf_counter()-start:.3f} s')
    start = perf_counter()
    for primary in ('quantity', 'kind', 'changed', 'name'):
        tie = 'ordinal' if primary == 'kind' else 'kind,ordinal'
        for direction in ('ASC', 'DESC'):
            db.execute(f'CREATE INDEX ix_{primary}_{direction} ON entry(scope,{primary} {direction},{tie})')
    print(f'build 8 directional indexes {perf_counter()-start:.3f} s')
    page_size = db.execute('PRAGMA page_size').fetchone()[0]
    def size():
        return db.execute('PRAGMA page_count').fetchone()[0] * page_size / 2**20
    base_size = size()
    print(f'database incl. payloads and indexes {base_size:.2f} MiB (excludes WAL)')
    print('seek plan', db.execute('EXPLAIN QUERY PLAN ' + SEEK, (1, 1, 1, WINDOW, 0)).fetchall())
    start = perf_counter()
    directory = Directory(db)
    print(f'{len(directory.fences)} amount ranges in {perf_counter()-start:.3f} s')
    rng = Random(263)
    deep = [rng.randrange(900_000, N-WINDOW+1) for _ in range(64)]
    def offset(pos):
        return db.execute(SCAN, (WINDOW, pos)).fetchall()
    def jump(pos):
        return db.execute(SEEK, directory.locate(pos)).fetchall()
    def hydrate(pos):
        ids = [row[2] for row in jump(pos)]
        return db.execute('SELECT v,data FROM payload WHERE v IN (' + ','.join('?' * WINDOW) + ')', ids).fetchall()
    def verify(positions):
        for pos in positions:
            assert offset(pos) == jump(pos), pos
    verify([0, BLOCK-1, BLOCK, N-WINDOW])
    measure('first page / keys', range(100), lambda _: offset(0))
    measure('deep OFFSET / keys', deep, offset)
    measure('deep rank + seek / keys', deep, jump)
    measure('deep rank + seek + payloads', deep, hydrate)
    measure('point / quantity by v', [rng.randint(1, N) for _ in range(500)],
            lambda v: db.execute('SELECT quantity FROM entry WHERE v=?', (v,)).fetchone())

    def change(batch):
        updates = []
        with db:
            for v in batch:
                q, k = db.execute('SELECT quantity,kind FROM entry WHERE v=?', (v,)).fetchone()
                db.execute('UPDATE entry SET quantity=quantity+1, changed=changed+50000 WHERE v=?', (v,))
                updates.append((q, k, v))
        for q, k, v in updates:
            directory.add((q, k, v), -1)
            directory.add((q+1, k, v), 1)
    batches = [rng.sample(range(1, N+1), 64) for _ in range(100)]
    measure('64 changes / auto checkpoint', batches, change)
    db.execute('PRAGMA wal_checkpoint(TRUNCATE)').fetchall()
    db.execute('PRAGMA wal_autocheckpoint=0')
    writes, checkpoints = [], []
    for i, batch in enumerate(batches, 1):
        start = perf_counter()
        change(batch)
        writes.append((perf_counter() - start) * 1000)
        if i % 5 == 0:
            start = perf_counter()
            db.execute('PRAGMA wal_checkpoint(PASSIVE)').fetchall()
            checkpoints.append((perf_counter() - start) * 1000)
    report('64 changes / separate checkpoint', writes)
    report('PASSIVE checkpoint (serial)', checkpoints)
    db.execute('PRAGMA wal_autocheckpoint=1000')
    verify([0, BLOCK-1, BLOCK, N-WINDOW, *deep])
    print('post-write windows agree with OFFSET')
    check_orders(db)

    start = perf_counter()
    with db:
        db.execute("CREATE VIRTUAL TABLE names USING fts5(name, content='entry', content_rowid='v', "
                   "tokenize='trigram', detail='none')")
        db.execute("INSERT INTO names(names) VALUES('rebuild')")
    print(f'name trigram build {perf_counter()-start:.3f} s, additional {size()-base_size:.2f} MiB')
    def linear(term):
        return db.execute(f'''SELECT {ORDER} FROM entry NOT INDEXED WHERE scope=1 AND instr(name,?)>0
                              ORDER BY {ORDER} LIMIT ?''', (term, WINDOW)).fetchall()
    def indexed(term):
        match = ' AND '.join('"' + term[i:i+3] + '"' for i in range(len(term)-2))
        return db.execute(f'''SELECT {ORDER} FROM names CROSS JOIN entry ON entry.v=names.rowid
                              WHERE names MATCH ? AND scope=1 AND instr(entry.name,?)>0
                              ORDER BY {ORDER} LIMIT ?''', (match, term, WINDOW)).fetchall()
    terms = [str(rng.randint(10000, 99999)) for _ in range(32)]
    reference = {}
    measure('5 digits / name scan + sort', terms, lambda t: reference.update({t: linear(t)}))
    for t in terms:
        assert indexed(t) == reference[t], t
    measure('5 digits / trigram + recheck', terms, indexed)
    def ordered(term):
        return db.execute(f'''SELECT {ORDER} FROM entry INDEXED BY ix_quantity_ASC
                              WHERE scope=1 AND instr(name,?)>0 ORDER BY {ORDER} LIMIT ?''',
                          (term, WINDOW)).fetchall()
    assert indexed('debug') == linear('debug') == ordered('debug')
    measure('all match / trigram + sort', ['debug'] * 5, indexed)
    measure('all match / ordered LIMIT', ['debug'] * 100, ordered)
    print('search windows agree with scan')
    # Append-only timing. No directory reads after this point.
    measure('64 new rows / 8 indexes + FTS', range(N, N + 6400, 64), lambda i: insert(i, 64, True))


if __name__ == '__main__':
    with TemporaryDirectory() as tmp:
        connection = sqlite3.connect(Path(tmp) / 'probe.db')
        try:
            run(connection)
        finally:
            connection.close()
