package com.portablestorage.storage.core;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.Tag;

/**
 * 把一串 CompoundTag 编成一个紧凑的二进制块（存进 {@code ByteArrayTag}）。
 *
 * <h2>为什么需要</h2>
 * 26.3 的 {@link Tag} 是 sealed 接口，不能自定义“写盘时才生成元素”的列表实现；
 * 而 {@code ListTag} 在内存里必须同时持有全部子标签。百万条物品的完整 NBT 树约 1 GB，
 * 保存时无论怎么优化写出路径都绕不开这次分配。
 *
 * <p>所以仓库存档的 {@code unified_storage} 改为存一个 {@code ByteArrayTag}：
 * 服务端线程逐条生成 CompoundTag、立刻写进字节流、随即丢弃，峰值内存只有最终字节数组。
 *
 * <h2>线格式</h2>
 * 与 {@code ListTag} 完全一致：
 * <pre>
 *   byte  元素类型（TAG_COMPOUND；空列表为 TAG_END）
 *   int   元素个数
 *   ...   每个元素的无名 CompoundTag 负载
 * </pre>
 * 读取端逐条解析，不需要构建整棵列表树。
 */
public final class BinaryTagList {
    private BinaryTagList() {
    }

    /** 每个条目的初始容量预估（普通调试物品约 100~200 字节，取中间值减少扩容次数）。 */
    private static final int ESTIMATED_BYTES_PER_ENTRY = 160;

    /**
     * 把生成的标签逐条写进二进制块。
     *
     * <p>这里刻意不用 {@code ByteArrayOutputStream}：它的 {@code toByteArray()} 会再复制
     * 一整份（峰值翻倍），而百万条目时这一份就是上百 MB。自定义的 {@link ByteSink}
     * 直接返回内部数组，避免这次复制。
     *
     * @param count   条目数，必须与实际生成的条数一致
     * @param factory 按下标生成标签
     */
    public static byte[] encode(int count, IteratorFactory factory) {
        long estimate = 16L + (long) count * ESTIMATED_BYTES_PER_ENTRY;
        ByteSink sink = new ByteSink((int) Math.min(Integer.MAX_VALUE - 8, Math.max(64, estimate)));
        try (DataOutputStream out = new DataOutputStream(sink)) {
            // 空列表必须写 TAG_END，否则读取端会把“0 个元素”解释成“元素类型未知”。
            out.writeByte(count == 0 ? Tag.TAG_END : Tag.TAG_COMPOUND);
            out.writeInt(count);
            // 原版根标签写出时会用 StringFallbackDataOutput 兜住超长字符串；
            // 逐条写出同样需要，否则单条 NBT 里的超长字符串会抛 UTFDataFormatException。
            java.io.DataOutput fallback = new net.minecraft.nbt.NbtIo.StringFallbackDataOutput(out);
            for (int i = 0; i < count; i++) {
                factory.create(i).write(fallback);
            }
            out.flush();
        } catch (IOException e) {
            // 内存流不会真的抛 IO 异常；这里只可能是 NBT 写出逻辑异常。
            throw new IllegalStateException("Failed to encode NBT list blob", e);
        }
        return sink.toByteArray();
    }

    /** 按下标生成第 {@code index} 个标签。 */
    public interface IteratorFactory {
        CompoundTag create(int index);
    }

    /**
     * 逐条读取二进制块。
     *
     * <p>遇到损坏数据时抛出 {@link IOException}，由调用方记录告警；
     * 已经读出的条目仍然有效（与“逐条容错”的旧读取路径一致）。
     */
    public static void forEach(byte[] bytes, Consumer<CompoundTag> consumer) throws IOException {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        byte elementType = in.readByte();
        int count = in.readInt();
        // 每个元素至少占 1 字节（空 CompoundTag 就是一个 TAG_END），
        // 所以声明数量不可能超过剩余字节数。超过即为损坏数据，直接报错而不是尝试分配。
        if (count < 0 || count > bytes.length - 5) {
            throw new IOException("Invalid binary tag list count: " + count);
        }
        if (count > 0 && elementType != Tag.TAG_COMPOUND) {
            throw new IOException("Unexpected element type in binary tag list: " + elementType);
        }
        if (count == 0 && elementType != Tag.TAG_END && elementType != Tag.TAG_COMPOUND)
            throw new IOException("Invalid empty inventory header");
        for (int i = 0; i < count; i++) {
            consumer.accept(CompoundTag.TYPE.load(in, NbtAccounter.create(128L << 20)));
        }
        if (in.read() != -1) throw new IOException("Trailing binary inventory data");
    }

    /**
     * 读取为内存列表（仅小数据/测试使用）。
     *
     * <p>大仓库请用 {@link #forEach}，否则又回到了“整棵列表树常驻内存”的老问题。
     */
    public static List<CompoundTag> decodeAll(byte[] bytes) throws IOException {
        List<CompoundTag> tags = new ArrayList<>();
        forEach(bytes, tags::add);
        return tags;
    }

    /** 可增长、且能零拷贝取出内部数组的字节流。 */
    private static final class ByteSink extends OutputStream {
        private byte[] buffer;
        private int size;

        private ByteSink(int initialCapacity) {
            this.buffer = new byte[Math.max(16, initialCapacity)];
        }

        @Override
        public void write(int value) {
            ensureCapacity(1);
            buffer[size++] = (byte) value;
        }

        @Override
        public void write(byte[] source, int offset, int length) {
            ensureCapacity(length);
            System.arraycopy(source, offset, buffer, size, length);
            size += length;
        }

        private void ensureCapacity(int extra) {
            long required = (long) size + extra;
            if (required <= buffer.length) {
                return;
            }
            long grown = Math.max(required, (long) buffer.length * 3 / 2);
            buffer = Arrays.copyOf(buffer, (int) Math.min(Integer.MAX_VALUE - 8, grown));
        }

        /** 返回精确长度的数组；若数组恰好已精确则直接返回，避免复制。 */
        private byte[] toByteArray() {
            return size == buffer.length ? buffer : Arrays.copyOf(buffer, size);
        }
    }
}
