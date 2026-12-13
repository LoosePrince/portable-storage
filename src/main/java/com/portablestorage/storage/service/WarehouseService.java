package com.portablestorage.storage.service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.storage.key.WarehouseStackKey;
import com.portablestorage.storage.world.PortablestorageSavedData;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;

public final class WarehouseService {
    private WarehouseService() {
    }

    public static PortablestorageSavedData data(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(PortablestorageSavedData.TYPE);
    }

    public static PlayerWarehouse get(MinecraftServer server, UUID uuid) {
        if (server == null || uuid == null) {
            return null;
        }
        ServerPlayer player = server.getPlayerList().getPlayer(uuid);
        String ownerName = player == null ? null : player.getScoreboardName();
        return data(server).getOrCreateWarehouse(uuid, ownerName);
    }

    public static PlayerWarehouse get(ServerPlayer player) {
        if (player == null) {
            return null;
        }
        MinecraftServer server = serverOf(player);
        if (server == null) {
            return null;
        }
        return data(server).getOrCreateWarehouse(player.getUUID(), player.getScoreboardName());
    }

    public static PlayerWarehouse get(Player player) {
        if (player instanceof ServerPlayer serverPlayer) {
            return get(serverPlayer);
        }
        if (player != null && player.level() instanceof ServerLevel level) {
            return data(level.getServer()).getOrCreateWarehouse(player.getUUID(), player.getScoreboardName());
        }
        return null;
    }

    public static Collection<PlayerWarehouse> getAll(MinecraftServer server) {
        return data(server).getAllWarehouses();
    }

    public static void markDirty(MinecraftServer server, UUID uuid, String reason) {
        if (server == null) {
            return;
        }
        data(server).markWarehouseDirty(uuid, reason);
    }

    /**
     * 提交一次仓库变更：标记存档脏 + 排队一次同步。
     *
     * <p>同步不是同步发送，而是排到本 tick 末尾统一发送（见 {@link #flushSync}）。
     * 一次用户操作往往会触发多次 commit（物品/经验/工具槽/升级），排队后合并成一个包，
     * 既减少流量，也保证发送的是操作的最终状态而不是中间状态。
     */
    public static void commit(MinecraftServer server, UUID uuid, String reason) {
        if (server == null || uuid == null) {
            return;
        }
        markDirty(server, uuid, reason);
        sync(server, uuid);
        syncSharedPeers(server, uuid);
    }

    /**
     * 共享仓库变更时，通知共享组内其它在线玩家。
     *
     * <p>客户端看到的是“共享组合并视图”，所以 A 改动共享仓库后，B 也必须收到更新；
     * 旧实现只同步操作者自己，B 需要自己再操作一次才能看到 A 的变化。
     * 未参与共享（组内只有自己）时这里几乎零成本：只做一次身份比较。
     */
    private static void syncSharedPeers(MinecraftServer server, UUID changedUuid) {
        var changed = data(server).getWarehouse(changedUuid);
        if (changed == null) {
            return;
        }
        UUID changedBarrelOwner = changed.getBarrelOwnerUuid();
        // 未参与共享：不需要扫描任何人。
        if (changedBarrelOwner == null) {
            boolean providesToAnyone = false;
            for (PlayerWarehouse candidate : data(server).getAllWarehouses()) {
                if (candidate != changed && changedUuid.equals(candidate.getBarrelOwnerUuid())) {
                    providesToAnyone = true;
                    break;
                }
            }
            if (!providesToAnyone) {
                return;
            }
        }
        for (PlayerWarehouse candidate : data(server).getAllWarehouses()) {
            if (candidate == changed) {
                continue;
            }
            // 只有存在共享关系时才需要进一步确认（避免为每个玩家都构建共享组）。
            boolean related = changedUuid.equals(candidate.getBarrelOwnerUuid())
                    || (changedBarrelOwner != null && changedBarrelOwner.equals(candidate.getOwnerUuid()));
            if (!related) {
                continue;
            }
            for (PlayerWarehouse member : candidate.getSharedGroupWarehouses()) {
                if (member == changed) {
                    sync(server, candidate.getOwnerUuid());
                    break;
                }
            }
        }
    }

    public static void commit(ServerPlayer player, String reason) {
        if (player == null) {
            return;
        }
        MinecraftServer server = serverOf(player);
        if (server == null) {
            return;
        }
        commit(server, player.getUUID(), reason);
        if (player.containerMenu != null) {
            player.containerMenu.broadcastChanges();
        }
    }

    public static boolean commitIfChanged(ServerPlayer player, String reason, BooleanSupplier change) {
        if (change == null || !change.getAsBoolean()) {
            return false;
        }
        commit(player, reason);
        return true;
    }

    public static boolean commitIfWarehouseChanged(ServerPlayer player, PlayerWarehouse warehouse, String reason,
            BooleanSupplier change) {
        if (player == null || warehouse == null || change == null) {
            return false;
        }
        Map<UUID, Long> before = sharedGroupRevisionSnapshot(warehouse);
        boolean changed = change.getAsBoolean() || hasSharedGroupChanged(warehouse, before);
        if (!changed) {
            return false;
        }
        commit(player, reason);
        return true;
    }

    public static <T> T commitIfWarehouseChanged(ServerPlayer player, PlayerWarehouse warehouse, String reason,
            Supplier<T> change) {
        if (change == null) {
            return null;
        }
        if (player == null || warehouse == null) {
            return change.get();
        }
        Map<UUID, Long> before = sharedGroupRevisionSnapshot(warehouse);
        T result = change.get();
        if (hasSharedGroupChanged(warehouse, before)) {
            commit(player, reason);
        }
        return result;
    }

