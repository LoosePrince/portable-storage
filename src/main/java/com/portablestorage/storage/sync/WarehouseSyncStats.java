package com.portablestorage.storage.sync;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 同步层的计数器。
 *
 * <p>调试时需要回答的问题往往不是“现在有多少物品”，而是“这一次到底发了多少字节、
 * 发了几窗、有没有出错”。这些数字只在发送路径上出现，打日志会淹没输出，
 * 因此这里用一组无锁计数器累积，由调试仪表按需读取并计算速率。
 *
 * <p>全量/增量同步已随 {@code WarehouseSyncService} 一起删除，计数器只保留
 * 按需窗口这一条主通道。全部字段用 {@link AtomicLong}：服务端主线程写、
 * 调试命令/统计读取，成本可忽略（每个事件一次 CAS），远低于任何一次网络发送。
 */
public final class WarehouseSyncStats {
    /** 窗口包数量、字节数、携带条目数。 */
    private static final AtomicLong WINDOW_PACKETS = new AtomicLong();
    private static final AtomicLong WINDOW_BYTES = new AtomicLong();
    private static final AtomicLong WINDOW_ENTRIES = new AtomicLong();
    /** 同步过程中发生的异常次数。 */
    private static final AtomicLong ERRORS = new AtomicLong();
    /** 最近一次发送时的包字节数（诊断用）。 */
    private static final AtomicLong LAST_PACKET_BYTES = new AtomicLong();

    private WarehouseSyncStats() {
    }

    public static void recordWindow(int entries, int bytes) {
        WINDOW_PACKETS.incrementAndGet();
        WINDOW_ENTRIES.addAndGet(Math.max(0, entries));
        WINDOW_BYTES.addAndGet(Math.max(0, bytes));
        LAST_PACKET_BYTES.set(bytes);
    }

    public static void recordError() {
        ERRORS.incrementAndGet();
    }

    /** 一份不可变快照，用于显示某个时间点的统计。 */
    public record Snapshot(long windowPackets, long windowBytes, long windowEntries, long errors,
            long lastPacketBytes) {
    }

    public static Snapshot snapshot() {
        return new Snapshot(WINDOW_PACKETS.get(), WINDOW_BYTES.get(), WINDOW_ENTRIES.get(), ERRORS.get(),
                LAST_PACKET_BYTES.get());
    }

    /** 清空全部计数器（调试命令用）。 */
    public static void reset() {
        WINDOW_PACKETS.set(0);
        WINDOW_BYTES.set(0);
        WINDOW_ENTRIES.set(0);
        ERRORS.set(0);
        LAST_PACKET_BYTES.set(0);
    }
}
