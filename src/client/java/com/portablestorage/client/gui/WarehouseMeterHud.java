package com.portablestorage.client.gui;

import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.item.WarehouseMeterItem;
import com.portablestorage.network.S2CDebugStatsPayload;
import com.portablestorage.storage.sync.ClientWarehouseState;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/**
 * 调试仪表的屏幕显示（HUD）。
 *
 * <p>分两块：
 * <ul>
 *   <li><b>服务端</b>：最近一次 {@link S2CDebugStatsPayload} 的内容（由服务端每秒推送）；</li>
 *   <li><b>客户端</b>：本地镜像自己的条目数、以及分页装配 / 增量接收的状态。</li>
 * </ul>
 *
 * <p>显示放在左上角、只在不打开任何界面时绘制，避免挡住仓库与背包。
 * 中英双语由 {@link WarehouseMeterLanguage} 控制（右键仪表切换）。
 */
public final class WarehouseMeterHud {
    /** 最近一次收到的服务端统计；玩家放下仪表后清空。 */
    private static S2CDebugStatsPayload serverStats;
    /** 收到统计的时间（客户端毫秒），用于显示“数据有多旧”。 */
    private static long receivedAtMillis;
    /** 客户端侧累计：收到的窗口数（按需同步主通道）。 */
    private static int clientWindowPackets;
    /** 最近一窗的条目数 / 服务端告知的总条目数。 */
    private static int clientWindowEntries;
    private static int clientWindowTotal;
    /** 已收到的字节估算（客户端按包内记录条数估算，仅作量级参考）。 */
    private static long clientEstimatedBytes;

    private static final int LINE_HEIGHT = 10;
    private static final int MARGIN = 4;

    private WarehouseMeterHud() {
    }

    public static void acceptServerStats(S2CDebugStatsPayload payload) {
        serverStats = payload;
        receivedAtMillis = System.currentTimeMillis();
    }

    /** 收到一次可见窗口（按需同步的主通道）。 */
    public static void onClientWindow(int entries, int totalEntries) {
        clientWindowPackets++;
        clientWindowEntries = entries;
        clientWindowTotal = totalEntries;
        clientEstimatedBytes += estimateDeltaBytes(entries);
    }

    private static long estimateDeltaBytes(int records) {
        // 每条记录约几十字节（VarInt 字段 + key 的 NBT）；这里只要量级，不追求精确。
        return 48L * Math.max(1, records);
    }

    public static void clear() {
        serverStats = null;
        receivedAtMillis = 0;
        clientEstimatedBytes = 0;
        clientWindowPackets = 0;
        clientWindowEntries = 0;
        clientWindowTotal = 0;
    }

