package com.portablestorage.screen;

import com.portablestorage.component.ModComponents;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.logic.WarehouseManager;
import com.portablestorage.storage.service.WarehouseService;
import com.portablestorage.upgrade.ToolUpgrade;

import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

public class ToolWarehouseScreenHandler extends AbstractContainerMenu {
    private final PlayerWarehouse warehouse;
    private final Player player;
    private final Container toolContainer;

    public ToolWarehouseScreenHandler(int syncId, Inventory playerInventory) {
        super(ModScreenHandlers.TOOL_WAREHOUSE, syncId);
        this.player = playerInventory.player;
        this.warehouse = ModComponents.getWarehouse(player);
        this.toolContainer = new ToolContainer(warehouse, player);

        for (int col = 0; col < 9; ++col) {
            this.addSlot(new ToolSlot(toolContainer, col, 8 + col * 18, 20, warehouse, player));
        }

        for (int row = 0; row < 3; ++row) {
            for (int col = 0; col < 9; ++col) {
                this.addSlot(new Slot(playerInventory, col + row * 9 + 9, 8 + col * 18, 51 + row * 18, Slot.Section.INVENTORY));
            }
        }

        for (int col = 0; col < 9; ++col) {
            this.addSlot(new Slot(playerInventory, col, 8 + col * 18, 109, Slot.Section.HOTBAR));
        }
    }

    @Override
    public boolean stillValid(Player player) {
        PlayerWarehouse current = ModComponents.getWarehouse(player);
        return current.writable() && current.isEnabled() && !current.getUpgrade(ToolUpgrade.ID).isEmpty();
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        if (index < 0 || index >= slots.size() || !stillValid(player)) return ItemStack.EMPTY;
        ItemStack original = ItemStack.EMPTY;
        Slot slot = this.slots.get(index);
        if (slot == null || !slot.hasItem()) {
            return ItemStack.EMPTY;
        }

        if (!slot.mayPickup(player)) return ItemStack.EMPTY;
        if (player instanceof ServerPlayer serverPlayer) return transferTool(serverPlayer, index, slot);
        ItemStack moving = slot.getItem();
        original = moving.copy();

        if (index < 9) {
            if (!this.moveItemStackTo(moving, 9, 45, true)) {
                return ItemStack.EMPTY;
            }
        } else if (!this.moveItemStackTo(moving, 0, 9, false)) {
            return ItemStack.EMPTY;
        }

        if (moving.isEmpty()) {
            slot.set(ItemStack.EMPTY);
        } else {
            slot.setChanged();
        }

        if (moving.getCount() == original.getCount()) {
            return ItemStack.EMPTY;
        }

        slot.onTake(player, moving);
        return original;
    }

    private ItemStack transferTool(ServerPlayer player, int index, Slot source) {
        boolean withdraw = index < 9;
        ItemStack original = source.getItem().copy();
        if (withdraw && warehouse.getToolSlotAmount(index) != 1) return ItemStack.EMPTY;
        // Tool slots hold one item. Choose a destination before changing either inventory.
        for (int i = withdraw ? 44 : 0; withdraw ? i >= 9 : i < 9; i += withdraw ? -1 : 1) {
            Slot destination = slots.get(i);
            if (!destination.mayPlace(original)) continue;
            ItemStack present = destination.getItem();
            if (!present.isEmpty() && (!withdraw || !ItemStack.isSameItemSameComponents(original, present)
                    || present.getCount() >= destination.getMaxStackSize(original))) continue;
            int toolSlot = withdraw ? index : i;
            Slot inventory = withdraw ? destination : source;
            ItemStack before = inventory.getItem().copy();
            return WarehouseService.transaction(player, warehouse, "tool_warehouse.shift", tx -> {
                if (!warehouse.setToolSlotStack(toolSlot, withdraw ? ItemStack.EMPTY : original.copyWithCount(1))) {
                    return ItemStack.EMPTY;
                }
                tx.onRollback(() -> inventory.set(before));
                inventory.set(original.copyWithCount(withdraw ? before.getCount() + 1 : before.getCount() - 1));
                tx.commit();
                return original;
            });
        }
        return ItemStack.EMPTY;
    }

