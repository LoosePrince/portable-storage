package com.portablestorage.engine;

import java.util.*;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Values crossing the host / storage boundary. No host objects or mutable byte arrays escape. */
public final class Stock {
    private Stock() {}
    public enum Kind { ITEM, FLUID, TOOL }

    public static final class Bytes {
        private final byte[] data;
        private final int hash;
        public Bytes(byte[] data) {
            if (data.length > 32 * 1024 * 1024) throw new IllegalArgumentException("Oversize record");
            this.data = data.clone();
            hash = Arrays.hashCode(data);
        }
        public byte[] copy() { return data.clone(); }
        public int length() { return data.length; }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof Bytes b && hash == b.hash && Arrays.equals(data, b.data);
        }
    }

    private static final ThreadLocal<MessageDigest> SHA = ThreadLocal.withInitial(() -> {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    });

    /** The payload must be canonical and self describing. Display text is not part of identity. */
    public record Variant(Kind kind, String item, String name, List<String> lore, Bytes payload, int dataVersion, boolean food) {
        public Variant {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(name);
            if (item.isEmpty() || payload.length() == 0) throw new IllegalArgumentException("Empty variant");
            lore = List.copyOf(lore);
        }
        public long fingerprint() {
            MessageDigest md = SHA.get();
            md.update((byte) kind.ordinal());
            long id = ByteBuffer.wrap(md.digest(payload.data)).getLong() & Long.MAX_VALUE;
            return id == 0 ? 1 : id;
        }
        public boolean sameKey(Variant other) { return kind == other.kind && payload.equals(other.payload); }
        public int weight() {
            long n = 256L + 2L * (name.length() + item.length()) + payload.length();
            for (String line : lore) n += 48L + 2L * line.length();
            return Math.toIntExact(n);
        }
    }

    public record Key(UUID owner, long id) implements Comparable<Key> {
        public Key {
            Objects.requireNonNull(owner);
            if (id < 0) throw new IllegalArgumentException("Negative id");
        }
        @Override public int compareTo(Key other) {
            int c = owner.compareTo(other.owner);
            return c == 0 ? Long.compare(id, other.id) : c;
        }
    }
    public record Balance(long amount, long touched, long ordinal) {
        public static final Balance EMPTY = new Balance(0, 0, 0);
        public Balance {
            if (amount < 0 || ordinal < 0) throw new IllegalArgumentException("Invalid balance");
        }
        public long acceptable(long requested, long limit) {
            long max = limit < 0 ? Long.MAX_VALUE : limit;
            return requested <= 0 || amount >= max ? 0 : Math.min(requested, max - amount);
        }
    }
    public record Change(Key key, Variant variant, Balance before, Balance after) {
        public Change {
            if (key.id == 0) throw new IllegalArgumentException("Reserved id");
            Objects.requireNonNull(before);
            Objects.requireNonNull(after);
        }
    }
    public record Batch(List<Change> changes, Map<UUID, Bytes> metadata, Set<UUID> clear) {
        public Batch {
            changes = List.copyOf(changes);
            metadata = Map.copyOf(metadata);
            clear = Set.copyOf(clear);
        }
        public long weight() {
            long n = 128L + 64L * clear.size();
            for (Change c : changes) n += 224L + (c.variant == null ? 0 : c.variant.weight());
            for (var b : metadata.values()) n += b.length() + 128L;
            return n;
        }
        public boolean empty() { return changes.isEmpty() && metadata.isEmpty() && clear.isEmpty(); }
    }
}
