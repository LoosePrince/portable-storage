package com.portablestorage.test;

import com.mojang.blaze3d.platform.InputConstants;
import com.portablestorage.client.gui.ClientScreens;
import com.portablestorage.client.gui.WarehouseScreen;
import com.portablestorage.config.ModConfig;
import com.portablestorage.mixin.client.AbstractContainerScreenAccessor;
import com.portablestorage.storage.key.ItemWarehouseKey;
import com.portablestorage.storage.service.WarehouseService;
import com.portablestorage.storage.sync.ClientWarehouseState;
import com.portablestorage.upgrade.WorkbenchUpgrade;
import com.portablestorage.util.WarehouseConstants;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.inventory.SlotGroup;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;

/** Runtime coverage: constructors, required mixins, slot bounds, typing and folding. */
public final class WarehouseClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        context.waitTicks(30);
        context.takeScreenshot("warehouse-title");
        context.runOnClient(client -> {
            client.options.pauseOnLostFocus = false;
            client.options.guiScale().set(1);
            client.resizeGui();
            ModConfig.autoFoldOnClose = false;
            ModConfig.hideRecipeBook = true;
        });
        try (var world = context.worldBuilder().create()) {
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                player.setGameMode(GameType.SURVIVAL);
                var warehouse = WarehouseService.get(player);
                warehouse.setType(com.portablestorage.component.PlayerWarehouse.WarehouseType.FULL);
                warehouse.setEnabled(true);
                warehouse.setFolded(false);
                WarehouseService.commit(player, "client-smoke-enable");
            });
            world.getServer().waitFor(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                var warehouse = WarehouseService.get(player);
                var stack = new ItemStack(Items.DIAMOND);
                if (!warehouse.ledger().prepare(new ItemWarehouseKey(stack))) return false;
                check(warehouse.insertItemToUnified(stack, 1234, false) == 1234, "fixture insertion");
                WarehouseService.commit(player, "client-smoke-seed");
                return true;
            });
            context.waitTicks(20);
            context.runOnClient(client -> com.portablestorage.PortableStorage.LOGGER.info(
                    "Client smoke state: enabled={}, creative={}, snapshot={}, generation={}",
                    ClientWarehouseState.current().isEnabled(), client.player.getAbilities().instabuild,
                    ClientWarehouseState.isSnapshotApplied(), ClientWarehouseState.generation()));
            context.waitFor(client -> ClientWarehouseState.current() != null
                    && ClientWarehouseState.current().isEnabled() && !client.player.getAbilities().instabuild);
            context.getInput().pressKey(options -> options.keyInventory);
            context.waitForScreen(InventoryScreen.class);
            context.waitFor(client -> !firstWarehouseSlot(client).getItem().isEmpty());
            context.waitTicks(5);
            assertSlotBounds(context);
            hoverFirstSlot(context);
            context.waitTicks(15);
            context.takeScreenshot("warehouse-inventory-tooltip");

            // Real input, rather than calling EditBox setters, catches event routing regressions.
            var search = context.computeOnClient(client -> {
                var box = searchBox(client);
                return new int[] {box.getX() + 4, box.getY() + 4};
            });
            click(context, search[0], search[1]);
            context.getInput().typeChars("diamond");
            context.waitFor(client -> searchBox(client).getValue().equals("diamond"));
            world.getServer().waitFor(server -> WarehouseService.get(
                    server.getPlayerList().getPlayers().getFirst()).getSearchText().equals("diamond"));
            context.takeScreenshot("warehouse-search");
            context.getInput().pressMouse(3); // right-click clears the warehouse search
            context.waitFor(client -> searchBox(client).getValue().isEmpty());

            // Click the visible fold control, checking both client and server state.
            var fold = context.computeOnClient(client -> {
                var screen = (AbstractContainerScreenAccessor) ClientScreens.current(client);
                return new int[] {screen.portablestorage$getLeftPos() + WarehouseConstants.FOLD_BUTTON_X_OFFSET + 8,
                        screen.portablestorage$getTopPos() + WarehouseConstants.FOLD_BUTTON_Y_OFFSET + 8};
            });
            click(context, fold[0], fold[1]);
            context.waitFor(client -> ClientWarehouseState.current().isFolded());
            world.getServer().waitFor(server -> WarehouseService.get(
                    server.getPlayerList().getPlayers().getFirst()).isFolded());
            context.runOnClient(client -> check(!firstWarehouseSlot(client).isActive(), "folded slot must be inactive"));
            context.takeScreenshot("warehouse-folded");
            var unfold = context.computeOnClient(client -> {
                var screen = (AbstractContainerScreenAccessor) ClientScreens.current(client);
                return new int[] {screen.portablestorage$getLeftPos() + WarehouseConstants.FOLD_BUTTON_X_OFFSET + 8,
                        screen.portablestorage$getTopPos() + WarehouseConstants.FOLD_BUTTON_Y_OFFSET + 8};
            });
            click(context, unfold[0], unfold[1]);
            context.waitFor(client -> !ClientWarehouseState.current().isFolded());
            assertSlotBounds(context);

            // A live upgrade must rebuild the vanilla inventory's additional crafting widgets.
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                WarehouseService.get(player).setUpgrade(WorkbenchUpgrade.ID, new ItemStack(Items.CRAFTING_TABLE));
                WarehouseService.commit(player, "client-smoke-workbench");
            });
            context.waitFor(client -> !ClientWarehouseState.current().getUpgrade(WorkbenchUpgrade.ID).isEmpty());
            context.waitTicks(10);
            assertSlotBounds(context);
            context.runOnClient(client -> {
                var screen = (AbstractContainerScreen<?>) ClientScreens.current(client);
                check(screen.getMenu().slots.get(46).isActive(), "extra crafting slot must be active");
                check(((WarehouseScreen) screen).portablestorage$getWarehouseWidget().shouldShow(), "warehouse visible");
            });
            context.takeScreenshot("warehouse-workbench");

            // Take and return a stack through the actual mouse/network path.
            hoverFirstSlot(context);
            context.getInput().pressMouse(1);
            context.waitFor(client -> client.player.containerMenu.getCarried().is(Items.DIAMOND));
            world.getServer().waitFor(server -> server.getPlayerList().getPlayers().getFirst()
                    .containerMenu.getCarried().is(Items.DIAMOND));
            context.getInput().pressMouse(1);
            context.waitFor(client -> client.player.containerMenu.getCarried().isEmpty());
            world.getServer().waitFor(server -> server.getPlayerList().getPlayers().getFirst()
                    .containerMenu.getCarried().isEmpty());

            var craftingButton = context.computeOnClient(client -> {
                var screen = (AbstractContainerScreenAccessor) ClientScreens.current(client);
                var warehouse = ClientWarehouseState.current();
                int x = screen.portablestorage$getLeftPos() + WarehouseConstants.getWarehouseXOffset()
                        + WarehouseConstants.getSidebarXOffset();
                int y = screen.portablestorage$getTopPos() + WarehouseConstants.getWarehouseYOffset(
                        warehouse.getVisibleRows(), screen.portablestorage$getImageHeight())
                        + WarehouseConstants.getSidebarYOffset(warehouse.getVisibleRows(), screen.portablestorage$getImageHeight());
                int spacing = ModConfig.showSmallIcons
                        ? 5 * (WarehouseConstants.SIDEBAR_BUTTON_SIZE + WarehouseConstants.SIDEBAR_BUTTON_SPACING) : 0;
                return new int[] {x + (ModConfig.storagePosition.isHorizontal() ? spacing : 0) + 8,
                        y + (ModConfig.storagePosition.isHorizontal() ? 0 : spacing) + 8};
            });
            click(context, craftingButton[0], craftingButton[1]);
            context.waitForScreen(com.portablestorage.screen.CraftingWarehouseScreen.class);
            context.waitTicks(5);
            assertSlotBounds(context);
            hoverFirstSlot(context);
            context.takeScreenshot("warehouse-crafting-screen");
            context.getInput().pressKey(InputConstants.KEY_ESCAPE);

            // Open a normal server-owned container to check injection symmetry and rendering.
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                player.openMenu(new net.minecraft.world.SimpleMenuProvider((id, inventory, viewer) ->
                        net.minecraft.world.inventory.ChestMenu.threeRows(id, inventory),
                        net.minecraft.network.chat.Component.literal("Client smoke chest")));
            });
            context.waitForScreen(net.minecraft.client.gui.screens.inventory.ContainerScreen.class);
            context.waitTicks(5);
            assertSlotBounds(context);
            hoverFirstSlot(context);
            context.takeScreenshot("warehouse-chest");
            int clientSlots = context.computeOnClient(client -> client.player.containerMenu.slots.size());
            world.getServer().runOnServer(server -> check(server.getPlayerList().getPlayers().getFirst()
                    .containerMenu.slots.size() == clientSlots, "client/server slot count mismatch"));
            context.getInput().pressKey(InputConstants.KEY_ESCAPE);
            context.runOnClient(client -> ModConfig.hideRecipeBook = false);
            context.getInput().pressKey(options -> options.keyInventory);
            context.waitForScreen(InventoryScreen.class);
            context.waitTicks(5);
            assertSlotBounds(context);
            hoverFirstSlot(context);
            context.takeScreenshot("warehouse-recipe-button-visible");
            assertRecipeButton(context);
            for (int toggle = 0; toggle < 2; toggle++) {
                var button = context.computeOnClient(client -> {
                    var widget = recipeButton(client);
                    return new int[] {widget.getX() + 10, widget.getY() + 9};
                });
                click(context, button[0], button[1]);
                context.waitTicks(5);
                assertRecipeButton(context);
                assertSlotBounds(context);
                context.takeScreenshot("warehouse-recipe-toggle-" + toggle);
            }
            context.getInput().pressKey(InputConstants.KEY_ESCAPE);
        }
    }

    private static net.minecraft.world.inventory.Slot firstWarehouseSlot(Minecraft client) {
        return ((AbstractContainerScreen<?>) ClientScreens.current(client)).getMenu().slots.stream()
                .filter(slot -> slot.container instanceof com.portablestorage.component.PlayerWarehouse
                        && !(slot instanceof com.portablestorage.upgrade.UpgradeSlot))
                .findFirst().orElseThrow();
    }

    private static EditBox searchBox(Minecraft client) {
        return ClientScreens.current(client).children().stream().filter(EditBox.class::isInstance)
                .map(EditBox.class::cast).findFirst().orElseThrow();
    }

    private static net.minecraft.client.gui.components.AbstractWidget recipeButton(Minecraft client) {
        var name = net.minecraft.network.chat.Component.translatable("narrator.button.recipe_book").getString();
        return ClientScreens.current(client).children().stream()
                .filter(net.minecraft.client.gui.components.AbstractWidget.class::isInstance)
                .map(net.minecraft.client.gui.components.AbstractWidget.class::cast)
                .filter(widget -> widget.getMessage().getString().equals(name))
                .findFirst().orElseThrow();
    }

    private static void assertRecipeButton(ClientGameTestContext context) {
        context.runOnClient(client -> {
            var screen = (AbstractContainerScreen<?>) ClientScreens.current(client);
            var accessor = (AbstractContainerScreenAccessor) screen;
            var button = recipeButton(client);
            check(button.getX() == accessor.portablestorage$getLeftPos() + 77, "recipe button X");
            check(button.getY() == accessor.portablestorage$getTopPos() + 5, "recipe button Y");
            for (var slot : screen.getMenu().slots) {
                if (!slot.isActive()) continue;
                int x = accessor.portablestorage$getLeftPos() + slot.x;
                int y = accessor.portablestorage$getTopPos() + slot.y;
                check(button.getX() + button.getWidth() <= x || button.getX() >= x + 16
                        || button.getY() + button.getHeight() <= y || button.getY() >= y + 16,
                        "recipe button overlaps an active slot");
            }
        });
    }

    private static void assertSlotBounds(ClientGameTestContext context) {
        context.runOnClient(client -> {
            var screen = (AbstractContainerScreen<?>) ClientScreens.current(client);
            var accessor = (AbstractContainerScreenAccessor) screen;
            int checked = 0;
            for (var child : screen.children()) {
                if (!(child instanceof SlotGroup group)) continue;
                for (var widget : group.children()) {
                    if (!widget.slot().isActive()) continue;
                    check(widget.getX() == accessor.portablestorage$getLeftPos() + widget.slot().x - 1,
                            "slot widget X does not follow slot position");
                    check(widget.getY() == accessor.portablestorage$getTopPos() + widget.slot().y - 1,
                            "slot widget Y does not follow slot position");
                    checked++;
                }
            }
            check(checked > 36, "warehouse widgets missing");
        });
    }

    private static void hoverFirstSlot(ClientGameTestContext context) {
        var point = context.computeOnClient(client -> {
            var accessor = (AbstractContainerScreenAccessor) ClientScreens.current(client);
            var slot = firstWarehouseSlot(client);
            return new int[] {accessor.portablestorage$getLeftPos() + slot.x + 8,
                    accessor.portablestorage$getTopPos() + slot.y + 8};
        });
        move(context, point[0], point[1]);
        context.waitTicks(2);
        context.runOnClient(client -> check(((AbstractContainerScreenAccessor) ClientScreens.current(client))
                .portablestorage$getHoveredSlotWidget().slot() == firstWarehouseSlot(client), "hovered slot mismatch"));
    }

    private static void move(ClientGameTestContext context, int x, int y) {
        var point = context.computeOnClient(client -> new double[] {
                x * (double) client.getWindow().getScreenWidth() / client.getWindow().getGuiScaledWidth(),
                y * (double) client.getWindow().getScreenHeight() / client.getWindow().getGuiScaledHeight()});
        context.getInput().setCursorPos(point[0], point[1]);
    }

    private static void click(ClientGameTestContext context, int x, int y) {
        move(context, x, y);
        context.getInput().pressMouse(1);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
