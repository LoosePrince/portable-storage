package com.portablestorage.storage.sync;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.portablestorage.client.gui.WarehouseStateSync;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.component.WarehouseEntry;
import com.portablestorage.config.ModConfig;
import com.portablestorage.network.C2SRequestWarehouseSnapshotPayload;
import com.portablestorage.network.S2CWarehouseWindowPayload;
import com.portablestorage.storage.key.ItemWarehouseKey;
import com.portablestorage.util.CompatibilityDebug;
import com.portablestorage.util.WarehouseSetting;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.item.ItemStack;

/**
 * 客户端仓库镜像。
 *
 * <h2>只持有可见窗口</h2>
 * 客户端<b>不保存整座仓库</b>，只保存服务端推送的当前可见窗口（通常 6 行 × 9 格）。
 * 仓库有 100 万条物品时，客户端的常驻内存与带宽依然是一屏的量。
 *
 * <p>这是相对于早期设计的根本改变。早期假设“客户端持有完整镜像”，于是需要
 * 分页装配、增量游标、超时重试、条目上限……这些机制在百万级下必然失败。
 * 现在这些全部不需要了：窗口是整体替换的，一窗最多几十条。
 *
 * <h2>为什么窗口由服务端决定</h2>
 * 滚动位置与搜索文本本来就已经同步到服务端，服务端据此算出的窗口与客户端要画的内容
 * 天然一致，不需要额外协商“我要哪一段”。
 */
public final class ClientWarehouseState {
    private static PlayerWarehouse currentWarehouse;
    private static UUID currentOwnerUuid;
    /** 是否已收到过至少一窗数据（调试与首次渲染判断用）。 */
    private static boolean windowReceived;
    private static boolean requestInFlight;
    private static long requestedAt;
    private static boolean warnedIncompatible;
    /** 最近一次已应用的窗口代号，用于丢弃乱序到达的旧窗口。 */
    private static long lastWindowGeneration = -1;
    /** 配置界面里修改过仓库偏好，等待本会话收到首个窗口后同步到仓库。 */
    private static boolean warehousePreferencesSyncQueued;

    private ClientWarehouseState() {
    }

