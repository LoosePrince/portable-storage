package com.portablestorage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.portablestorage.command.PortableStorageCommand;
import com.portablestorage.config.ModConfig;
import com.portablestorage.event.PlayerDeathEventHandler;
import com.portablestorage.item.ModItems;
import com.portablestorage.network.ModNetworking;
import com.portablestorage.network.SyncConfigPayload;
import com.portablestorage.screen.ModScreenHandlers;
import com.portablestorage.upgrade.HopperUpgrade;
import com.portablestorage.upgrade.TrashCanUpgrade;
import com.portablestorage.util.CompatibilityDebug;
import com.portablestorage.util.FakePlayerUtils;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import com.portablestorage.storage.world.WorldDirectory;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.item.ItemStack;

public class PortableStorage implements ModInitializer {
    public static final String MOD_ID = "portablestorage";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    @Override
    public void onInitialize() {
        ModConfig.load();
        com.portablestorage.block.ModBlocks.registerModBlocks();
        com.portablestorage.block.entity.ModBlockEntities.registerModBlockEntities();
        com.portablestorage.entity.ModEntities.registerModEntities();
        net.fabricmc.fabric.api.object.builder.v1.entity.FabricDefaultAttributeRegistry.register(
                com.portablestorage.entity.ModEntities.RIFT_AVATAR,
                com.portablestorage.entity.RiftAvatarEntity.createAttributes());
        ModItems.registerModItems();
        com.portablestorage.item.WarehouseDebugItems.register();
        com.portablestorage.item.ModCreativeTab.register();

        // Register Upgrades
        com.portablestorage.upgrade.UpgradeRegistry.register(new TrashCanUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry.register(new com.portablestorage.upgrade.WorkbenchUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry.register(new HopperUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry.register(new com.portablestorage.upgrade.BarrelUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry.register(new com.portablestorage.upgrade.RiftUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry.register(new com.portablestorage.upgrade.SpectralArrowUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry.register(new com.portablestorage.upgrade.BedUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry.register(new com.portablestorage.upgrade.ExperienceUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry.register(new com.portablestorage.upgrade.PistonUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry.register(new com.portablestorage.upgrade.ToolUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry
                .register(new com.portablestorage.upgrade.EnchantedGoldenAppleUpgrade());
        com.portablestorage.upgrade.UpgradeRegistry.register(new com.portablestorage.upgrade.ConduitUpgrade());

        ModScreenHandlers.register();
        ModNetworking.registerC2SPayloads();
        ModNetworking.registerS2CPayloads();
        ModNetworking.registerServerReceivers();
        ServerLifecycleEvents.SERVER_STARTING.register(WorldDirectory::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> WorldDirectory.get(server).stopping());
        ServerLifecycleEvents.BEFORE_SAVE.register((server, flush, force) -> WorldDirectory.get(server).beforeSave(flush));
        ServerLifecycleEvents.AFTER_SAVE.register((server, flush, force) -> WorldDirectory.get(server).afterSave());
        ServerLifecycleEvents.SERVER_STOPPED.register(WorldDirectory::stop);
        com.portablestorage.testing.WarehouseTrials.register();
        PlayerDeathEventHandler.register();
        com.portablestorage.event.WarehouseActivationHandler.register();
        com.portablestorage.event.SpaceRiftEventHandler.register();

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            PortableStorageCommand.register(dispatcher);
        });

        // Player Join Event - Ignore Fake Players
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            var player = handler.getPlayer();
            if (FakePlayerUtils.isFakePlayer(player)) {
                CompatibilityDebug.log("lifecycle", () -> "skipped fake player join handling: " + player.getClass().getName());
                return;
            }

            var warehouse = com.portablestorage.storage.service.WarehouseService.get(player);
            if (warehouse == null) return;

            com.portablestorage.storage.service.WarehouseService.commitIfWarehouseChanged(player, warehouse,
                    "player_join.runtime_state", () -> {
                        warehouse.setOwnerName(player.getScoreboardName());

                        if (player.level().dimension().equals(com.portablestorage.world.SpaceRiftManager.DIMENSION_KEY)) {
                            warehouse.setRiftBorderResendTicks(40);
                        }
                        return null;
                    });

            com.portablestorage.world.SpaceRiftManager.updatePlotForcedLoading(player, warehouse, true);

            if (player.level().dimension().equals(com.portablestorage.world.SpaceRiftManager.DIMENSION_KEY)) {
                com.portablestorage.world.SpaceRiftManager.removeAvatar(player);
                server.execute(() -> {
                    com.portablestorage.world.SpaceRiftManager.applyPersonalBorder(player, warehouse);
                });
            }

            sender.sendPacket(new SyncConfigPayload(
                    ModConfig.enable3x3Crafting,
                    ModConfig.dropStorageOnDeath,
                    ModConfig.allowHotReload,
                    ModConfig.maxStorageTypes,
                    ModConfig.maxItemStackSize,
                    ModConfig.baseMaxStorageTypes,
                    ModConfig.baseMaxItemStackSize,
                    ModConfig.maxItemNbtSize,
                    ModConfig.unconditionalWarehouse,
                    ModConfig.baseWarehouseActivationItem,
                    ModConfig.fullWarehouseActivationItem,
                    ModConfig.hopperRange,
                    ModConfig.hopperFrequency,
                    ModConfig.lavaInfiniteThreshold,
                    ModConfig.waterInfiniteThreshold,
                    ModConfig.riftUpgradeItem,
                    ModConfig.riftChunkSize,
                    ModConfig.riftPlotSpacingChunks,
                    ModConfig.riftFloorY,
                    ModConfig.enableRiftForcedLoading,
                    ModConfig.riftForcedLoadingRange,
                    ModConfig.enableRiftAvatar,
                    ModConfig.enableRiftBorder,
                    ModConfig.riftBorderWarningBlocks,
                    ModConfig.enableConduitUpgrade));

            boolean canEdit = ModConfig.allowHotReload
                    && server.getPlayerList().isOp(new NameAndId(player.getGameProfile()));
            sender.sendPacket(new com.portablestorage.network.S2CConfigPermissionResultPayload(canEdit));

            // 玩家刚进世界：推送一次可见窗口。
            // 之后只在滚动/搜索/内容变化时重发窗口，仓库规模不影响同步成本。
            com.portablestorage.storage.service.WarehouseService.syncFull(server, player.getUUID());
        });

        // Server Tick Event - Ignore Fake Players
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            for (net.minecraft.server.level.ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (FakePlayerUtils.isFakePlayer(player)) {
                    CompatibilityDebug.logOnce("tick-skip:" + player.getClass().getName(), "lifecycle",
                            () -> "skipping warehouse tick for fake player: " + player.getClass().getName());
                    continue;
                }
                var warehouse = com.portablestorage.storage.service.WarehouseService.get(player);
                if (warehouse != null && warehouse.isEnabled() && warehouse.writable()) {
                    for (java.util.Map.Entry<Identifier, ItemStack> entry : warehouse.getUpgradeStorage().entrySet()) {
                        com.portablestorage.upgrade.UpgradeType type = com.portablestorage.upgrade.UpgradeRegistry
                                .get(entry.getKey());
                        if (type != null && type.requiresServerTick()) {
                            com.portablestorage.storage.service.WarehouseService.commitIfWarehouseChanged(player, warehouse,
                                    "upgrade_tick." + entry.getKey(), () -> {
                                        type.serverTick(warehouse, player);
                                        return null;
                                    });
                        }
                    }
                }
            }

            PortableStorageCommand.tickDropTasks(server);
            // 同 tick 内的多次 commit 合并成一次发送，并保证发送的是本 tick 的最终状态。
            com.portablestorage.storage.service.WarehouseService.flushSync(server);
            // 手持调试仪表的玩家：按秒推送统计（无手持者时几乎零成本）。
            com.portablestorage.storage.sync.WarehouseSyncDebugReporter.tick(server);
            // 海量调试数据的分批写入：受每 tick 时间预算限制，不阻塞主线程。
            com.portablestorage.storage.sync.StressWriteTask.tick(server);
        });

        // Disconnect Event - Ignore Fake Players
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            var player = handler.getPlayer();
            if (player != null) {
                // 先清理同步游标，避免同一 UUID 重连时沿用上一次会话的版本号。
                WorldDirectory.get(server).disconnect(player.getUUID());
                com.portablestorage.storage.sync.WarehouseWindowService.onPlayerDisconnect(player.getUUID());
                if (FakePlayerUtils.isFakePlayer(player)) {
                    CompatibilityDebug.log("lifecycle", () -> "skipped fake player disconnect handling: " + player.getClass().getName());
                    return;
                }
                var warehouse = com.portablestorage.storage.service.WarehouseService.get(player);
                if (warehouse == null) return;

                com.portablestorage.world.SpaceRiftManager.updatePlotForcedLoading(player, warehouse, false);

                if (player.level().dimension().equals(com.portablestorage.world.SpaceRiftManager.DIMENSION_KEY)) {
                    com.portablestorage.world.SpaceRiftManager.spawnAvatar(player, warehouse);
                }

                if (!warehouse.getUpgrade(TrashCanUpgrade.ID).isEmpty()) {
                    com.portablestorage.storage.service.WarehouseService.commitIfWarehouseChanged(player, warehouse,
                            "player_disconnect.clear_trash", () -> {
                                warehouse.setUpgrade(TrashCanUpgrade.ID, ItemStack.EMPTY);
                                return null;
                            });
                }
            }
        });

        LOGGER.info("Portable Storage Initialized!");
    }
}