    public static void render(GuiGraphicsExtractor graphics, Minecraft client) {
        if (client.player == null || ClientScreens.current(client) != null) {
            return;
        }
        if (!WarehouseMeterItem.isHeldBy(client.player)) {
            // 放下仪表后清空，避免下次拿起时显示上一次会话的旧数据。
            if (serverStats != null) {
                clear();
            }
            return;
        }

        PlayerWarehouse warehouse = ClientWarehouseState.current();
        int x = MARGIN;
        int y = MARGIN;
        int line = 0;

        graphics.text(client.font, Component.literal("Warehouse Meter").withStyle(ChatFormatting.AQUA),
                x, y + line++ * LINE_HEIGHT, 0xFFFFFFFF);

        // ---- 服务端 ----
        int serverColor = serverStats == null ? 0xFFFF5555 : 0xFF55FF55;
        graphics.text(client.font, Component.literal(tr("服务端", "server") + ": "
                        + (serverStats == null ? tr("无数据", "no data") : tr("实时", "live"))),
                x, y + line++ * LINE_HEIGHT, serverColor);

        if (serverStats != null) {
            addLine(graphics, client, x, y, line++, "  " + tr("种类", "types") + "="
                    + serverStats.warehouseTypes()
                    + " " + tr("总数", "total") + "=" + serverStats.warehouseTotalAmount()
                    + " " + tr("成员", "members") + "=" + serverStats.sharedMembers());
            addLine(graphics, client, x, y, line++, "  " + tr("窗口", "windows") + ": "
                    + serverStats.windowPackets() + tr("包", "p") + "/"
                    + human(serverStats.windowBytes()) + " " + tr("条目", "recs") + "="
                    + serverStats.windowEntries());
            addLine(graphics, client, x, y, line++, "  " + tr("异常", "errors") + "="
                    + serverStats.errors()
                    + " " + tr("最近", "last") + "=" + human(serverStats.lastPacketBytes()));
            long ageMillis = System.currentTimeMillis() - receivedAtMillis;
            addLine(graphics, client, x, y, line++, "  " + tr("延迟", "age") + "=" + ageMillis + "ms"
                    + " " + tr("版本", "rev") + "=" + serverStats.storageRevision());
        }

        // ---- 海量写入进度（仅在有任务时显示）----
        if (serverStats != null && serverStats.stressTotal() > 0) {
            renderStressProgress(graphics, client, x, y, line++);
        }

        // ---- 客户端 ----
        graphics.text(client.font, Component.literal(tr("客户端", "client") + ":").withStyle(ChatFormatting.GRAY),
                x, y + line++ * LINE_HEIGHT, 0xFFFFFFFF);
        if (warehouse != null) {
            // 窗口模式下本地只有一窗数据（getStorageList 为空），要显示窗口条目数与服务端总数。
            String entriesText = warehouse.isWindowMode()
                    ? warehouse.getRemoteWindowSize() + "/" + warehouse.getRemoteTotalEntries()
                    : String.valueOf(warehouse.getStorageList().size());
            addLine(graphics, client, x, y, line++, "  " + tr("条目", "entries") + "="
                    + entriesText
                    + " " + tr("启用", "enabled") + "=" + warehouse.isEnabled());
            addLine(graphics, client, x, y, line++, "  " + tr("已应用", "applied") + "="
                    + ClientWarehouseState.isSnapshotApplied()
                    + " " + tr("装配中", "assembling") + "=" + ClientWarehouseState.isAssembling());
        } else {
            addLine(graphics, client, x, y, line++, "  " + tr("无仓库", "no warehouse"));
        }
        addLine(graphics, client, x, y, line++, "  " + tr("接收", "recv") + ": "
                + tr("窗口", "windows") + "=" + clientWindowPackets
                + " " + tr("条目", "recs") + "=" + clientWindowEntries
                + "/" + clientWindowTotal);
        addLine(graphics, client, x, y, line++, "  " + tr("估算字节", "estBytes") + "="
                + human(clientEstimatedBytes));
    }

    /**
     * 绘制海量写入的进度条。
     *
     * <p>用进度条而不是纯文本：100 万条要跑十几秒，纯数字很难一眼看出还剩多少。
     */
    private static void renderStressProgress(GuiGraphicsExtractor graphics, Minecraft client, int x, int baseY,
            int lineIndex) {
        int y = baseY + lineIndex * LINE_HEIGHT;
        int percent = (int) (serverStats.stressDone() * 100L / serverStats.stressTotal());
        String eta = serverStats.stressEtaSeconds() < 0
                ? "--"
                : String.format("%.1f", serverStats.stressEtaSeconds());
        graphics.text(client.font,
                tr("写入", "write") + ": " + serverStats.stressDone() + "/" + serverStats.stressTotal()
                        + " (" + percent + "%) " + String.format("%.1f", serverStats.stressElapsedMillis() / 1000.0)
                        + tr("s 已用", "s elapsed") + ", " + tr("剩余 ", "ETA ") + eta + "s",
                x, y, 0xFFFFCC55);

        // 进度条：宽度固定 140 px，避免它随窗口宽度抖动。
        int barY = y + LINE_HEIGHT - 2;
        int barWidth = 140;
        int filled = (int) (barWidth * (percent / 100.0));
        graphics.fill(x, barY, x + barWidth, barY + 3, 0xFF444444);
        graphics.fill(x, barY, x + filled, barY + 3, 0xFF55FF55);
    }

    private static String tr(String zh, String en) {
        return WarehouseMeterLanguage.pick(zh, en);
    }

    private static void addLine(GuiGraphicsExtractor graphics, Minecraft client, int x, int baseY, int line,
            String text) {
        graphics.text(client.font, text, x, baseY + line * LINE_HEIGHT, 0xFFDDDDDD);
    }

    private static String human(long bytes) {
        if (bytes < 1024) {
            return bytes + "B";
        }
        if (bytes < 1024 * 1024) {
            return String.format("%.1fK", bytes / 1024.0);
        }
        return String.format("%.2fM", bytes / (1024.0 * 1024.0));
    }
}