    public static PlayerWarehouse current() {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null) {
            return null;
        }
        return current(client.player, client.player.getUUID());
    }

    public static PlayerWarehouse current(net.minecraft.world.entity.player.Player player, UUID uuid) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null) {
            return null;
        }

        // 只管理本地玩家的仓库：非本地实体（假人等）一律忽略。
        ensureWarehouse(client.player.getUUID());
        if (!windowReceived && !requestInFlight) {
            requestWindow();
        }
        return currentWarehouse;
    }

    // ========== 调试状态 ==========

    /** 客户端是否已收到过窗口数据（调试 HUD 用）。 */
    public static boolean isSnapshotApplied() {
        return windowReceived;
    }

    /** 保留以兼容既有调用点：窗口模式下不再有“装配中”状态。 */
    public static boolean isAssembling() {
        return false;
    }

    private static Object lastMenu;
    public static long generation() { return lastWindowGeneration; }

    public static int receivedPages() {
        return (int) lastWindowGeneration;
    }

    // ========== 接收 ==========

    /**
     * 处理服务端推送的可见窗口。
     *
     * <p>窗口是整体替换的：不做增量合并，也不需要“收齐再说”。
     */
    public static void acceptWindow(S2CWarehouseWindowPayload payload) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || payload == null) {
            return;
        }
        // 过期窗口：客户端操作过快时可能连续收到多次推送，只应用最新的。
        if (payload.generation() <= lastWindowGeneration) {
            return;
        }
        lastWindowGeneration = payload.generation();

        ensureWarehouse(client.player.getUUID());
        PlayerWarehouse warehouse = currentWarehouse;
        if (warehouse == null) {
            return;
        }

        List<WarehouseEntry> entries = new ArrayList<>(payload.entries().size());
        for (WarehouseWireCodec.Record record : payload.entries()) {
            ItemStack stack = record.key() instanceof ItemWarehouseKey itemKey
                    ? itemKey.toStack()
                    : ItemStack.EMPTY;
            WarehouseEntry entry = new WarehouseEntry(stack, record.amount());
            entry.setLastUpdated(record.lastTouched());
            entry.setSortOrdinal(record.ordinal());
            entry.setPinned(record.pinned());
            entries.add(entry);
        }
        warehouse.applyRemoteWindow(entries, payload.totalEntries(), payload.scrollOffset(),
                payload.visibleRows());
        if (payload.state() != null) {
            payload.state().applyTo(warehouse);
        }
        windowReceived = true;
        requestInFlight = false;
        com.portablestorage.client.gui.WarehouseMeterHud.onClientWindow(
                payload.entries().size(), payload.totalEntries());
        CompatibilityDebug.logOnce("window", "sync", () -> "on-demand window sync active");

        if (warehousePreferencesSyncQueued) {
            warehousePreferencesSyncQueued = false;
            syncStoredWarehousePreferences(warehouse);
        }
    }

    // ========== 会话生命周期 ==========

    public static void onPlayReady(Minecraft client) {
        beginSession(client);
        requestWindow();
    }

    public static void tick(Minecraft client) {
        if (client == null || client.player == null) {
            return;
        }
        current(client.player, client.player.getUUID());
        if (lastMenu != client.player.containerMenu || (requestInFlight && System.nanoTime() - requestedAt > 5_000_000_000L)) {
            requestInFlight = false;
            lastMenu = client.player.containerMenu;
            requestWindow();
        }
    }

    /** 请求服务端推送一次当前窗口（首次进入、或窗口状态丢失时）。 */
    public static void requestWindow() {
        var player = Minecraft.getInstance().player;
        if (player == null || requestInFlight || !ClientPlayNetworking.canSend(C2SRequestWarehouseSnapshotPayload.TYPE)) return;
        if (!ClientPlayNetworking.canSend(com.portablestorage.network.C2SClickWarehouseSlotPayload.TYPE)) {
            if (!warnedIncompatible) player.sendSystemMessage(net.minecraft.network.chat.Component.translatable("message.portablestorage.protocol"));
            warnedIncompatible = true;
            return;
        }
        requestInFlight = true;
        requestedAt = System.nanoTime();
        lastMenu = player.containerMenu;
        CompatibilityDebug.log("sync", () -> "requesting warehouse window");
        ClientPlayNetworking.send(new C2SRequestWarehouseSnapshotPayload());
    }

    /** 兼容旧调用名。 */
    public static void requestSnapshot() {
        requestWindow();
    }

    public static void clear() {
        lastMenu = null;
        warnedIncompatible = false;
        currentWarehouse = null;
        currentOwnerUuid = null;
        windowReceived = false;
        requestInFlight = false;
        lastWindowGeneration = -1;
        com.portablestorage.client.gui.WarehouseMeterHud.clear();
    }

    /**
     * 配置界面（含主菜单 ModMenu 进入）修改仓库偏好后调用。
     * 进入世界并成功应用首个窗口时，这些本地偏好会被同步到当前玩家的仓库。
     */
    public static void markWarehousePreferencesDirty() {
        warehousePreferencesSyncQueued = true;
    }

    private static void syncStoredWarehousePreferences(PlayerWarehouse warehouse) {
        if (warehouse == null) {
            return;
        }
        WarehouseStateSync.applySetting(warehouse, WarehouseSetting.SORT_MODE, ModConfig.warehouseSortMode);
        WarehouseStateSync.sendSetting(WarehouseSetting.SORT_MODE, ModConfig.warehouseSortMode);
        int ascending = ModConfig.warehouseAscending ? 1 : 0;
        WarehouseStateSync.applySetting(warehouse, WarehouseSetting.SORT_ORDER, ascending);
        WarehouseStateSync.sendSetting(WarehouseSetting.SORT_ORDER, ascending);
        int quick = ModConfig.warehouseQuickInteraction ? 1 : 0;
        WarehouseStateSync.applySetting(warehouse, WarehouseSetting.QUICK_INTERACTION, quick);
        WarehouseStateSync.sendSetting(WarehouseSetting.QUICK_INTERACTION, quick);
        int smartCollapse = ModConfig.warehouseSmartCollapse ? 1 : 0;
        WarehouseStateSync.applySetting(warehouse, WarehouseSetting.SMART_COLLAPSE, smartCollapse);
        WarehouseStateSync.sendSetting(WarehouseSetting.SMART_COLLAPSE, smartCollapse);
        int craftRefill = ModConfig.warehouseCraftRefill ? 1 : 0;
        WarehouseStateSync.applySetting(warehouse, WarehouseSetting.CRAFT_REFILL, craftRefill);
        WarehouseStateSync.sendSetting(WarehouseSetting.CRAFT_REFILL, craftRefill);
    }

    private static void beginSession(Minecraft client) {
        UUID ownerUuid = client != null && client.player != null ? client.player.getUUID() : null;
        if (ownerUuid == null) {
            clear();
            return;
        }

        boolean canKeepMenuBoundWarehouse = currentWarehouse != null && ownerUuid.equals(currentOwnerUuid);
        if (!canKeepMenuBoundWarehouse) {
            currentOwnerUuid = ownerUuid;
            currentWarehouse = newWindowWarehouse(ownerUuid);
        } else if (windowReceived) {
            currentWarehouse.loadFromNbt(new net.minecraft.nbt.CompoundTag(), RegistryAccess.EMPTY);
        }

        windowReceived = false;
        requestInFlight = false;
        lastWindowGeneration = -1;
    }

    /**
     * 构造一个“按需同步”的客户端镜像。
     *
     * <p>它从一开始就被标记为窗口模式：客户端永远不会有全量数据，
     * 任何试图在本地重建完整列表的路径都会得到“只有一窗”的结果。
     */
    private static PlayerWarehouse newWindowWarehouse(UUID ownerUuid) {
        PlayerWarehouse warehouse = new PlayerWarehouse(ownerUuid, __ -> {
        });
        warehouse.setWindowMode(true);
        return warehouse;
    }

    private static void ensureWarehouse(UUID ownerUuid) {
        if (currentWarehouse != null && ownerUuid != null && ownerUuid.equals(currentOwnerUuid)) {
            return;
        }
        currentOwnerUuid = ownerUuid;
        currentWarehouse = newWindowWarehouse(ownerUuid);
        windowReceived = false;
    }
}