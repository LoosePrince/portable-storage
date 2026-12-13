package com.portablestorage.storage.sync;

import java.util.UUID;

import com.portablestorage.PortableStorage;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.network.S2CDebugStatsPayload;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * 调试仪表的数据采集与上报。
 *
 * <h2>职责</h2>
 * <ul>
 *   <li>每 tick 找出“手持调试仪表”的玩家；</li>
 *   <li>按固定间隔（默认 1 秒）把服务端统计推给这些玩家的客户端用于 HUD；</li>
 *   <li>同时把同一份数据打印到服务端日志，并在日志里附带<b>相对上一次的增量</b>，
 *       这样才能看出“这一秒发了多少字节”，而不是永远只能看到累计值。</li>
 * </ul>
 *
 * <p>只有手持仪表的玩家会产生任何成本，正常游戏完全没有额外开销。
 */
public final class WarehouseSyncDebugReporter {
    /** 上报间隔（tick）。20 tick = 1 秒。 */
    private static final int REPORT_INTERVAL_TICKS = 20;
    /** 日志汇总间隔（tick）。默认 5 秒输出一行，避免刷屏。 */
    private static final int LOG_INTERVAL_TICKS = 100;

    /** 每个玩家上一次上报时的累计值，用于计算增量。 */
    private static final java.util.Map<UUID, WarehouseSyncStats.Snapshot> LAST_SNAPSHOT = new java.util.HashMap<>();
    private static int tickCounter;

    private WarehouseSyncDebugReporter() {
    }

    public static void tick(MinecraftServer server) {
        if (server == null) {
            return;
        }
        tickCounter++;
        boolean shouldReport = tickCounter % REPORT_INTERVAL_TICKS == 0;
        boolean shouldLog = tickCounter % LOG_INTERVAL_TICKS == 0;
        if (!shouldReport && !shouldLog) {
            return;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!com.portablestorage.item.WarehouseMeterItem.isHeldBy(player)) {
                LAST_SNAPSHOT.remove(player.getUUID());
                continue;
            }
            PlayerWarehouse warehouse = com.portablestorage.storage.service.WarehouseService.get(player);
            if (warehouse == null) {
                continue;
            }
            if (shouldReport) {
                ServerPlayNetworking.send(player, buildPayload(server, warehouse));
            }
            if (shouldLog) {
                reportNow(player, warehouse, false);
            }
        }
        if (LAST_SNAPSHOT.size() > 32) {
            // 防御：玩家离线/切换物品时应已被 remove，这里兜底避免泄漏。
            LAST_SNAPSHOT.keySet().removeIf(uuid -> server.getPlayerList().getPlayer(uuid) == null);
        }
    }

    /**
     * 立即输出一次汇总。
     *
     * @param toChat 是否同时发到玩家聊天栏
     */
    public static void reportNow(ServerPlayer player, PlayerWarehouse warehouse, boolean toChat) {
        WarehouseSyncStats.Snapshot now = WarehouseSyncStats.snapshot();
        WarehouseSyncStats.Snapshot previous = LAST_SNAPSHOT.put(player.getUUID(), now);
        String delta = previous == null ? "(first sample)" : formatDelta(previous, now);
        String line = formatLine(warehouse, now);
        PortableStorage.LOGGER.info("[warehouse-debug] {} | {} | since-last: {}",
                player.getScoreboardName(), line, delta);
        if (toChat) {
            player.sendSystemMessage(net.minecraft.network.chat.Component.literal(line)
                    .withStyle(net.minecraft.ChatFormatting.GRAY));
            player.sendSystemMessage(net.minecraft.network.chat.Component.literal("Δ " + delta)
                    .withStyle(net.minecraft.ChatFormatting.DARK_GRAY));
        }
    }

    private static String formatLine(PlayerWarehouse warehouse, WarehouseSyncStats.Snapshot stats) {
        int types = warehouse.getUnifiedStorageView().size();
        long total = 0;
        for (long amount : warehouse.getUnifiedStorageView().values()) {
            total += amount;
        }
        return String.format(
                "types=%d total=%d members=%d rev=%d | windows=%d winBytes=%s winEntries=%d errors=%d",
                types, total, warehouse.getSharedGroupWarehouses().size(), warehouse.getStorageRevision(),
                stats.windowPackets(), humanBytes(stats.windowBytes()), stats.windowEntries(), stats.errors());
    }

    private static String formatDelta(WarehouseSyncStats.Snapshot previous, WarehouseSyncStats.Snapshot now) {
        long windows = now.windowPackets() - previous.windowPackets();
        long windowBytes = now.windowBytes() - previous.windowBytes();
        long windowEntries = now.windowEntries() - previous.windowEntries();
        long errors = now.errors() - previous.errors();
        return String.format("windows=+%d/%s entries=+%d errors=+%d",
                windows, humanBytes(windowBytes), windowEntries, errors);
    }

    private static S2CDebugStatsPayload buildPayload(MinecraftServer server, PlayerWarehouse warehouse) {
        WarehouseSyncStats.Snapshot stats = WarehouseSyncStats.snapshot();
        int types = warehouse.getUnifiedStorageView().size();
        long total = 0;
        for (long amount : warehouse.getUnifiedStorageView().values()) {
            total += amount;
        }
        // 海量写入的进度（没有任务时 total = 0，客户端据此隐藏这一行）。
        StressWriteTask.Progress progress = StressWriteTask.progressOf(warehouse.getOwnerUuid());
        int stressDone = progress == null ? 0 : progress.done();
        int stressTotal = progress == null ? 0 : progress.total();
        long stressElapsed = progress == null ? 0 : progress.elapsedMillis();
        double stressEta = progress == null ? -1 : progress.etaSeconds();

        return new S2CDebugStatsPayload(
                types, total, warehouse.getSharedGroupWarehouses().size(), warehouse.getStorageRevision(),
                stats.windowPackets(), stats.windowBytes(), stats.windowEntries(),
                stats.errors(), stats.lastPacketBytes(),
                stressDone, stressTotal, stressElapsed, stressEta);
    }


    /** 人类可读的字节数（日志里直接写 1234567 很难看出量级）。 */
    public static String humanBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + "B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1fKiB", bytes / 1024.0);
        }
        return String.format("%.2fMiB", bytes / (1024.0 * 1024.0));
    }
}