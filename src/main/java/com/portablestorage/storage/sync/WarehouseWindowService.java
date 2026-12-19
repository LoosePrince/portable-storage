package com.portablestorage.storage.sync;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.portablestorage.PortableStorage;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.component.WarehouseEntry;
import com.portablestorage.network.S2CWarehouseWindowPayload;
import com.portablestorage.network.WarehouseClientState;
import com.portablestorage.storage.key.ItemWarehouseKey;
import com.portablestorage.storage.key.WarehouseStackKey;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * 仓库的<b>按需同步</b>：只把客户端当前需要显示的那一窗条目发过去。
 *
 * <h2>为什么不再发整座仓库</h2>
 * 旧模型假设“客户端持有完整镜像”，因此每次同步都是 O(仓库规模)。
 * 仓库有 100 万条物品时，那意味着近 6000 页、900 MB 的传输 —— 无论怎么分页、
 * 怎么限速都发不完，而且客户端为了“收齐”必须把全部数据留在内存里。
 *
 * <h2>现在的模型</h2>
 * 客户端只持有<b>可见窗口</b>（通常 6 行 × 9 格 = 54 条）。服务端在以下时机重算窗口并推送：
 * <ul>
 *   <li>客户端滚动、搜索、切换排序、改变行数（这些操作本来就会同步到服务端）；</li>
 *   <li>窗口内条目发生变化（数量变化、被取空、新物品挤入窗口）；</li>
 *   <li>玩家打开/关闭仓库界面。</li>
 * </ul>
 *
 * <p>窗口之外的变化不产生任何流量。玩家翻到那一页时，服务端再算一次窗口即可。
 *
 * <h2>为什么不需要“增量”</h2>
 * 窗口每次都是<b>整体重发</b>的：一窗最多几十条，重发的代价远低于维护增量日志的复杂度，
 * 而且天然避免“客户端游标落后”这类问题。这也让变更日志、分页装配、超时重试
 * 这些为全量同步而生的机制全部变得不必要。
 */
public final class WarehouseWindowService {
    /** 窗口内容的分代号：每次推送递增，客户端用它丢弃过期的异步结果。 */
    private static long nextGeneration = 1;
    /** 每个玩家上一次推送的窗口指纹，用于抑制“内容没变”的重复推送。 */
    private static final Map<UUID, WindowFingerprint> LAST_SENT = new HashMap<>();
    /** 本 tick 需要重算窗口的玩家。 */
    private static final Map<UUID, Boolean> PENDING_WINDOWS = new LinkedHashMap<>();
    private static final int MAX_WINDOW_BYTES = 768 * 1024;
    private static final int MAX_SINGLE_RECORD_BYTES = 512 * 1024;

    private WarehouseWindowService() {
    }

    /** 一次已发送窗口的指纹，用于判断“是否需要再发”。 */
    /** 上一次已发送窗口的特征，用于判断“这次是否需要再发”。 */
    private record WindowFingerprint(int totalEntries, int scrollOffset, int visibleRows,
            WarehouseClientState state, List<WarehouseWireCodec.Record> entries, Object menu, long generation) {
    }

    public static boolean accepts(ServerPlayer player, long generation) {
        var sent = LAST_SENT.get(player.getUUID());
        return sent != null && sent.menu == player.containerMenu && sent.generation == generation
                && !player.hasDisconnected() && player.isAlive();
    }

    // ========== 触发 ==========

    /** 请求重算并推送某个玩家的窗口（合并到本 tick 末尾统一发送）。 */
    public static void requestWindow(UUID uuid) {
        if (uuid != null) {
            PENDING_WINDOWS.put(uuid, Boolean.TRUE);
        }
    }

    /** 玩家离线：清理状态，避免 UUID 复用时沿用旧指纹。 */
    public static void onPlayerDisconnect(UUID uuid) {
        if (uuid != null) {
            LAST_SENT.remove(uuid);
            PENDING_WINDOWS.remove(uuid);
            WindowQuery.forget(uuid);
        }
    }

    public static void reset() {
        WindowQuery.reset();
        LAST_SENT.clear();
        PENDING_WINDOWS.clear();
        nextGeneration = 1;
    }

    /** 供调试：当前待推送的玩家数。 */
    public static int pendingCount() {
        return PENDING_WINDOWS.size();
    }

    // ========== 发送 ==========

    /** 在服务器 tick 末尾统一发送（同 tick 内多次触发只发一次）。 */
    public static void flush(MinecraftServer server) {
        if (server == null || PENDING_WINDOWS.isEmpty()) {
            return;
        }
        List<UUID> batch = new ArrayList<>(PENDING_WINDOWS.keySet());
        PENDING_WINDOWS.clear();
        for (UUID uuid : batch) {
            ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            if (player == null || player.hasDisconnected()) {
                LAST_SENT.remove(uuid);
                continue;
            }
            PlayerWarehouse warehouse = com.portablestorage.storage.service.WarehouseService.get(server, uuid);
            if (warehouse == null) {
                continue;
            }
            try {
                sendWindow(player, warehouse);
            } catch (RuntimeException e) {
                WarehouseSyncStats.recordError();
                PortableStorage.LOGGER.warn("Failed to push warehouse window for {}",
                        player.getScoreboardName(), e);
            }
        }
    }