    private static final class ToolContainer implements Container {
        private final PlayerWarehouse warehouse;
        private final Player player;

        private ToolContainer(PlayerWarehouse warehouse, Player player) {
            this.warehouse = warehouse;
            this.player = player;
        }

        @Override
        public int getContainerSize() {
            return 9;
        }

        @Override
        public boolean isEmpty() {
            for (int i = 0; i < 9; i++) {
                if (!getItem(i).isEmpty()) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public ItemStack getItem(int slot) {
            return warehouse.getToolSlotStack(slot);
        }

        @Override
        public ItemStack removeItem(int slot, int amount) {
            ItemStack current = getItem(slot);
            if (!warehouse.writable() || current.isEmpty() || amount <= 0) {
                return ItemStack.EMPTY;
            }
            int removedCount = Math.min(amount, current.getCount());
            ItemStack removed = current.copyWithCount(removedCount);
            current.shrink(removedCount);
            return replace(slot, current) ? removed : ItemStack.EMPTY;
        }

        @Override
        public ItemStack removeItemNoUpdate(int slot) {
            return removeItem(slot, Integer.MAX_VALUE);
        }

        @Override
        public void setItem(int slot, ItemStack stack) {
            replace(slot, stack);
        }

        private boolean replace(int slot, ItemStack stack) {
            if (!stack.isEmpty() && !isToolWarehouseItem(stack)) return false;
            ItemStack normalized = stack.isEmpty() ? ItemStack.EMPTY : stack.copyWithCount(1);
            ItemStack before = warehouse.getToolSlotStack(slot);
            if (ItemStack.isSameItemSameComponents(before, normalized) && before.getCount() == normalized.getCount()) {
                return true;
            }
            if (!warehouse.setToolSlotStack(slot, normalized)) return false;
            if (player instanceof ServerPlayer serverPlayer) {
                WarehouseService.commit(serverPlayer, "tool_warehouse.set_slot");
            }
            return true;
        }

        @Override
        public void setChanged() {
            if (player instanceof ServerPlayer serverPlayer) {
                WarehouseService.commit(serverPlayer, "tool_warehouse.container_changed");
            } else {
                warehouse.markDirty();
            }
        }

        @Override
        public boolean stillValid(Player player) {
            return warehouse.isEnabled();
        }

        @Override
        public void clearContent() {
            for (int i = 0; i < 9; i++) {
                setItem(i, ItemStack.EMPTY);
            }
        }
    }

    private static final class ToolSlot extends Slot {
        private final PlayerWarehouse warehouse;
        private final Player player;

        private ToolSlot(Container container, int slot, int x, int y, PlayerWarehouse warehouse, Player player) {
            super(container, slot, x, y, Slot.Section.CONTAINER);
            this.warehouse = warehouse;
            this.player = player;
        }

        @Override
        public int getMaxStackSize() {
            return 1;
        }

        @Override
        public boolean mayPickup(Player player) {
            return warehouse.writable() && super.mayPickup(player);
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            if (!warehouse.writable() || stack.isEmpty() || !isToolWarehouseItem(stack)) {
                return false;
            }
            if (!WarehouseManager.canStoreItem(warehouse, stack, player, "tool_warehouse.slot")) {
                return false;
            }
            if (!getItem().isEmpty()) {
                return true;
            }
            int typeLimit = warehouse.getMaxStorageTypes();
            return typeLimit < 0 || warehouse.getStoredItemTypeCount() < typeLimit;
        }
    }

    private static boolean isToolWarehouseItem(ItemStack stack) {
        return !stack.isEmpty() && (stack.has(DataComponents.TOOL) || stack.has(DataComponents.MAX_DAMAGE));
    }
}
