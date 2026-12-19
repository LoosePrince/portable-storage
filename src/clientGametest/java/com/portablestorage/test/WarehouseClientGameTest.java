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
            // Carried-stack and warehouse-window updates are separate packets. Wait for
            // both before the next click, which must use the updated window generation.
            context.waitFor(client -> client.player.containerMenu.getCarried().is(Items.DIAMOND)
                    && ClientWarehouseState.current().getRealCount(0) == 1170);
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

            // Open before the workbench state arrives: the overlay may become visible after
            // slots were injected. A cached visibility flag leaves icons permanently inactive.
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                WarehouseService.get(player).setUpgrade(WorkbenchUpgrade.ID, ItemStack.EMPTY);
                WarehouseService.commit(player, "client-smoke-remove-workbench");
            });
            context.waitFor(client -> ClientWarehouseState.current().getUpgrade(WorkbenchUpgrade.ID).isEmpty());
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                var contents = new net.minecraft.world.SimpleContainer(27);
                contents.setItem(0, new ItemStack(Items.EMERALD, 16));
                player.openMenu(new net.minecraft.world.SimpleMenuProvider((id, inventory, viewer) ->
                        new net.minecraft.world.inventory.ChestMenu(net.minecraft.world.inventory.MenuType.GENERIC_9x3,
                                id, inventory, contents, 3),
                        net.minecraft.network.chat.Component.literal("Client smoke chest")));
            });
            context.waitForScreen(net.minecraft.client.gui.screens.inventory.ContainerScreen.class);
            context.runOnClient(client -> check(!firstWarehouseSlot(client).isActive(),
                    "container without workbench must hide warehouse slots"));
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                WarehouseService.get(player).setUpgrade(WorkbenchUpgrade.ID, new ItemStack(Items.CRAFTING_TABLE));
                WarehouseService.commit(player, "client-smoke-late-workbench");
            });
            context.waitFor(client -> ((WarehouseScreen) ClientScreens.current(client))
                    .portablestorage$getWarehouseWidget().shouldShow());
            context.waitTicks(5);
            context.runOnClient(client -> {
                check(firstWarehouseSlot(client).isActive(), "late workbench sync must activate warehouse icons");
                check(firstWarehouseSlot(client).getItem().is(Items.DIAMOND), "warehouse icon stack missing");
            });
            world.getServer().runOnServer(server -> check(server.getPlayerList().getPlayers().getFirst()
                    .containerMenu.slots.stream().anyMatch(slot -> slot.container instanceof
                            com.portablestorage.component.PlayerWarehouse && slot.isActive() && slot.hasItem()),
                    "late workbench sync must activate server warehouse slots"));
            assertSlotBounds(context);
            hoverFirstSlot(context);
            context.takeScreenshot("warehouse-chest");
            int clientSlots = context.computeOnClient(client -> client.player.containerMenu.slots.size());
            world.getServer().runOnServer(server -> check(server.getPlayerList().getPlayers().getFirst()
                    .containerMenu.slots.size() == clientSlots, "client/server slot count mismatch"));
            // Icons becoming active must also restore the real mouse/network transfer path.
            context.getInput().pressMouse(1);
            // Carried-stack and warehouse-window updates are separate packets. Wait for
            // both before the next click, which must use the updated window generation.
            context.waitFor(client -> client.player.containerMenu.getCarried().is(Items.DIAMOND)
                    && ClientWarehouseState.current().getRealCount(0) == 1170);
            world.getServer().waitFor(server -> server.getPlayerList().getPlayers().getFirst()
                    .containerMenu.getCarried().is(Items.DIAMOND));
            context.getInput().pressMouse(1);
            context.waitFor(client -> client.player.containerMenu.getCarried().isEmpty());
            world.getServer().waitFor(server -> server.getPlayerList().getPlayers().getFirst()
                    .containerMenu.getCarried().isEmpty());
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                WarehouseService.get(player).setUpgrade(WorkbenchUpgrade.ID, ItemStack.EMPTY);
                WarehouseService.commit(player, "client-smoke-hide-open-container");
                check(player.containerMenu.slots.stream().noneMatch(slot ->
                        (slot.container instanceof com.portablestorage.component.PlayerWarehouse
                                || slot instanceof com.portablestorage.upgrade.UpgradeSlot) && slot.isActive()),
                        "removed workbench must deactivate server warehouse slots");
            });
            context.waitFor(client -> !((WarehouseScreen) ClientScreens.current(client))
                    .portablestorage$getWarehouseWidget().shouldShow());
            context.runOnClient(client -> {
                check(!firstWarehouseSlot(client).isActive(), "removed workbench must deactivate client slots");
                check(firstWarehouseSlot(client).getItem().isEmpty(), "hidden slot must not expose item stack");
                check(client.player.containerMenu.slots.size() == clientSlots, "visibility must not change slot count");
            });
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                WarehouseService.get(player).setUpgrade(WorkbenchUpgrade.ID, new ItemStack(Items.CRAFTING_TABLE));
                WarehouseService.commit(player, "client-smoke-restore-workbench");
            });
            context.waitFor(client -> firstWarehouseSlot(client).isActive());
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

            // Recipe-book containers have a different slot-widget construction path.
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                player.openMenu(new net.minecraft.world.SimpleMenuProvider((id, inventory, viewer) ->
                        new net.minecraft.world.inventory.FurnaceMenu(id, inventory),
                        net.minecraft.network.chat.Component.literal("Client smoke furnace")));
            });
            context.waitForScreen(net.minecraft.client.gui.screens.inventory.FurnaceScreen.class);
            context.waitTicks(5);
            assertSlotBounds(context);
            hoverFirstSlot(context);
            context.runOnClient(client -> check(firstWarehouseSlot(client).getItem().is(Items.DIAMOND),
                    "furnace warehouse icon stack missing"));
            context.takeScreenshot("warehouse-furnace");
            context.getInput().pressKey(InputConstants.KEY_ESCAPE);

            context.runOnClient(client -> {
                client.options.guiScale().set(Integer.getInteger("portablestorage.test.guiScale", 2));
                client.resizeGui();
            });
            // Unlike the late-upgrade case, a normally opened container must work
            // without a visibility-triggered screen rebuild. Exercise multiple icons.
            world.getServer().waitFor(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                var warehouse = WarehouseService.get(player);
                for (var item : new net.minecraft.world.item.Item[] {Items.HOPPER, Items.BARREL, Items.CHEST}) {
                    if (!warehouse.ledger().prepare(new ItemWarehouseKey(new ItemStack(item)))) return false;
                }
                for (var item : new net.minecraft.world.item.Item[] {Items.HOPPER, Items.BARREL, Items.CHEST}) {
                    check(warehouse.insertItemToUnified(new ItemStack(item), 200, false) == 200, "multi-icon fixture");
                }
                warehouse.setVisibleRows(6);
                WarehouseService.commit(player, "client-smoke-multiple-icons");
                return true;
            });
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                player.openMenu(new net.minecraft.world.SimpleMenuProvider((id, inventory, viewer) ->
                        new net.minecraft.world.inventory.ChestMenu(net.minecraft.world.inventory.MenuType.GENERIC_9x3,
                                id, inventory, new net.minecraft.world.SimpleContainer(27), 3),
                        net.minecraft.network.chat.Component.literal("Preinstalled workbench chest")));
            });
            context.waitForScreen(net.minecraft.client.gui.screens.inventory.ContainerScreen.class);
            context.waitFor(client -> ClientWarehouseState.current().getSortedEntries().size() == 4);
            context.waitTicks(5);
            assertSlotBounds(context);
            assertWarehouseIcons(context);
            move(context, 20, 20);
            context.takeScreenshot("warehouse-preinstalled-chest");
            context.getInput().holdControl();
            try {
                context.waitFor(client -> ClientWarehouseState.current().isFrozen());
                world.getServer().waitFor(server -> WarehouseService.get(
                        server.getPlayerList().getPlayers().getFirst()).isFrozen());
                context.waitTicks(5);
                assertWarehouseIcons(context);
                context.takeScreenshot("warehouse-frozen-chest");
                context.runOnClient(client -> {
                    var warehouse = ClientWarehouseState.current();
                    var counts = warehouse.visibleSlotCounts();
                    for (int i = 0; i < 4; i++) {
                        check(counts[i] == warehouse.getSortedEntries().get(i).getCount(),
                                "frozen window count must use synchronized amount, slot=" + i + ", count=" + counts[i]);
                    }
                });
            } finally {
                context.getInput().releaseControl();
            }
            context.waitFor(client -> !ClientWarehouseState.current().isFrozen());
            context.getInput().pressKey(InputConstants.KEY_ESCAPE);

            // Open an actual world container with real use input. Reuse block item
            // types in the hotbar/upgrade/warehouse to exercise GUI item-atlas reuse.
            var hopperPos = new java.util.concurrent.atomic.AtomicReference<net.minecraft.core.BlockPos>();
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                var pos = player.blockPosition().offset(0, 1, 2);
                hopperPos.set(pos);
                player.level().setBlockAndUpdate(pos, net.minecraft.world.level.block.Blocks.HOPPER.defaultBlockState());
                player.getInventory().setItem(0, new ItemStack(Items.HOPPER));
                player.getInventory().setItem(2, new ItemStack(Items.BARREL));
                player.getInventory().setItem(3, new ItemStack(Items.CHEST));
                player.inventoryMenu.broadcastChanges();
            });
            context.waitFor(client -> client.level.getBlockState(hopperPos.get())
                    .is(net.minecraft.world.level.block.Blocks.HOPPER));
            context.getInput().lookAt(hopperPos.get());
            context.waitTicks(3);
            context.getInput().pressKey(options -> options.keyUse);
            context.waitForScreen(net.minecraft.client.gui.screens.inventory.HopperScreen.class);
            context.waitTicks(5);
            assertSlotBounds(context);
            assertWarehouseIcons(context);
            move(context, 20, 20);
            context.takeScreenshot("warehouse-world-hopper");
            context.getInput().holdControl();
            try {
                context.waitFor(client -> ClientWarehouseState.current().isFrozen());
                context.waitTicks(5);
                assertWarehouseIcons(context);
                context.takeScreenshot("warehouse-world-hopper-frozen");
                hoverFirstSlot(context);
                context.getInput().pressMouse(1);
                context.waitFor(client -> client.player.containerMenu.getCarried().is(Items.DIAMOND)
                        && ClientWarehouseState.current().getRealCount(0) == 1170);
                context.runOnClient(client -> check(ClientWarehouseState.current().isFrozen(),
                        "window received during withdrawal must retain frozen state"));
                context.getInput().pressMouse(1);
                context.waitFor(client -> client.player.containerMenu.getCarried().isEmpty()
                        && ClientWarehouseState.current().getRealCount(0) == 1234);
                world.getServer().runOnServer(server -> {
                    var player = server.getPlayerList().getPlayers().getFirst();
                    check(WarehouseService.get(player).extractItemFromUnified(new ItemStack(Items.HOPPER), 200, false)
                            == 200, "frozen depletion fixture");
                    WarehouseService.commit(player, "client-smoke-frozen-depletion");
                });
                context.waitFor(client -> ClientWarehouseState.current().getSortedEntries().stream()
                        .anyMatch(entry -> entry.getItemStack().is(Items.HOPPER) && entry.getCount() == 0));
                context.runOnClient(client -> {
                    var warehouse = ClientWarehouseState.current();
                    check(warehouse.isFrozen(), "depletion must preserve frozen mode");
                    for (int i = 0; i < warehouse.getSortedEntries().size(); i++) {
                        check(warehouse.getRealCount(i) == warehouse.getSortedEntries().get(i).getCount(),
                                "frozen live amount must match latest server window");
                    }
                });
                assertWarehouseIcons(context);
                move(context, 20, 20);
                context.takeScreenshot("warehouse-frozen-depleted-icon");
            } finally {
                context.getInput().releaseControl();
            }
            // Releasing Ctrl removes the depleted row asynchronously. Wait for that
            // replacement before clicking again; the old generation must stay invalid.
            context.waitFor(client -> !ClientWarehouseState.current().isFrozen()
                    && ClientWarehouseState.current().getSortedEntries().size() == 3);
            world.getServer().runOnServer(server -> server.getPlayerList().getPlayers().getFirst()
                    .setGameMode(GameType.CREATIVE));
            context.waitFor(client -> client.player.getAbilities().instabuild);
            context.waitTicks(5);
            move(context, 20, 20);
            context.takeScreenshot("warehouse-creative-container");
            context.runOnClient(client -> check(firstWarehouseSlot(client).isActive(),
                    "creative world container displays warehouse background but disables every icon"));
            assertWarehouseIcons(context);
            hoverFirstSlot(context);
            context.waitTicks(5);
            context.takeScreenshot("warehouse-creative-tooltip");
            context.getInput().holdControl();
            try {
                context.waitFor(client -> ClientWarehouseState.current().isFrozen());
                world.getServer().waitFor(server -> WarehouseService.get(
                        server.getPlayerList().getPlayers().getFirst()).isFrozen());
                context.waitTicks(5);
                context.getInput().pressMouse(1);
                context.waitFor(client -> client.player.containerMenu.getCarried().is(Items.DIAMOND)
                        && client.player.containerMenu.getCarried().getCount() == 64
                        && ClientWarehouseState.current().getRealCount(0) == 1170);
                context.getInput().pressMouse(1);
                context.waitFor(client -> client.player.containerMenu.getCarried().isEmpty()
                        && ClientWarehouseState.current().getRealCount(0) == 1234);
                world.getServer().runOnServer(server -> {
                    var player = server.getPlayerList().getPlayers().getFirst();
                    check(player.containerMenu.getCarried().isEmpty(), "creative cursor restored on server");
                    check(WarehouseService.get(player).getStoredItemAmount(new ItemStack(Items.DIAMOND)) == 1234,
                            "creative round trip must preserve authoritative amount");
                });
                assertWarehouseIcons(context);
                move(context, 20, 20);
                context.takeScreenshot("warehouse-creative-frozen");
            } finally {
                context.getInput().releaseControl();
            }
            context.waitFor(client -> !ClientWarehouseState.current().isFrozen());
            context.getInput().pressKey(InputConstants.KEY_ESCAPE);
            context.getInput().pressKey(options -> options.keyInventory);
            context.waitForScreen(net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.class);
            context.runOnClient(client -> {
                var widget = ((WarehouseScreen) ClientScreens.current(client)).portablestorage$getWarehouseWidget();
                check(widget == null || !widget.shouldShow(), "creative inventory must not show warehouse overlay");
                for (var slot : client.player.inventoryMenu.slots) {
                    if (slot.container instanceof com.portablestorage.component.PlayerWarehouse
                            || slot instanceof com.portablestorage.upgrade.UpgradeSlot) {
                        check(!slot.isActive() && slot.getItem().isEmpty(),
                                "creative inventory must not expose hidden warehouse stacks");
                    }
                }
            });
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                for (var slot : player.inventoryMenu.slots) {
                    if (slot.container instanceof com.portablestorage.component.PlayerWarehouse
                            || slot instanceof com.portablestorage.upgrade.UpgradeSlot) {
                        check(!slot.isActive() && slot.getItem().isEmpty(), "server creative inventory hidden slots");
                    }
                }
            });
            move(context, 20, 20);
            context.takeScreenshot("warehouse-creative-inventory");
            context.getInput().pressKey(InputConstants.KEY_ESCAPE);
            context.getInput().lookAt(hopperPos.get());
            context.getInput().pressKey(options -> options.keyUse);
            context.waitForScreen(net.minecraft.client.gui.screens.inventory.HopperScreen.class);
            context.waitTicks(5);
            assertWarehouseIcons(context);
            assertSlotBounds(context);
            move(context, 20, 20);
            context.takeScreenshot("warehouse-creative-reopened");
            context.getInput().pressKey(InputConstants.KEY_ESCAPE);
        }
    }

    private static void assertWarehouseIcons(ClientGameTestContext context) {
        context.runOnClient(client -> {
            var screen = (AbstractContainerScreen<?>) ClientScreens.current(client);
            var warehouse = ClientWarehouseState.current();
            int installedUpgrades = 0;
            for (var slot : screen.getMenu().slots) {
                if (slot instanceof com.portablestorage.upgrade.UpgradeSlot upgrade) {
                    if (upgrade.getVisualIndex() >= warehouse.getVisibleRows() || slot.container.getItem(slot.getContainerSlot()).isEmpty())
                        continue;
                    check(upgrade.getWarehouse() == warehouse, "upgrade and overlay warehouse mirror");
                    check(slot.isActive() && !slot.getItem().isEmpty(), "installed upgrade icon must remain active");
                    installedUpgrades++;
                } else if (slot.container instanceof com.portablestorage.component.PlayerWarehouse) {
                    check(slot.container == warehouse, "slot and overlay must share the same warehouse mirror");
                    if (slot.getContainerSlot() >= warehouse.getSortedEntries().size()
                            || slot.getContainerSlot() >= warehouse.getVisibleRows() * WarehouseConstants.SLOTS_PER_ROW) continue;
                    check(slot.isActive(), "visible warehouse icon slot must remain active");
                    check(!slot.getItem().isEmpty(), "active warehouse icon stack empty, slot=" + slot.index);
                    check(slot.getItem().getCount() == 1, "warehouse template stack must retain count one");
                } else {
                    continue;
                }
                check(screen.children().stream().filter(SlotGroup.class::isInstance).map(SlotGroup.class::cast)
                        .flatMap(group -> group.children().stream()).anyMatch(widget -> widget.slot() == slot),
                        "active warehouse slot missing its render widget");
            }
            check(installedUpgrades > 0, "fixture must exercise an installed upgrade icon");
        });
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