    public static <T> T transaction(ServerPlayer player, PlayerWarehouse warehouse, String reason,
            Function<WarehouseTransaction, T> change) {
        if (change == null) {
            return null;
        }
        if (player == null || warehouse == null) {
            return change.apply(WarehouseTransaction.noop());
        }

        WarehouseTransaction transaction = WarehouseTransaction.begin(warehouse);
        try {
            T result = change.apply(transaction);
            if (transaction.isCommitted()) {
                transaction.finish();
                commit(player, reason);
            } else {
                transaction.rollback();
            }
            return result;
        } catch (RuntimeException | Error throwable) {
            transaction.rollback();
            throw throwable;
        }
    }

    /**
     * 一次可回滚的仓库操作。
     *
     * <h2>为什么不再复制整表</h2>
     * 旧实现每次事务都把共享组内每个仓库的整张表复制一份，成本与<b>仓库规模</b>成正比。
     * 合成补料这类高频路径在大仓库上会明显卡顿——而绝大多数操作只改动几个 key。
     *
     * <h2>现在的做法</h2>
     * 每个成员仓库记录一份“改动过的 key -> 首次改动前的值”的撤销日志，回滚时写回。
     * 成本只与<b>本次改动量</b>成正比，与仓库里有多少物品无关。
     *
     * <p>日志条目数天然不超过仓库的 key 数（同一个 key 只记一次），所以最坏情况也只是
     * 回到旧实现的量级，不会更差。
     */
    public static final class WarehouseTransaction {
        /** 参与本次事务的成员仓库。 */
        private final List<PlayerWarehouse> members;
        private boolean committed;
        private boolean rolledBack;

        private WarehouseTransaction(List<PlayerWarehouse> members) {
            this.members = members;
        }

        private static WarehouseTransaction begin(PlayerWarehouse warehouse) {
            List<PlayerWarehouse> members = warehouse == null
                    ? List.of()
                    : warehouse.getSharedGroupWarehouses();
            for (PlayerWarehouse member : members) {
                member.beginUndoLog();
            }
            return new WarehouseTransaction(members);
        }

        private static WarehouseTransaction noop() {
            return new WarehouseTransaction(List.of());
        }

        public void commit() {
            this.committed = true;
        }

        public boolean isCommitted() {
            return committed;
        }

        /**
         * 正常结束事务：停止录制并丢弃撤销日志。
         *
         * <p>必须调用，否则录制会一直挂着，后续无关操作也会被记进一份永远不会用的日志。
         */
        private void finish() {
            for (PlayerWarehouse member : members) {
                member.endUndoLog(false);
            }
        }

        public void rollback() {
            if (rolledBack) {
                return;
            }
            rolledBack = true;
            for (PlayerWarehouse member : members) {
                member.endUndoLog(true);
            }
        }
    }

    public static Map<UUID, Long> sharedGroupRevisionSnapshot(PlayerWarehouse warehouse) {
        Map<UUID, Long> snapshot = new LinkedHashMap<>();
        if (warehouse == null) {
            return snapshot;
        }
        for (PlayerWarehouse member : warehouse.getSharedGroupWarehouses()) {
            snapshot.put(member.getOwnerUuid(), member.getStateRevision());
        }
        return snapshot;
    }

    public static boolean hasSharedGroupChanged(PlayerWarehouse warehouse, Map<UUID, Long> before) {
        if (warehouse == null || before == null) {
            return false;
        }
        Map<UUID, Long> after = sharedGroupRevisionSnapshot(warehouse);
        return !after.equals(before);
    }

    public static void sync(MinecraftServer server, UUID uuid) {
        // 按需同步：只重算并推送“客户端当前能看见的那一窗”，不再推整座仓库。
        // 窗口之外的变化不产生任何流量 —— 这正是仓库规模不再影响同步成本的原因。
        com.portablestorage.storage.sync.WarehouseWindowService.requestWindow(uuid);
    }

    /**
     * 强制重新推送窗口（加入游戏、重登、或客户端主动请求时使用）。
     *
     * <p>与 {@link #sync} 的区别只是跳过“内容没变就不发”的判断。
     */
public static void syncFull(MinecraftServer server, UUID uuid) {
        if (uuid == null) {
            return;
        }
        // 让指纹失效，下一次推送必定发生。
        com.portablestorage.storage.sync.WarehouseWindowService.invalidate(uuid);
        com.portablestorage.storage.sync.WarehouseWindowService.requestWindow(uuid);
    }


    public static void sync(ServerPlayer player) {
        if (player == null) {
            return;
        }
        MinecraftServer server = serverOf(player);
        if (server != null) {
            sync(server, player.getUUID());
        }
    }

    public static void syncFull(ServerPlayer player) {
        if (player == null) {
            return;
        }
        MinecraftServer server = serverOf(player);
        if (server != null) {
            syncFull(server, player.getUUID());
        }
    }

    /** 一个 tick 内所有待发送的同步在这里统一发出（合并重复 commit）。 */
    public static void flushSync(MinecraftServer server) {
        // 同 tick 内的多次触发合并成一次窗口推送。
        com.portablestorage.storage.sync.WarehouseWindowService.flush(server);
    }

    private static MinecraftServer serverOf(ServerPlayer player) {
        if (player.level() instanceof ServerLevel level) {
            return level.getServer();
        }
        return null;
    }
}