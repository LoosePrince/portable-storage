package com.portablestorage.storage.sync;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import com.portablestorage.PortableStorage;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.item.StressGeneratorItem;
import com.portablestorage.storage.service.WarehouseService;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

/**
 * 分批写入海量调试数据。
 *
 * <h2>为什么必须分批</h2>
 * 一次生成 100 万条目并在同一个 tick 内写完，会让服务器整整卡住数秒：
 * 主线程无法发送心跳与区块数据，玩家表现为“服务器未响应”，客户端还可能被踢出。
 * 因此这里按<b>每 tick 的时间预算</b>推进，而不是按条数 ——
 * 固定的条数会让“单条很大”的情况仍然卡顿，时间预算能自然适配任何数据规模。
 *
 * <h2>为什么状态里保留 Random 而不是重放</h2>
 * 用“同一种子重放到第 N 条”可以做到完全不保存状态，但那是每 tick O(已写入条数)
 * 的空转，整体退化成 O(n²)：100 万条会额外消耗天文数字的 CPU。
 * 因此任务持有一个 {@link Random} 与生成迭代器：内存是常数级，每 tick 只做新增的那部分工作。
 *
 * <h2>事务边界</h2>
 * 事务不能跨越 tick（长时间持有撤销日志会与其它操作纠缠，回滚语义也难以推理），
 * 所以每个 tick 独立开一个事务：批内原子，批间互不拖累。
 * 代价是任务被取消时已写入的批次会保留 —— 对调试数据这是合理取舍，
 * 比“取消就丢掉几百万条已生成数据”更符合预期。
 */
public final class StressWriteTask {
    /** 每个任务最多占用主线程的时间（毫秒）。1.5 ms 远低于 50 ms 的 tick 预算。 */
    private static final long TICK_BUDGET_NANOS = 1_500_000L;
    /** 进度推送的最小间隔：动作栏每秒刷一次即可，太频繁会盖住玩家视野。 */
    private static final long PROGRESS_INTERVAL_NANOS = 500_000_000L;

    /** UUID -> 进行中的任务。 */
    private static final Map<UUID, Job> JOBS = new HashMap<>();

    private StressWriteTask() {
    }

    /** 一个进行中的写入任务：只保存“生成器 + 进度”，不保存已生成的物品。 */
    private static final class Job {
        private final UUID playerUuid;
        private final int total;
        private final long seed;
        /** 生成迭代器：由 StressGeneratorItem 驱动，内部持有 Random 与循环位置。 */
        private final java.util.Iterator<ItemStack> source;
        private int done;
        private ItemStack pending;
        private long remaining;
        private long finalSequence = -1;
        private final long startedAtNanos;
        private long lastProgressNanos;
        private int lastReportedPercent = -1;
        /**
         * 该任务的版本折叠是否已经结束。
         *
         * <p>折叠必须且只能结束一次：漏掉会让版本号永远不推进（界面/同步停在旧状态），
         * 重复会多推进一次（无害，但说明存在未预期的路径）。用这个标记做断言式保护。
         */
        private boolean deferralEnded;

        private Job(UUID playerUuid, int total, long seed, java.util.Iterator<ItemStack> source) {
            this.playerUuid = playerUuid;
            this.total = total;
            this.seed = seed;
            this.source = source;
            this.startedAtNanos = System.nanoTime();
        }
    }

    /** 是否已有任务在跑（避免重复点击叠加两个百万级任务）。 */
    public static boolean isRunning(UUID uuid) {
        return JOBS.containsKey(uuid);
    }

    /**
     * 取消某个玩家的任务。
     *
     * <p>已写入的数据会保留（分批任务的语义就是“写进去的算数”），
     * 但必须补一次提交，否则这部分数据既不落盘也不会同步给客户端。
     *
     * @return 是否确实有任务被取消
     */
    public static boolean cancel(MinecraftServer server, UUID uuid) {
        Job job = JOBS.remove(uuid);
        if (job == null) {
            return false;
        }
        ServerPlayer player = server == null ? null : server.getPlayerList().getPlayer(uuid);
        // 与 abort 同理：即使玩家已断线，也要能拿到仓库以结束折叠。
        PlayerWarehouse warehouse = server == null ? null : WarehouseService.get(server, uuid);
        if (warehouse != null && !job.deferralEnded) {
            // 结束版本折叠，让已写入的部分真正生效（推进版本、通知、可同步）。
            job.deferralEnded = true;
            warehouse.endDeferredVersion();
        }
        if (player != null) {
            WarehouseService.commit(player, "debug_stress_generator.cancel");
            player.sendSystemMessage(Component.translatable("item.portablestorage.debug.stress.cancelled",
                    job.done, job.total).withStyle(ChatFormatting.YELLOW));
        }
        return true;
    }

