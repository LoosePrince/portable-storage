package com.portablestorage.test;

import com.portablestorage.client.gui.ClientScreens;
import com.portablestorage.component.ModComponents;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.mixin.client.AbstractContainerScreenAccessor;
import com.portablestorage.storage.service.WarehouseService;
import java.nio.file.Path;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.lwjgl.glfw.GLFW;

/** Isolated fixture setup is server-side; every tested UI action uses real input. */
public final class WarehouseClientSmoke implements FabricClientGameTest {
    @Override public void runTest(ClientGameTestContext context) {
        try (var world = context.worldBuilder().create()) {
            var server = world.getServer();
            server.runCommand("gamemode survival @a");
            server.runOnServer(s -> {
                var player = s.getPlayerList().getPlayers().getFirst();
                player.getInventory().setItem(9, new ItemStack(com.portablestorage.item.WarehouseDebugItems.STRESS_GENERATOR));
                player.getInventory().setItem(10, new ItemStack(com.portablestorage.item.WarehouseDebugItems.WAREHOUSE_METER));
                int toolSlot = 11;
                for (var trial : com.portablestorage.testing.WarehouseTrial.values()) {
                    player.getInventory().setItem(toolSlot++,
                            new ItemStack(com.portablestorage.item.WarehouseDebugItems.trial(trial)));
                }
                var warehouse = WarehouseService.get(s, player.getUUID());
                warehouse.setType(PlayerWarehouse.WarehouseType.FULL);
                warehouse.setEnabled(true);
                warehouse.setFolded(false);
                warehouse.setVisibleRows(3);
                warehouse.insertItemToUnified(new ItemStack(Items.DIAMOND), 128, false);
                warehouse.insertItemToUnified(new ItemStack(Items.IRON_INGOT), 37, false);
                for (int i = 0; i < 120; i++) {
                    var stack = new ItemStack(Items.PAPER);
                    stack.set(DataComponents.CUSTOM_NAME, Component.literal("Window fixture " + i));
                    warehouse.insertItemToUnified(stack, i + 1, false);
                }
            });
            context.waitFor(client -> !client.player.hasInfiniteMaterials()
                    && warehouse(client).isEnabled() && warehouse(client).getRemoteWindowSize() > 0);
            context.getInput().pressKey(options -> options.keyInventory);
            context.waitForScreen(InventoryScreen.class);
            context.computeOnClient(client -> {
                var screen = ClientScreens.current(client);
                System.out.println("WAREHOUSE_UI_STATE: children=" + screen.children().stream()
                        .map(child -> child instanceof EditBox box
                                ? child.getClass().getSimpleName() + ":" + box.visible + ":" + box.active
                                : child.getClass().getSimpleName()).toList()
                        + " enabled=" + warehouse(client).isEnabled()
                        + " folded=" + warehouse(client).isFolded());
                return true;
            });
            if (!context.computeOnClient(client -> warehouse(client).isWindowMode()
                    && warehouse(client).getRemoteWindowSize() <= 108)) throw new AssertionError("Unbounded or missing V3 window");
            screenshot(context, "warehouse-window");

            int[] search = context.computeOnClient(client -> {
                var box = ClientScreens.current(client).children().stream().filter(EditBox.class::isInstance)
                        .map(EditBox.class::cast).filter(b -> b.visible && b.active).findFirst().orElseThrow();
                return pixels(client, box.getX() + 8, box.getY() + 4);
            });
            context.getInput().setCursorPos(search[0], search[1]);
            context.getInput().pressMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            context.getInput().typeChars("diamond");
            context.waitFor(client -> warehouse(client).getSearchText().equals("diamond")
                    && warehouse(client).getSortedEntries().size() == 1
                    && warehouse(client).getSortedEntries().getFirst().getItemStack().is(Items.DIAMOND));
            screenshot(context, "warehouse-search");

            int[] slot = context.computeOnClient(client -> {
                Slot first = client.player.containerMenu.slots.stream()
                        .filter(s -> s.container instanceof PlayerWarehouse && s.hasItem()).findFirst().orElseThrow();
                var accessor = (AbstractContainerScreenAccessor) ClientScreens.current(client);
                return pixels(client, accessor.portablestorage$getLeftPos() + first.x + 8,
                        accessor.portablestorage$getTopPos() + first.y + 8);
            });
            context.getInput().setCursorPos(slot[0], slot[1]);
            context.getInput().pressMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            waitServer(context, server, s -> s.getPlayerList().getPlayers().getFirst().containerMenu.getCarried().is(Items.DIAMOND));
            context.waitFor(client -> client.player.containerMenu.getCarried().is(Items.DIAMOND)
                    && client.player.containerMenu.getCarried().getCount() == 64
                    && warehouse(client).getSortedEntries().getFirst().getCount() == 64);
            long remaining = server.computeOnServer(s -> {
                var player = s.getPlayerList().getPlayers().getFirst();
                return WarehouseService.get(s, player.getUUID()).getStoredItemAmount(new ItemStack(Items.DIAMOND));
            });
            if (remaining != 64) throw new AssertionError("Extraction did not conserve 128 = 64 + 64: " + remaining);
            screenshot(context, "warehouse-extracted");
            // Return the carried stack by clicking the same warehouse slot.
            context.getInput().pressMouse(GLFW.GLFW_MOUSE_BUTTON_LEFT);
            waitServer(context, server, s -> {
                var player = s.getPlayerList().getPlayers().getFirst();
                return player.containerMenu.getCarried().isEmpty()
                        && WarehouseService.get(s, player.getUUID()).getStoredItemAmount(new ItemStack(Items.DIAMOND)) == 128;
            });
            context.waitFor(client -> client.player.containerMenu.getCarried().isEmpty()
                    && warehouse(client).getSortedEntries().getFirst().getCount() == 128);
            context.getInput().setCursorPos(search[0], search[1]);
            context.getInput().pressMouse(GLFW.GLFW_MOUSE_BUTTON_RIGHT);
            context.waitFor(client -> warehouse(client).getSearchText().isEmpty()
                    && warehouse(client).getSortedEntries().size() > 1);
            screenshot(context, "warehouse-returned");
            context.getInput().pressKey(GLFW.GLFW_KEY_ESCAPE);
            context.waitFor(client -> ClientScreens.current(client) instanceof InventoryScreen
                    && !((com.portablestorage.client.gui.WarehouseScreen) ClientScreens.current(client))
                            .portablestorage$getWarehouseWidget().isSearchFocused());
            context.getInput().pressKey(GLFW.GLFW_KEY_ESCAPE);
            context.waitForScreen(null);
            System.out.println("WAREHOUSE_CLIENT_SMOKE_PASSED: bounded-window search extract return");
        }
    }

    private static void waitServer(ClientGameTestContext context,
            net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext server,
            java.util.function.Predicate<net.minecraft.server.MinecraftServer> predicate) {
        for (int i = 0; i < 200; i++) {
            if (server.computeOnServer(s -> predicate.test(s))) return;
            context.waitTick();
        }
        throw new AssertionError("Server transaction did not complete");
    }

    private static PlayerWarehouse warehouse(Minecraft client) {
        return ModComponents.get(client.player).getWarehouse(client.player.getUUID());
    }
    private static int[] pixels(Minecraft client, int x, int y) {
        var window = client.getWindow();
        return new int[] {(int) ((double) x * window.getWidth() / window.getGuiScaledWidth()),
                (int) ((double) y * window.getHeight() / window.getGuiScaledHeight())};
    }
    private static void screenshot(ClientGameTestContext context, String name) {
        context.takeScreenshot(TestScreenshotOptions.of(name).disableCounterPrefix()
                .withDestinationDir(Path.of("screenshots")));
    }
}
