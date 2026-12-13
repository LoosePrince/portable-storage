package com.portablestorage.item;

import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.storage.service.WarehouseService;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;

/**
 * 仓库调试仪表。
 *
 * <p>“手持即显示”需要服务端把仓库与同步统计送到客户端，但物品本身在客户端并不知道
 * 服务端的数据量。因此这里采用“手持时每秒询问一次”的模式：
 * <ul>
 *   <li>服务端：每 tick 检查每个玩家是否手持，按秒发送一次 {@code S2CDebugStatsPayload}；</li>
 *   <li>客户端：把最近一次收到的统计渲染在屏幕左上角，并在收到时按需写日志。</li>
 * </ul>
 *
 * <p>为什么用轮询而不是“右键才查一次”：调试时想看的是<b>变化过程</b>
 * （例如生成 5000 个物品后同步如何分批），一次性快照无法体现。
 *
 * <h2>操作</h2>
 * <ul>
 *   <li>右键：切换 HUD 语言（中文 / 跟随游戏语言），立即生效并写入客户端配置。</li>
 *   <li>潜行 + 右键：立即输出一次完整汇总到聊天栏与服务端日志。</li>
 * </ul>
 *
 * <p>语言切换必须发生在客户端（服务端不该知道客户端 UI 语言），而客户端逻辑在 split
 * sourceset 下无法从主源码集直接引用，因此这里通过 {@link ClientHooks} 做一次性反射桥接。
 */
public class WarehouseMeterItem extends Item {
    public WarehouseMeterItem(Properties properties) {
        super(properties);
    }

    /** 玩家是否手持（主手或副手）调试仪表。 */
    public static boolean isHeldBy(Player player) {
        if (player == null) {
            return false;
        }
        return player.getMainHandItem().is(WarehouseDebugItems.WAREHOUSE_METER)
                || player.getOffhandItem().is(WarehouseDebugItems.WAREHOUSE_METER);
    }

    @Override
    public InteractionResult use(Level level, Player player, InteractionHand hand) {
        if (level.isClientSide()) {
            ClientHooks.toggleHudLanguage(player);
            return InteractionResult.SUCCESS;
        }
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return InteractionResult.PASS;
        }
        if (!player.isShiftKeyDown()) {
            return InteractionResult.SUCCESS; // 普通右键只切换语言，已在客户端处理
        }
        PlayerWarehouse warehouse = WarehouseService.get(serverPlayer);
        if (warehouse == null) {
            return InteractionResult.PASS;
        }
        // 潜行右键立即输出一次完整汇总，方便在无法看 HUD 的场合（服务端控制台）排查。
        com.portablestorage.storage.sync.WarehouseSyncDebugReporter.reportNow(serverPlayer, warehouse, true);
        serverPlayer.sendSystemMessage(Component.translatable("item.portablestorage.debug.meter.snapshot")
                .withStyle(ChatFormatting.GREEN));
        return InteractionResult.SUCCESS;
    }

    /**
     * 主源码集到客户端代码的桥。
     *
     * <p>为什么用反射而不是直接 import：Loom 的 {@code splitEnvironmentSourceSets} 让客户端类
     * 只存在于 client sourceset，主源码集看不到它们。直接引用会在服务端环境产生
     * {@code NoClassDefFoundError}。
     *
     * <p>反射只在“右键仪表”这一下发生，成本无关紧要；失败时（例如纯服务端环境）静默忽略。
     */
    private static final class ClientHooks {
        private static final String TARGET = "com.portablestorage.client.gui.WarehouseMeterLanguage";
        private static boolean unavailable;

        static void toggleHudLanguage(Player player) {
            if (unavailable) {
                return;
            }
            try {
                Class<?> type = Class.forName(TARGET);
                type.getMethod("toggle", Player.class).invoke(null, player);
            } catch (ReflectiveOperationException | LinkageError e) {
                unavailable = true; // 纯服务端 / 类不存在：以后不再尝试
            }
        }
    }
}