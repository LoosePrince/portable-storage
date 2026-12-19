package com.portablestorage.engine;

import java.util.*;
import com.portablestorage.engine.Stock.*;

/** One writer, multiple independently releasable consistent snapshots. */
public interface WarehouseStore extends AutoCloseable {
    UUID world();
    long sequence();
    boolean interrupted();
    void commit(long nextSequence, Batch batch);
    Snapshot snapshot();
    void close();
    void abort();

    record Entry(Key key, Balance balance) {}
    interface Snapshot extends AutoCloseable {
        long sequence();
        Variant variant(long id);
        record Fields(String item, String name, List<String> lore) {}
        default Fields fields(long id) {
            Variant v = variant(id);
            return new Fields(v.item(),v.name(),v.lore());
        }
        Balance balance(Key key);
        Iterator<Entry> entries(UUID owner, long fromId);
        /** First page starts at rank 0. A food lookup orders by amount, others by insertion order. */
        default List<Entry> candidates(UUID owner, String item, boolean food, boolean descending, int offset, int limit) {
            throw new UnsupportedOperationException("Candidate index not available");
        }
        record Ranked(int total, long[] ids) {}
        default int sortedPosition(UUID owner, int mode, boolean ascending, long id, Variant variant,
                                   Balance balance, java.math.BigInteger exactAmount) { return -1; }
        default Ranked sorted(UUID owner,int mode,boolean ascending,int offset,int limit) { return null; }
        default Ranked byAmount(UUID owner,int offset,int limit){return null;}
        /** Number of ordinary rows strictly before this row in the default ordering. */
        default int amountPosition(UUID owner, long id, Variant variant, Balance balance) { return -1; }
        /** Partition the quantity index without reading ordinary item payloads. */
        default BitSet amountPins(UUID owner, Set<String> pins, java.util.function.BooleanSupplier cancelled) { return null; }
        /** A bounded prefix may satisfy a first page entirely from the pinned partition. */
        default long[] firstPinned(UUID owner, Set<String> pins, int count) { return null; }
        default long[] amountIds(UUID owner, int[] positions) { throw new UnsupportedOperationException(); }
        @FunctionalInterface
        interface FieldFilter {
            /** The read-only UTF-8 view is valid for this call only. */
            boolean test(java.nio.ByteBuffer text, int offset, int length);
        }
        /** Null indicates an older store or too many hits for the bounded candidate buffer. */
        default long[] textCandidates(String literal, FieldFilter filter, int limit,
                                      java.util.function.BooleanSupplier cancelled) { return null; }
        default List<String> commonFields() { return List.of(); }
        default Iterator<Long> exact(UUID owner,String term){return null;}
        Iterator<Long> ids();
        Set<UUID> owners();
        Bytes metadata(UUID owner);
        default long resolve(Variant value) {
            long id = value.fingerprint();
            for (;;) {
                Variant v = variant(id);
                if (v == null || value.sameKey(v)) return id;
                id = id == Long.MAX_VALUE ? 1 : id + 1;
            }
        }
        void close();
    }
}
