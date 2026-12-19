package com.portablestorage.engine;

import com.portablestorage.engine.Stock.Variant;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import com.portablestorage.engine.WarehouseStore.Snapshot.FieldFilter;
import java.util.zip.CRC32C;
import org.h2.mvstore.MVMap;

/** Append-only text dictionary alongside immutable variant ids. Balances decide which hits are live. */
final class SearchBlocks {
    private static final int LIMIT = 512;
    private final MVMap<Long,byte[]> blocks, masks;
    private final long[] ids = new long[LIMIT];
    private final Map<String,Postings> fields = new LinkedHashMap<>();
    private int size, bytes;
    private boolean replacingTail;

    SearchBlocks(MVMap<Long,byte[]> blocks, MVMap<Long,byte[]> masks) {
        this.blocks = blocks;
        this.masks = masks;
        if (!blocks.isEmpty()) resumeTail(blocks.get(blocks.lastKey()));
    }

    // Group small commits, bounding the extra rewrite work per commit. The old tail
    // and its mask remain visible together to readers of earlier MVStore versions.
    private void resumeTail(byte[] data) {
        if (data.length > 4096) return;
        ByteBuffer input = checked(data,new CRC32C());
        int rows = input.getShort();
        if (rows < 1 || rows > LIMIT) throw new IllegalStateException("Invalid search block size");
        if (rows >= 64) return;
        for (int i=0;i<rows;i++) ids[i] = input.getLong();
        while (input.hasRemaining()) {
            int n = input.getInt();
            if (n < 0 || n > input.remaining()) throw new IllegalStateException("Invalid search field");
            String field = new String(data,input.position(),n,java.nio.charset.StandardCharsets.UTF_8);
            input.position(input.position()+n);
            int count = input.getShort();
            if (count < 1 || count > rows) throw new IllegalStateException("Invalid posting count");
            var postings = new Postings();
            for (int i=0;i<count;i++) {
                int index = input.getShort();
                if (index <= postings.last || index >= rows) throw new IllegalStateException("Invalid search posting");
                postings.add(index);
            }
            fields.put(field,postings);
            bytes += 6 + 2 * (field.length()+count);
        }
        size = rows;
        replacingTail = true;
    }

    private static ByteBuffer checked(byte[] data, CRC32C crc) {
        if (data.length < 6) throw new IllegalStateException("Truncated text block");
        ByteBuffer input = ByteBuffer.wrap(data);
        crc.reset();
        crc.update(data,0,data.length-4);
        if ((int)crc.getValue() != input.getInt(data.length-4)) throw new IllegalStateException("Invalid search block checksum");
        return input.limit(data.length-4);
    }

    // A necessary condition for an ASCII substring match. Unicode blocks stay eligible for pinyin.
    private static final int MASK_BYTES = 1024;
    private static int bit(int gram) {
        int h = gram * 0x9e3779b9;
        return (h ^ (h >>> 16)) & (MASK_BYTES*8-1);
    }
    private static byte[] mask(Set<String> fields) {
        byte[] mask = new byte[MASK_BYTES + 4];
        for (String field : fields) {
            int gram = 0;
            for (int i=0; i<field.length(); i++) {
                int c = field.charAt(i);
                if (c > 127) return new byte[0];
                if (c >= 'A' && c <= 'Z') c += 'a' - 'A';
                gram = (gram << 8) | c;
                if (i >= 3) {
                    int b = bit(gram);
                    mask[b >>> 3] |= (byte)(1 << (b & 7));
                }
            }
        }
        var crc = new CRC32C();
        crc.update(mask,0,MASK_BYTES);
        ByteBuffer.wrap(mask).putInt(MASK_BYTES,(int)crc.getValue());
        return mask;
    }
    private static boolean possible(byte[] mask, int[] bits, CRC32C crc) {
        if (mask.length == 0) return true;
        if (mask.length != MASK_BYTES+4) throw new IllegalStateException("Invalid text mask");
        crc.reset();
        crc.update(mask,0,MASK_BYTES);
        if ((int)crc.getValue() != ByteBuffer.wrap(mask).getInt(MASK_BYTES)) throw new IllegalStateException("Invalid text mask checksum");
        for (int b : bits) if ((mask[b >>> 3] & (1 << (b & 7))) == 0) return false;
        return true;
    }

