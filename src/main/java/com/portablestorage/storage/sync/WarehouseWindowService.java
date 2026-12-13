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
    /**
     * 单个窗口包的字节预算。
     *
     * <p>原版自定义载荷的单包硬上限是 1 MiB。窗口通常只有几十条普通物品（约几十 KB），
     * 但调试档位会生成单条几十 KB 的“超大 NBT”物品 —— 54 条叠在一起就可能超过 1 MiB，
     * 导致发包直接抛异常、这一窗永远发不出去。因此发送前按估算字节数截断：
     * 玩家少看到几格，但不会整窗同步失败。
     */
    private static final int MAX_WINDOW_BYTES = 768 * 1024;
    /** 单条记录超过这个大小说明它自己就接近单包上限，只能跳过（否则整包超限）。 */
    private static final int MAX_SINGLE_RECORD_BYTES = 512 * 1024;

    private WarehouseWindowService() {
    }

    /** 一次已发送窗口的指纹，用于判断“是否需要再发”。 */
    /** 上一次已发送窗口的特征，用于判断“这次是否需要再发”。 */
    private record WindowFingerprint(int totalEntries, int scrollOffset, int visibleRows,
            long stateHash, int entryHash) {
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
        }
    }

    public static void reset() {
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
        int visibleRows = warehouse.getVisibleRows();
        int windowSize = warehouse.visibleWindowSize();
        int start = warehouse.visibleWindowStart();
        int total = warehouse.getSortedEntries().size();

        List<WarehouseWireCodec.Record> records = toRecords(warehouse.visibleWindow(start, windowSize));
        // 先按单包预算裁剪，再计算指纹：指纹必须描述“实际发出去的那一窗”，
        // 否则裁剪掉的部分变化时客户端收不到更新。
        boolean tooLarge = trimToPacketBudget(records);
        int entryHash = hashEntries(records);
        int scroll = warehouse.getScrollOffset();
        WindowFingerprint previous = LAST_SENT.get(player.getUUID());

        // 第一步：捕获状态并判断它是否变过。
        // 状态（经验/升级/偏好/收藏）的体积远大于一窗条目，只在真正变化时才附带，
        // 否则每次滚动都要多发一大块。
        WarehouseClientState state = WarehouseClientState.capture(warehouse);
        long stateHash = state.hashCode();
        boolean stateChanged = force || previous == null || previous.stateHash() != stateHash;

        // 第二步：判断“整体是否需要发送”。
        boolean structureChanged = force || previous == null
                || previous.totalEntries() != total
                || previous.scrollOffset() != scroll
                || previous.visibleRows() != visibleRows
                || previous.entryHash() != entryHash;
        if (!structureChanged && !stateChanged) {
            return; // 内容、结构、状态都没变：不产生任何流量
        }

        long generation = nextGeneration++;
        LAST_SENT.put(player.getUUID(),
                new WindowFingerprint(total, scroll, visibleRows, stateHash, entryHash));

        ServerPlayNetworking.send(player, new S2CWarehouseWindowPayload(
                start, generation, records, total, scroll, visibleRows, stateChanged ? state : null));
        WarehouseSyncStats.recordWindow(records.size(), estimateBytes(records));
        if (tooLarge) {
            PortableStorage.LOGGER.warn(
                    "Warehouse window for {} was truncated to fit the packet budget ({} of {} entries sent)",
                    player.getScoreboardName(), records.size(), windowSize);
        }
    }

    /**
     * 按单包预算裁剪窗口记录，返回是否发生了裁剪。
     *
     * <p>单条就超过上限的记录直接跳过（它连自己都装不下）；其余按顺序装到预算为止。
     * 这是“少显示几格”与“整窗永远发不出去（玩家看到空仓库）”之间的取舍。
     *
     * @param records 原地修改；调用方随后据此计算指纹与统计
     */
    private static boolean trimToPacketBudget(List<WarehouseWireCodec.Record> records) {
        int used = 128; // 包头与状态字段的余量
        List<WarehouseWireCodec.Record> kept = new ArrayList<>(records.size());
        boolean trimmed = false;
        for (WarehouseWireCodec.Record record : records) {
            int size = WarehouseWireCodec.estimateBytes(record);
            if (size > MAX_SINGLE_RECORD_BYTES) {
                trimmed = true; // 单条超大：跳过，不中断后面
                continue;
            }
            if (used + size > MAX_WINDOW_BYTES) {
                trimmed = true; // 预算用完：后面的条目下次滚动时再发
                break;
            }
            used += size;
            kept.add(record);
        }
        if (trimmed) {
            records.clear();
            records.addAll(kept);
        }
        return trimmed;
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

    private static int estimateBytes(List<WarehouseWireCodec.Record> records) {
        int total = 24;
        for (WarehouseWireCodec.Record record : records) {
            total += WarehouseWireCodec.estimateBytes(record);
        }
        return total;
    }

    /** 条目指纹：数量/序号/收藏任一变化都会改变它。 */
    private static int hashEntries(List<WarehouseWireCodec.Record> records) {
        int hash = 1;
        for (WarehouseWireCodec.Record record : records) {
            hash = 31 * hash + record.key().hashCode();
            hash = 31 * hash + Long.hashCode(record.amount());
            hash = 31 * hash + record.ordinal();
            hash = 31 * hash + Boolean.hashCode(record.pinned());
        }
        return hash;
    }

    /** 把服务器当前状态当作“没有发送过”，下次必定重发。 */
    public static void invalidate(UUID uuid) {
        LAST_SENT.remove(uuid);
    }
}