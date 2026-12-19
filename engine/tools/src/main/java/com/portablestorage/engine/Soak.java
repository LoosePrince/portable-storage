package com.portablestorage.engine;

import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.WarehouseViews.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;

/** Ten synthetic viewers. Expected balances are a function of the snapshot sequence,
 * so reads can overlap writes without a second in-memory copy of the inventory. */
final class Soak {
    private static final int OWNERS = 10, PER_BATCH = 5;
    private final List<UUID> owners = IntStream.range(0, OWNERS).mapToObj(i -> new UUID(1, i)).toList();
    private final int rows;
    private final boolean churn = Boolean.getBoolean("warehouse.bench.churn");
    private final UUID world = UUID.randomUUID();
    private long initial;

    Soak(int rows) {
        if (rows < 64 || rows > 1_000_000 || rows % 2 != 0)
            throw new IllegalArgumentException("Use an even row count from 64 to 1000000 per warehouse");
        this.rows = rows;
    }

    // Even rows overlap across the whole group. Odd rows are unique to each owner.
    private long visits(int row, long batches) {
        long writes = batches * PER_BATCH;
        return writes / rows + (row < writes % rows ? 1 : 0);
    }

    private int number(int owner, int row, long batches) {
        int bank = churn && (visits(row, batches) & 1) != 0 ? OWNERS * rows : 0;
        return bank + (row % 2 == 0 ? 0 : owner * rows) + row;
    }

    private Variant variant(int owner, int row, long batches) {
        return Benchmark.variant(number(owner, row, batches));
    }

    private Balance expected(int owner, int row, long batches) {
        long visits = visits(row, batches);
        long touched = visits == 0 ? 0 : ((visits - 1) * rows + row) / PER_BATCH + 1;
        return new Balance(row + owner + 1L + visits, touched, row + 1L);
    }

    private void seed(WarehouseStore store) {
        for (int owner = 0; owner < OWNERS; owner++) {
            for (int first = 0; first < rows; first += 4096) {
                var changes = new ArrayList<Change>();
                for (int row = first; row < Math.min(rows, first + 4096); row++) {
                    Variant v = variant(owner, row, 0);
                    changes.add(new Change(new Key(owners.get(owner), v.fingerprint()), v,
                            Balance.EMPTY, expected(owner, row, 0)));
                }
                store.commit(store.sequence() + 1, new Batch(changes, Map.of(), Set.of()));
            }
        }
    }

    private Batch update(long batch) {
        var changes = new ArrayList<Change>(OWNERS * PER_BATCH);
        for (int owner = 0; owner < OWNERS; owner++) {
            for (int j = 0; j < PER_BATCH; j++) {
                int row = (int)((batch * PER_BATCH + j) % rows);
                var key = new Key(owners.get(owner), variant(owner, row, batch).fingerprint());
                var before = expected(owner, row, batch);
                var after = expected(owner, row, batch + 1);
                if (churn) {
                    var replacement = variant(owner, row, batch + 1);
                    changes.add(new Change(key, null, before, Balance.EMPTY));
                    changes.add(new Change(new Key(owners.get(owner), replacement.fingerprint()), replacement, Balance.EMPTY, after));
                } else {
                    changes.add(new Change(key, null, before, after));
                }
            }
        }
        return new Batch(changes, Map.of(), Set.of());
    }

    private int checkIdentity(long id, Variant v) {
        int number = ByteBuffer.wrap(v.payload().copy()).getInt();
        if (number < 0 || number >= rows * OWNERS * (churn ? 2 : 1) || v.fingerprint() != id)
            throw new IllegalStateException("Incorrect variant identity " + id);
        return number;
    }

    private void verifyPage(Query request, Page page) {
        long batch = page.sequence() - initial;
        if (batch < 0 || page.total() != (1 + request.members().size()) * (rows / 2)
                || page.offset() != request.offset() || page.lines().size() != 54)
            throw new IllegalStateException("Incorrect window at sequence " + page.sequence());
        Set<Long> seen = new HashSet<>();
        for (Line line : page.lines()) {
            int number = checkIdentity(line.id(), line.variant());
            int row = number % rows;
            long sum = 0;
            for (UUID member : request.members()) {
                int owner = (int)member.getLeastSignificantBits();
                if (number == number(owner, row, batch)) sum += expected(owner, row, batch).amount();
            }
            if (!seen.add(line.id()) || sum == 0 || sum != line.balance().amount())
                throw new IllegalStateException("Incorrect quantity for " + number + " at sequence " + page.sequence()
                        + ", expected " + sum + " got " + line.balance().amount());
        }
    }

    private void verifyFile(Path db, long batches) {
        try (var store = MvWarehouseStore.inspect(db); var view = store.snapshot()) {
            if (!world.equals(store.world()) || store.interrupted() || view.sequence() != initial + batches
                    || !view.owners().equals(Set.copyOf(owners))) throw new IllegalStateException("Invalid saved state");
            for (int owner = 0; owner < OWNERS; owner++) {
                var entries = view.entries(owners.get(owner), 0);
                var seen = new BitSet(rows);
                while (entries.hasNext()) {
                    var e = entries.next();
                    var v = view.variant(e.key().id());
                    int row = checkIdentity(e.key().id(), v) % rows;
                    if (seen.get(row) || !variant(owner, row, batches).equals(v) || !expected(owner, row, batches).equals(e.balance()))
                        throw new IllegalStateException("Reopen mismatch " + e.key());
                    seen.set(row);
                }
                if (seen.cardinality() != rows) throw new IllegalStateException("Missing saved balances");
            }
            Benchmark.space("verified", store, false);
        }
    }