    private static final class Postings {
        int last = -1;
        int count;
        int[] indices;
        void add(int index) {
            if (last == index) return;
            if (count == 1) { indices = new int[4]; indices[0] = last; }
            if (count > 0) {
                if (count == indices.length) indices = Arrays.copyOf(indices,count * 2);
                indices[count] = index;
            }
            last = index;
            count++;
        }
    }

    void add(long id, Variant variant) {
        ids[size] = id;
        add(variant.item());
        add(variant.name());
        for (String line : variant.lore()) add(line);
        if (++size == LIMIT || bytes >= 48 * 1024) flush();
    }

    private void add(String value) {
        var postings = fields.get(value);
        if (postings == null) {
            postings = new Postings();
            fields.put(value,postings);
            bytes += 6 + 2 * value.length();
        }
        postings.add(size);
        bytes += 2;
    }

    void flush() {
        if (size == 0) return;
        var buffer = new ByteArrayOutputStream(bytes + size * 8 + 10);
        try (var out = new DataOutputStream(buffer)) {
            out.writeShort(size);
            for (int i=0; i<size; i++) out.writeLong(ids[i]);
            for (var entry : fields.entrySet()) {
                byte[] text = entry.getKey().getBytes(StandardCharsets.UTF_8);
                out.writeInt(text.length);
                out.write(text);
                var postings = entry.getValue();
                out.writeShort(postings.count);
                if (postings.count == 1) out.writeShort(postings.last);
                else for (int i=0; i<postings.count; i++) out.writeShort(postings.indices[i]);
            }
            var crc = new CRC32C();
            crc.update(buffer.toByteArray());
            out.writeInt((int)crc.getValue());
            if (replacingTail) {
                long block = blocks.lastKey();
                blocks.put(block,buffer.toByteArray());
                if (masks != null) masks.put(block,mask(fields.keySet()));
                replacingTail = false;
            } else {
                long block = blocks.sizeAsLong();
                blocks.append(block,buffer.toByteArray());
                if (masks != null) masks.append(block,mask(fields.keySet()));
            }
        } catch (IOException error) { throw new UncheckedIOException(error); }
        size = bytes = 0;
        fields.clear();
    }

    static long[] select(MVMap<Long,byte[]> blocks, MVMap<Long,byte[]> masks, String literal,
                         FieldFilter match, int limit, BooleanSupplier cancelled) {
        boolean filtered = masks != null && literal.length() >= 4 && literal.chars().allMatch(c -> c < 128);
        int[] bits = new int[filtered ? literal.length()-3 : 0];
        int gram = 0;
        if (filtered) for (int i=0; i<literal.length(); i++) {
            gram = (gram << 8) | literal.charAt(i);
            if (i>=3) bits[i-3] = bit(gram);
        }
        var cursor = (filtered ? masks : blocks).cursor(null);
        var hits = new BitSet(LIMIT);
        long[] result = new long[Math.min(64,limit)];
        int found = 0;
        var crc = new CRC32C();
        while (cursor.hasNext()) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            long block = cursor.next();
            if (filtered && !possible(cursor.getValue(),bits,crc)) continue;
            byte[] bytes = filtered ? blocks.get(block) : cursor.getValue();
            var input = checked(bytes,crc);
            var text = input.asReadOnlyBuffer();
            int rows = input.getShort();
            if (rows < 1 || rows > LIMIT) throw new IllegalStateException("Invalid search block size");
            input.position(2+8*rows);
            hits.clear();
            while (input.hasRemaining()) {
                int n = input.getInt();
                if (n < 0 || n > input.remaining()) throw new IllegalStateException("Invalid search field");
                boolean matched = match.test(text,input.position(),n);
                input.position(input.position()+n);
                int count = input.getShort();
                if (count < 1 || count > rows) throw new IllegalStateException("Invalid posting count");
                if (matched) {
                    for (int i=0; i<count; i++) hits.set(input.getShort());
                } else input.position(input.position()+2*count);
            }
            for (int row=hits.nextSetBit(0); row>=0; row=hits.nextSetBit(row+1)) {
                if (row >= rows) throw new IllegalStateException("Invalid search posting");
                if (found == limit) return null;
                if (found == result.length) result = Arrays.copyOf(result,Math.min(limit,found*2));
                result[found++] = input.getLong(2+row*8);
            }
        }
        return Arrays.copyOf(result,found);
    }
}
