package com.portablestorage;

import com.mojang.blaze3d.platform.InputConstants;
import com.portablestorage.client.gui.ClientScreens;
import com.portablestorage.client.gui.QuickToolClientState;
import com.portablestorage.client.gui.WarehouseScreen;
import com.portablestorage.client.gui.WarehouseStateSync;
import com.portablestorage.client.gui.WarehouseWidget;
import com.portablestorage.config.ModConfig;
import com.portablestorage.component.ModComponents;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.item.StorageKeyItem;
import com.portablestorage.item.WarehouseTrialItem;
import com.portablestorage.network.ModClientNetworking;
import com.portablestorage.network.OpenCraftingPayload;
import com.portablestorage.screen.BoundBarrelScreen;
import com.portablestorage.storage.sync.ClientWarehouseState;
import com.portablestorage.screen.CraftingWarehouseScreen;
import com.portablestorage.screen.ModScreenHandlers;
import com.portablestorage.upgrade.WorkbenchUpgrade;
import com.portablestorage.util.WarehouseSetting;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.core.registries.BuiltInClientRegistries;
import net.minecraft.client.core.registries.ClientRegistries;
import net.minecraft.client.gui.screens.MenuScreens;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.MenuAccess;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;

public class PortableStorageClient implements ClientModInitializer {
    public static KeyMapping openCraftingKey;
    public static KeyMapping toggleWarehouseFoldKey;
    public static KeyMapping quickToolKey;
    private static PlayerWarehouse pendingAutoFoldWarehouse;
    private static int pendingAutoFoldTicks;

    @Override
    public void onInitializeClient() {
        ModComponents.setClientWarehouseProvider(ClientWarehouseState::current);
        ModClientNetworking.registerClientReceivers();
        ItemTooltipCallback.EVENT.register((stack, context, flags, tooltip) -> {
            if (stack.getOrDefault(net.minecraft.core.component.DataComponents.TOOLTIP_DISPLAY,
                    net.minecraft.world.item.component.TooltipDisplay.DEFAULT).hideTooltip()) {
                return;
            }
            if (stack.getItem() instanceof StorageKeyItem key) {
                key.appendTooltip(stack, tooltip::add);
            } else if (stack.getItem() instanceof WarehouseTrialItem trial) {
                trial.appendTooltip(tooltip::add);
            }
        });
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> ClientWarehouseState.onPlayReady(client));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> ClientWarehouseState.clear());
        registerMenuScreen(ModScreenHandlers.CRAFTING_WAREHOUSE, CraftingWarehouseScreen::new);
        registerMenuScreen(ModScreenHandlers.BOUND_BARREL, BoundBarrelScreen::new);
        registerMenuScreen(ModScreenHandlers.TOOL_WAREHOUSE, com.portablestorage.screen.ToolWarehouseScreen::new);

        var keyCategory = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(PortableStorage.MOD_ID, "key_category"));

        openCraftingKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.portablestorage.open_crafting",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                keyCategory));
        toggleWarehouseFoldKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.portablestorage.toggle_warehouse_fold",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                keyCategory));
        quickToolKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.portablestorage.quick_tool",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                keyCategory));

        // 快捷键监听
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openCraftingKey.consumeClick()) {
                if (client.player != null) {
                    PlayerWarehouse warehouse = ClientWarehouseState.current();
                    if (warehouse != null && warehouse.isEnabled() && !warehouse.getUpgrade(WorkbenchUpgrade.ID).isEmpty()) {
                        ClientPlayNetworking.send(new OpenCraftingPayload());
                    } else {
                        // 无权限时静默失败，避免刷日志
                    }
                }
            }
            while (toggleWarehouseFoldKey.consumeClick()) {
                if (!(ClientScreens.current(client) instanceof WarehouseScreen)) {
                    tryToggleWarehouseFold(client);
                }
            }
            QuickToolClientState.tick(client);
            ClientWarehouseState.tick(client);
            flushPendingAutoFold(client);
            if (ClientScreens.current(client) instanceof WarehouseScreen s) {
                WarehouseWidget w = s.portablestorage$getWarehouseWidget();
                if (w != null) {
                    w.updateFrozenMode();
                    w.flushDebouncedSearchPacket();
                }
            }
        });

        // 注册复制体渲染器
        registerEntityRenderer(com.portablestorage.entity.ModEntities.RIFT_AVATAR,
                com.portablestorage.client.renderer.RiftAvatarRenderer::new);
    }

    private static <M extends AbstractContainerMenu, S extends Screen & MenuAccess<M>> void registerMenuScreen(
            MenuType<M> menuType, MenuScreens.ScreenConstructor<M, S> screenConstructor) {
        Registry.register(BuiltInClientRegistries.MENU_SCREEN,
                ResourceKey.create(ClientRegistries.MENU_SCREEN, BuiltInRegistries.MENU.getKey(menuType)),
                screenConstructor);
    }

    private static <T extends Entity> void registerEntityRenderer(EntityType<T> entityType,
            EntityRendererProvider<T> rendererProvider) {
        Registry.register(BuiltInClientRegistries.ENTITY_RENDERER,
                ResourceKey.create(ClientRegistries.ENTITY_RENDERER, BuiltInRegistries.ENTITY_TYPE.getKey(entityType)),
                rendererProvider);
    }

    public static boolean matchesToggleWarehouseFoldKey(KeyEvent event) {
        return toggleWarehouseFoldKey != null && toggleWarehouseFoldKey.matches(event);
    }

    public static boolean tryToggleWarehouseFold(Minecraft client) {
        if (client == null || client.player == null || !(ClientScreens.current(client) instanceof WarehouseScreen s)) {
            return false;
        }
        WarehouseWidget w = s.portablestorage$getWarehouseWidget();
        if (w == null || !w.shouldShow()) {
            return false;
        }
        PlayerWarehouse warehouse = ClientWarehouseState.current();
        if (warehouse == null) {
            return false;
        }
        boolean folded = !warehouse.isFolded();
        warehouse.setFolded(folded);
        WarehouseStateSync.sendSetting(WarehouseSetting.FOLD, folded ? 1 : 0);
        w.refreshAfterFoldChange();
        return true;
    }

    public static void requestAutoFoldAfterScreenClose(PlayerWarehouse warehouse) {
        pendingAutoFoldWarehouse = warehouse;
        pendingAutoFoldTicks = 2;
    }

    private static void flushPendingAutoFold(Minecraft client) {
        if (pendingAutoFoldWarehouse == null) {
            return;
        }
        if (client == null || client.player == null || !ModConfig.autoFoldOnClose || pendingAutoFoldWarehouse.isFolded()) {
            pendingAutoFoldWarehouse = null;
            pendingAutoFoldTicks = 0;
            return;
        }
        if (ClientScreens.current(client) instanceof WarehouseScreen) {
            if (--pendingAutoFoldTicks <= 0) {
                pendingAutoFoldWarehouse = null;
                pendingAutoFoldTicks = 0;
            }
            return;
        }
        pendingAutoFoldWarehouse.setFolded(true);
        WarehouseStateSync.sendSetting(WarehouseSetting.FOLD, 1);
        pendingAutoFoldWarehouse = null;
        pendingAutoFoldTicks = 0;
    }
}