    /**
     * 计算并推送一次窗口。
     *
     * @param force 为 {@code true} 时忽略指纹比对，强制重发（例如客户端刚连上、主动请求）
     */
    public static void sendWindow(ServerPlayer player, PlayerWarehouse warehouse, boolean force) {
        if (!ServerPlayNetworking.canSend(player,S2CWarehouseWindowPayload.TYPE)) return;
        if (warehouse.ledger() != null) {
            WindowQuery.request(player,warehouse,force);
            return;
        }
        int start = warehouse.visibleWindowStart();
        publish(player,warehouse,warehouse.visibleWindow(start,warehouse.visibleWindowSize()),
                warehouse.totalDisplayEntries(),start,force);
    }

    static void publish(ServerPlayer player, PlayerWarehouse warehouse, List<WarehouseEntry> entries,
                        int total, int start, boolean force) {
        int visibleRows = warehouse.getVisibleRows();
        List<WarehouseWireCodec.Record> records = toRecords(entries);


        int scroll = warehouse.getScrollOffset();
        WindowFingerprint previous = LAST_SENT.get(player.getUUID());

        // 第一步：捕获状态并判断它是否变过。
        // 状态（经验/升级/偏好/收藏）的体积远大于一窗条目，只在真正变化时才附带，
        // 否则每次滚动都要多发一大块。
        WarehouseClientState state = WarehouseClientState.capture(warehouse);
        boolean stateChanged = force || previous == null || previous.menu != player.containerMenu
                || !state.equals(previous.state());

        // 第二步：判断“整体是否需要发送”。
        boolean structureChanged = force || previous == null
                || previous.totalEntries() != total
                || previous.scrollOffset() != scroll
                || previous.visibleRows() != visibleRows
                || !previous.entries.equals(records);
        if (!structureChanged && !stateChanged) {
            return; // 内容、结构、状态都没变：不产生任何流量
        }

        long generation = nextGeneration++;
        var payload = new S2CWarehouseWindowPayload(start, generation, records, total, scroll, visibleRows,
                stateChanged ? state : null);
        var original = List.copyOf(records);
        int bytes = fit(payload);
        ServerPlayNetworking.send(player, payload);
        if (warehouse.ledger() != null) warehouse.publishWindow(entries,total,start);
        LAST_SENT.put(player.getUUID(),new WindowFingerprint(total,scroll,visibleRows,state,original,player.containerMenu,generation));
        WarehouseSyncStats.recordWindow(records.size(), bytes);
    }

    /** Preserve slot identity. A compact display stack is never used as the authoritative withdrawal key. */
    public static int fit(S2CWarehouseWindowPayload payload) {
        var buffer = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer(4096));
        try {
            var rows = payload.entries();
            S2CWarehouseWindowPayload.CODEC.encode(buffer, new S2CWarehouseWindowPayload(payload.windowStart(),
                    payload.generation(), List.of(), payload.totalEntries(), payload.scrollOffset(), payload.visibleRows(), payload.state()));
            // Row count fits a single VarInt byte for the maximum 108 visible slots.
            int used = buffer.writerIndex();
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.get(i);
                buffer.clear();
                WarehouseWireCodec.writeRecord(buffer,row);
                int reserved = (rows.size() - i - 1) * 512;
                if (buffer.writerIndex() > MAX_SINGLE_RECORD_BYTES || used + buffer.writerIndex() + reserved > MAX_WINDOW_BYTES) {
                    var display = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.BARRIER);
                    display.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                            net.minecraft.network.chat.Component.translatable("tooltip.portablestorage.large_row"));
                    var fallback = new WarehouseWireCodec.Record(new ItemWarehouseKey(display),row.ordinal(),row.lastTouched(),row.amount(),row.pinned());
                    rows.set(i,fallback);
                    buffer.clear();
                    WarehouseWireCodec.writeRecord(buffer,fallback);
                }
                used += buffer.writerIndex();
            }
            if (used > MAX_WINDOW_BYTES) throw new IllegalStateException("Oversized warehouse state");
            return used;
        } finally { buffer.release(); }
    }

    private static void sendWindow(ServerPlayer player, PlayerWarehouse warehouse) {
        sendWindow(player, warehouse, false);
    }

    // ========== 转换 ==========

    /** 把窗口条目转成线上记录（条目本身已带 key，不再复制 ItemStack）。 */
    private static List<WarehouseWireCodec.Record> toRecords(List<WarehouseEntry> entries) {
        List<WarehouseWireCodec.Record> records = new ArrayList<>(entries.size());
        for (WarehouseEntry entry : entries) {
            records.add(new WarehouseWireCodec.Record(entry.getWarehouseKey(), entry.getSortOrdinal(),
                    entry.getLastUpdated(), entry.getCount(), entry.isPinned()));
        }
        return records;
    }

    /** 把服务器当前状态当作“没有发送过”，下次必定重发。 */
    public static void invalidate(UUID uuid) {
        LAST_SENT.remove(uuid);
        WindowQuery.forget(uuid);
    }
}