    /** 当前进行中的任务数（调试 HUD 用）。 */
    public static int activeCount() {
        return JOBS.size();
    }

    /**
     * 某个玩家当前任务的快照，供调试 HUD 显示。
     *
     * @return 没有任务时为 {@code null}
     */
    public static Progress progressOf(UUID uuid) {
        Job job = JOBS.get(uuid);
        if (job == null) {
            return null;
        }
        long elapsedMs = (System.nanoTime() - job.startedAtNanos) / 1_000_000L;
        double etaSeconds = -1;
        if (job.done > 0 && elapsedMs > 0) {
            etaSeconds = (double) elapsedMs / job.done * (job.total - job.done) / 1000.0;
        }
        return new Progress(job.done, job.total, elapsedMs, etaSeconds);
    }

    /** 进行中任务的只读快照。 */
    public record Progress(int done, int total, long elapsedMillis, double etaSeconds) {
        public int percent() {
            return total <= 0 ? 100 : (int) (done * 100L / total);
        }
    }

    /**
     * 启动一个分批写入任务。
     *
     * @return 是否成功启动（已有任务在跑时返回 {@code false}）
     */
    public static boolean start(ServerPlayer player, StressGeneratorItem.Mode mode, long seed) {
        if (player == null || mode == null) {
            return false;
        }
        UUID uuid = player.getUUID();
        if (JOBS.containsKey(uuid)) {
            return false;
        }
        // 先确认仓库可用再登记任务：否则可能出现“任务已登记但折叠没开”的不一致状态。
        PlayerWarehouse warehouse = WarehouseService.get(player);
        if (warehouse == null) {
            return false;
        }
        java.util.Iterator<ItemStack> source = StressGeneratorItem.stream(mode, seed);
        Job job = new Job(uuid, mode.count(), seed, source);
        JOBS.put(uuid, job);
        // 整个任务期间折叠版本推进：否则每 tick 都会触发一次整表重建 + 排序。
        // 注意：这里必须且只能调用一次。调用两次会让折叠深度多一层，
        // 而结束路径只会调用一次 endDeferredVersion()，版本号便永远不会推进。
        warehouse.beginDeferredVersion();
        PortableStorage.LOGGER.info("[debug] stress write started: player={} mode={} total={} seed={}",
                player.getScoreboardName(), mode.id(), mode.count(), seed);
        return true;
    }

    /** 推进所有任务。在服务器 tick 末尾调用。 */
    public static void tick(MinecraftServer server) {
        if (server == null || JOBS.isEmpty()) {
            return;
        }
        for (Job job : new ArrayList<>(JOBS.values())) {
            ServerPlayer player = server.getPlayerList().getPlayer(job.playerUuid);
            if (player == null || player.hasDisconnected()) {
                abort(job, server);
                continue;
            }
            PlayerWarehouse warehouse = WarehouseService.get(player);
            if (warehouse == null) {
                abort(job, server);
                continue;
            }
            if (warehouse.ledger() != null && !warehouse.ledger().world().ready()) {
                abort(job,server);
                player.sendSystemMessage(Component.translatable("item.portablestorage.debug.stress.failed", job.done)
                        .withStyle(ChatFormatting.RED));
                continue;
            }
            if (!advance(job, player, warehouse)) {
                JOBS.remove(job.playerUuid);
            }
        }
    }