    // Fixed memory regardless of run duration. Last bucket includes all latencies >= 60 s.
    private static final class Latency {
        private final int[] millis = new int[60001];
        private int count;
        private long max;
        synchronized void record(long start) {
            long ns = System.nanoTime() - start;
            millis[(int)Math.min(millis.length - 1, (ns + 999999) / 1000000)]++;
            max = Math.max(max, ns);
            count++;
        }
        private int percentile(int pct) {
            int seen = 0;
            for (int i = 0; i < millis.length; i++) {
                seen += millis[i];
                if (seen * 100L >= count * (long)pct) return i;
            }
            throw new AssertionError();
        }
        synchronized void print(String label) {
            System.out.printf(Locale.ROOT, "%s n=%d p95Ms=%d p99Ms=%d maxMs=%.3f%n", label, count,
                    percentile(95), percentile(99), max / 1e6);
        }
    }

    private long exercise(Path db, int seconds) throws Exception {
        var store = MvWarehouseStore.open(db, world);
        var random = new Random(83);
        var writes = new Latency();
        var shared = new Latency();
        var solo = new Latency();
        var active = new HashMap<UUID, CompletableFuture<Void>>();
        int changesPerBatch = OWNERS * PER_BATCH * (churn ? 2 : 1);
        long batch = 0;
        try (var engine = new WarehouseEngine(store, null)) {
            long start = System.nanoTime();
            long duration = TimeUnit.SECONDS.toNanos(seconds);
            long next = start;
            long report = start;
            while (System.nanoTime() - start < duration) {
                // At most one outstanding query per viewer, alternating independent and shared pages.
                int viewer = (int)(batch % OWNERS);
                UUID id = owners.get(viewer);
                var previous = active.get(id);
                if (previous == null || previous.isDone()) {
                    if (previous != null) previous.join();
                    boolean group = ((batch / OWNERS + viewer) & 1) == 0;
                    var members = group ? owners : List.of(id);
                    int size = (1 + members.size()) * (rows / 2);
                    int mode = group ? 0 : (int)(batch / (OWNERS * 2) % 4);
                    var request = new Query(id, members, Set.of(), mode, mode != 0, "", false, false,
                            random.nextInt(size - 53), 54, List.of(), List.of());
                    long sent = System.nanoTime();
                    active.put(id, engine.query(request, (p,s) -> p).thenAccept(page -> {
                        (group ? shared : solo).record(sent);
                        verifyPage(request, page);
                    }));
                }
                var change = update(batch);
                long sent = System.nanoTime();
                long seq = engine.submit(change).get(60, TimeUnit.SECONDS);
                writes.record(sent);
                if (seq != initial + ++batch) throw new IllegalStateException("Unexpected commit sequence");
                long now = System.nanoTime();
                if (now - report >= TimeUnit.SECONDS.toNanos(10) || batch == 1) {
                    var runtime = Runtime.getRuntime();
                    System.out.printf(Locale.ROOT, "elapsed=%.1fs changes=%d dbBytes=%d rankBytes=%d usedHeap=%d%n",
                            (now - start) / 1e9, batch * changesPerBatch, Files.size(db), engine.temporaryRankBytes(),
                            runtime.totalMemory() - runtime.freeMemory());
                    report = now;
                }
                next = Math.max(next + 50_000_000L, now);
                TimeUnit.NANOSECONDS.sleep(next - System.nanoTime());
            }
            CompletableFuture.allOf(active.values().toArray(CompletableFuture[]::new)).get(120, TimeUnit.SECONDS);
            writes.print("write" + changesPerBatch + "+sync"); solo.print("solo"); shared.print("shared");
            System.out.printf("batches=%d mutations=%d rankBytes=%d%n", batch, batch * changesPerBatch, engine.temporaryRankBytes());
        }
        return batch;
    }

    void run(int seconds) throws Exception {
        if (seconds <= 0) throw new IllegalArgumentException("Duration must be positive");
        Path root = Files.createTempDirectory("warehouse-soak-");
        Path db = root.resolve("test.mv");
        try {
            initial = MvWarehouseStore.importOffline(db, world, this::seed);
            long before = Files.size(db);
            MvWarehouseStore.compactImport(db);
            System.out.printf("stagedBytes=%d activeBytes=%d%n", before, Files.size(db));
            long batches = exercise(db, seconds);
            verifyFile(db, batches);
            if (Boolean.getBoolean("warehouse.bench.pack")) {
                Path packed = root.resolve("packed.mv");
                try {
                    MvWarehouseStore.pack(db, packed);
                    System.out.printf("packedBytes=%d%n", Files.size(packed));
                    verifyFile(packed, batches);
                } finally {
                    Files.deleteIfExists(packed);
                }
            }
        } finally {
            Files.deleteIfExists(db);
            Files.deleteIfExists(root);
        }
    }
}
