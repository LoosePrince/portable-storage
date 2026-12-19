package com.portablestorage.engine;

import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.WarehouseStore.Snapshot;
import com.portablestorage.engine.query.SortKey;
import java.math.BigInteger;
import java.util.*;

/** Stable partition of the persistent amount order. One bit per rank and a count per word. */
final class AmountPins {
    final UUID owner;
    final Set<String> pins;
    long sequence;
    private int size;
    private long[] words, scratch;
    private int[] prefix;
    private final Map<Long,Balance> before = new HashMap<>();

    AmountPins(UUID owner, Set<String> pins, long sequence, int size, BitSet bits) {
        this.owner = owner;
        this.pins = pins;
        this.sequence = sequence;
        reset(size, bits.toLongArray());
    }

    private void reset(int size, long[] data) {
        this.size = size;
        words = data;
        if (prefix == null || prefix.length <= words.length) prefix = new int[words.length + 1];
        for (int i = 0; i < words.length; i++) prefix[i+1] = prefix[i] + Long.bitCount(words[i]);
    }

    private int pinned() { return prefix[words.length]; }

    int position(int raw, boolean pin) {
        int i = raw >>> 6;
        int preceding = i >= words.length ? pinned() : prefix[i] + Long.bitCount(words[i] & ((1L << raw) - 1));
        return pin ? preceding : pinned() + raw - preceding;
    }

    int raw(int rank) {
        boolean pin = rank < pinned();
        int target = pin ? rank : rank - pinned();
        int lo = 0, hi = words.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            int count = pin ? prefix[mid+1] : (mid+1)*64 - prefix[mid+1];
            if (target < count) hi = mid;
            else lo = mid + 1;
        }
        if (lo == words.length) return target + pinned();
        long candidates = pin ? words[lo] : ~words[lo];
        int skip = target - (pin ? prefix[lo] : lo*64 - prefix[lo]);
        while (skip-- > 0) candidates &= candidates - 1;
        return lo*64 + Long.numberOfTrailingZeros(candidates);
    }

    boolean changed(long next, Batch batch) {
        if (next != sequence + 1 || batch.clear().contains(owner)) return false;
        sequence = next;
        for (Change c : batch.changes()) {
            if (!c.key().owner().equals(owner)) continue;
            if (c.before().amount() == c.after().amount() && c.before().ordinal() == c.after().ordinal()) continue;
            before.putIfAbsent(c.key().id(), c.before());
            if (before.size() > 1024) return false;
        }
        return true;
    }

    private record Move(byte[] key, int position, boolean pin) {}
    private Move move(Snapshot view, long id, Variant v, Balance b) {
        byte[] key = SortKey.encode(0, false, false, BigInteger.valueOf(b.amount()), b.touched(),
                v.item(), v.name(), b.ordinal(), id);
        return new Move(key, view.amountPosition(owner,id,v,b), pins.contains(v.item()));
    }

    /** Compare old and new positions against the same sorted stream of unchanged rows. */
    boolean update(Snapshot view, int count) {
        if (before.isEmpty()) return size == count;
        var removed = new ArrayList<Move>();
        var added = new ArrayList<Move>();
        for (var entry : before.entrySet()) {
            long id = entry.getKey();
            Balance old = entry.getValue(), now = view.balance(new Key(owner,id));
            if (old.amount() == now.amount() && old.ordinal() == now.ordinal()) continue;
            Variant v = view.variant(id);
            if (v == null || v.kind() != Kind.ITEM) continue;
            if (old.amount() > 0) removed.add(move(view,id,v,old));
            if (now.amount() > 0) added.add(move(view,id,v,now));
        }
        if (size - removed.size() + added.size() != count) return false;
        Comparator<Move> order = (a,b) -> Arrays.compareUnsigned(a.key,b.key);
        removed.sort(order);
        added.sort(order);
        int[] deletes = new int[removed.size()];
        for (int i = 0, j = 0; i < removed.size(); i++) {
            Move old = removed.get(i);
            while (j < added.size() && order.compare(added.get(j),old) < 0) j++;
            deletes[i] = old.position - j + i;
        }
        int required = (int)((count + 63L) >>> 6);
        if (scratch == null || scratch.length < required || scratch.length > required + 128)
            scratch = new long[required + 16];
        else Arrays.fill(scratch,0L);
        long[] result = scratch;
        int src = 0, dst = 0, del = 0, add = 0;
        while (dst < count) {
            if (del < deletes.length && src == deletes[del]) { src++; del++; continue; }
            if (add < added.size() && dst == added.get(add).position) {
                if (added.get(add++).pin) result[dst >>> 6] |= 1L << dst;
                dst++;
                continue;
            }
            int n = Math.min(64 - (src & 63), 64 - (dst & 63));
            n = Math.min(n, count - dst);
            if (del < deletes.length) n = Math.min(n, deletes[del] - src);
            if (add < added.size()) n = Math.min(n, added.get(add).position - dst);
            if (n <= 0 || src + n > size) return false;
            if ((src >>> 6) < words.length) {
                long bits = (words[src >>> 6] >>> src) & (-1L >>> (64 - n));
                result[dst >>> 6] |= bits << dst;
            }
            src += n;
            dst += n;
        }
        before.clear();
        scratch = words;
        reset(count,result);
        return true;
    }
}