    /**
     * 中止任务（玩家断线 / 仓库不可用）。
     *
     * <p>必须结束版本折叠，否则该仓库的版本号会永远停在中止时的那一刻。
     */
    private static void abort(Job job, MinecraftServer server) {
        JOBS.remove(job.playerUuid);
        if (job.deferralEnded) {
            return;
        }
        job.deferralEnded = true;
        // 注意不能用 server.getPlayerList().getPlayer(uuid) 再查仓库：
        // 断线时玩家已经不在列表里，查不到就会漏掉 endDeferredVersion()，
        // 该仓库的折叠深度便永远大于 0（版本号停滞、无法同步）。
        // WarehouseService.get(server, uuid) 直接按 UUID 从存档数据取仓库，断线也能拿到。
        PlayerWarehouse warehouse = server == null ? null : WarehouseService.get(server, job.playerUuid);
        if (warehouse != null) {
            warehouse.endDeferredVersion();
        }
    }

    /**
     * 推进一个任务。
     *
     * @return 任务是否仍在进行
     */
    private static boolean advance(Job job, ServerPlayer player, PlayerWarehouse warehouse) {
        long deadline = System.nanoTime() + TICK_BUDGET_NANOS;
        // 刻意<b>不</b>用 WarehouseService.transaction：
        // 事务会为整批维护撤销日志，而这里的数据量以百万计，日志反而成了新的开销；
        // 而且调试数据写坏了大不了清空重来，不需要回滚语义。
        //
        // 版本折叠在任务开始时开启、结束时关闭（见 start/finish），
        // 因此这里每 tick 只做纯粹的写入，不推进可见版本号、不触发缓存重建。
        // 否则每 tick 都会让下一次窗口推送重建并排序整座仓库 ——
        // 写 75 秒就是上千次 100 万条的重排，这才是“写完就卡死”的真正原因。
        warehouse.batchChanges(() -> {
            while (job.done < job.total && System.nanoTime() < deadline) {
                if (job.pending == null) {
                    job.pending = job.source.next();
                    job.remaining = job.pending.getCount();
                }
                job.remaining -= warehouse.insertItemToUnified(job.pending, job.remaining, false);
                if (job.remaining != 0) break;
                job.pending = null;
                job.done++;
            }
        });

        reportProgress(player, job);
        if (job.done >= job.total) {
            if (warehouse.ledger() != null) {
                var world = warehouse.ledger().world();
                if (job.finalSequence < 0) {
                    world.flush(false);
                    if (world.hasPendingChanges()) return true;
                    job.finalSequence = world.submitted();
                }
                if (world.engine().durableSequence() < job.finalSequence) return true;
            }
            long elapsedMs = (System.nanoTime() - job.startedAtNanos) / 1_000_000L;
            // 结束版本折叠：一次性推进版本号并通知 —— 此后窗口推送才会重新排序，
            // 也只排这一次（而不是每 tick 都排）。
            warehouse.endDeferredVersion();
            job.deferralEnded = true;
            // 全部写完后才提交一次：存档落盘、客户端收一次窗口、界面刷新一次。
            WarehouseService.commit(player, "debug_stress_generator");
            player.sendSystemMessage(Component.translatable(
                    "item.portablestorage.debug.stress.completed", job.total, String.format("%.2f", elapsedMs / 1000.0))
                    .withStyle(ChatFormatting.GREEN));
            PortableStorage.LOGGER.info("[debug] stress write finished: player={} total={} elapsedMs={}",
                    player.getScoreboardName(), job.total, elapsedMs);
            return false;
        }
        return true;
    }

    /** 推送进度（限频，避免动作栏被刷屏）。 */
    private static void reportProgress(ServerPlayer player, Job job) {
        long now = System.nanoTime();
        int percent = (int) (job.done * 100L / job.total);
        if (percent == job.lastReportedPercent && now - job.lastProgressNanos < PROGRESS_INTERVAL_NANOS) {
            return;
        }
        job.lastProgressNanos = now;
        job.lastReportedPercent = percent;
        long elapsedMs = (now - job.startedAtNanos) / 1_000_000L;
        // 估算剩余时间：按已完成部分的平均速率线性外推。刚启动时样本太少，不显示。
        String eta = "--";
        if (job.done > 0 && elapsedMs > 0) {
            double perItemMs = (double) elapsedMs / job.done;
            eta = String.format("%.1f", perItemMs * (job.total - job.done) / 1000.0);
        }
        player.sendSystemMessage(Component.translatable(
                "item.portablestorage.debug.stress.progress",
                job.done, job.total, percent, String.format("%.1f", elapsedMs / 1000.0), eta)
                .withStyle(ChatFormatting.AQUA), true);
    }
}