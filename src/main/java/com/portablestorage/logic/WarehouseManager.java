package com.portablestorage.logic;

import java.util.List;

import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.component.WarehouseEntry;
import com.portablestorage.storage.pipeline.InsertDecision;
import com.portablestorage.storage.pipeline.WarehouseWritePipeline;
import com.portablestorage.util.WarehouseConstants;

import net.fabricmc.fabric.api.transfer.v1.fluid.FluidConstants;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant;
import net.fabricmc.fabric.api.transfer.v1.transaction.Transaction;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.item.crafting.Ingredient;

/**
 * 仓库业务逻辑处理器
 * 将复杂的存取、转换、过滤逻辑从数据层 (PlayerWarehouse) 抽离出来
 */
public class WarehouseManager {

    /**
     * 处理物品存入逻辑
     */
    public static void addItem(PlayerWarehouse warehouse, ItemStack stack) {
        addItem(warehouse, stack, null);
    }

    /**
     * 处理物品存入逻辑（带Player参数用于获取registries）
     */
    public static void addItem(PlayerWarehouse warehouse, ItemStack stack, Player player) {
        addItem(warehouse, stack, player, "warehouse_manager.add_item");
    }

    public static void addItem(PlayerWarehouse warehouse, ItemStack stack, Player player, String source) {
        if (stack.isEmpty())
            return;

        // 检查物品 NBT 大小限制
        if (player != null && !checkItemNbtSize(stack, player)) {
            return; // 超过大小限制，拒绝存入
        }

        InsertDecision decision = WarehouseWritePipeline.beforeInsert(warehouse, stack, stack.getCount(), player, source);
        if (!decision.allowed() || !warehouse.writable()) return;
        FluidVariant fluid = getFluidForVirtualItem(stack.getItem());
        if (fluid != null) {
            stack.shrink(insertBuckets(warehouse, fluid, stack.getCount()));
            return;
        }
        addItemInternal(warehouse, stack, source);
    }

    // A partial bucket cannot be represented by the source stack. Roll it back before consuming anything.
    private static int insertBuckets(PlayerWarehouse warehouse, FluidVariant fluid, int count) {
        try (var transaction = Transaction.openOuter()) {
            long inserted = warehouse.insert(fluid, (long) count * FluidConstants.BUCKET, transaction);
            if (inserted % FluidConstants.BUCKET != 0) return 0;
            transaction.commit();
            return (int) (inserted / FluidConstants.BUCKET);
        }
    }

    /**
     * 处理流体桶存入逻辑（带转换）
     */
    public static ItemStack addFluid(PlayerWarehouse warehouse, ItemStack stack, Player player) {
        return addFluid(warehouse, stack, player, "warehouse_manager.add_fluid");
    }

    public static ItemStack addFluid(PlayerWarehouse warehouse, ItemStack stack, Player player, String source) {
        if (!warehouse.isEnabled() || !warehouse.isQuickInteraction()) {
            addItem(warehouse, stack, player, source);
            return stack;
        }

        net.minecraft.world.item.Item virtualItem = getVirtualFluidForItem(stack.getItem());
        if (virtualItem == null) {
            addItem(warehouse, stack, player, source);
            return stack;
        }

        FluidVariant fluid = getFluidForVirtualItem(virtualItem);
        if (player == null || !warehouse.writable()) return stack;
        int stored;
        if (fluid != null) {
            stored = insertBuckets(warehouse, fluid, stack.getCount());
        } else {
            ItemStack virtualStack = new ItemStack(virtualItem, stack.getCount());
            addItem(warehouse, virtualStack, player, source + ".virtual_fluid");
            stored = stack.getCount() - virtualStack.getCount();
        }
        if (stored > 0) {
            stack.shrink(stored);
            ItemStack emptyBuckets = new ItemStack(Items.BUCKET, stored);
            addItem(warehouse, emptyBuckets, player, source + ".empty_bucket");
            if (!emptyBuckets.isEmpty() && !player.getInventory().add(emptyBuckets))
                player.drop(emptyBuckets, false, net.minecraft.util.Prediction.PREDICTED);
        }
        return stack;
    }

    /**
     * 内部物品存入实现（处理堆叠限制等）
     */
    private static void addItemInternal(PlayerWarehouse warehouse, ItemStack stack, String source) {
        if (stack.isEmpty())
            return;

        List<PlayerWarehouse> group = warehouse.getSharedGroupWarehouses();
        // 优先存入当前仓库，然后是组内其他仓库。
        // 逐个成员按原语义处理（共享组内优先存自己），通知由外层 commit 统一合并。
        for (PlayerWarehouse pw : group) {
            if (!pw.prepareItem(stack)) break;
            addItemToSingleWarehouse(pw, stack, source);
            if (stack.isEmpty())
                break;
        }
    }

    /**
     * 把一次完整的存取操作包成“一次提交”。
     *
     * <p>例如 shift+点击让背包里的一整组物品进入仓库：内部会对每个成员、每个 key 分别写入，
     * 不加批处理就会产生多次缓存失效与多次同步排队，仓库越大越慢。
     *
     * @return 本次操作是否真的改变了仓库数据。{@code false} 时调用方不必再标脏或提交
     */
    public static boolean runBatched(PlayerWarehouse warehouse, Runnable action) {
        if (warehouse == null || action == null) {
            return false;
        }
        return warehouse.batchChanges(action);
    }

    private static void addItemToSingleWarehouse(PlayerWarehouse warehouse, ItemStack stack, String source) {
        if (stack.isEmpty())
            return;
        long limit = warehouse.getMaxItemStackSize();
        boolean changed = false;

        long existingCount = warehouse.getStoredItemAmount(stack);
        if (existingCount > 0) {
            if (limit > 0) {
                long canAdd = Math.max(0, limit - existingCount);
                if (canAdd > 0) {
                    int toAdd = (int) Math.min(stack.getCount(), canAdd);
                    InsertDecision decision = WarehouseWritePipeline.beforeInsert(warehouse, stack, toAdd, null, source);
                    if (!decision.allowed()) {
                        return;
                    }
                    long inserted = warehouse.insertItemToUnified(stack, decision.amount(), false);
                    if (inserted > 0) {
                        stack.shrink((int) inserted);
                        changed = true;
                    }
                }
            } else {
                InsertDecision decision = WarehouseWritePipeline.beforeInsert(warehouse, stack, stack.getCount(), null, source);
                if (!decision.allowed()) {
                    return;
                }
                long inserted = warehouse.insertItemToUnified(stack, decision.amount(), false);
                if (inserted > 0) {
                    stack.shrink((int) inserted);
                    changed = true;
                }
            }
        } else {
            int typeLimit = warehouse.getMaxStorageTypes();
            if (typeLimit < 0 || warehouse.getStoredItemTypeCount() < typeLimit) {
                if (limit > 0) {
                    int toAdd = (int) Math.min(stack.getCount(), limit);
                    if (toAdd > 0) {
                        InsertDecision decision = WarehouseWritePipeline.beforeInsert(warehouse, stack, toAdd, null, source);
                        if (!decision.allowed()) {
                            return;
                        }
                        long inserted = warehouse.insertItemToUnified(stack, decision.amount(), false);
                        if (inserted > 0) {
                            stack.shrink((int) inserted);
                            changed = true;
                        }
                    }
                } else {
                    InsertDecision decision = WarehouseWritePipeline.beforeInsert(warehouse, stack, stack.getCount(), null, source);
                    if (!decision.allowed()) {
                        return;
                    }
                    long inserted = warehouse.insertItemToUnified(stack, decision.amount(), false);
                    if (inserted > 0) {
                        stack.shrink((int) inserted);
                        changed = true;
                    }
                }
            }
        }

        if (changed) {
            // 视图是惰性的：这里不再强制重建整条目列表，下一次读取时才会按需重建。
            warehouse.markDirty();
        }
    }

    /**
     * 尝试将仓库物品转移到玩家背包
     */
    public static void tryTransferToInventory(PlayerWarehouse warehouse, int slotIndex, Player player) {
        if (!warehouse.isEnabled() || !warehouse.isQuickInteraction() || !warehouse.writable())
            return;

        ItemStack stackInSlot = warehouse.getItem(slotIndex);
        if (stackInSlot.isEmpty())
            return;

        // 流体提取逻辑
        if (isVirtualFluid(stackInSlot.getItem())) {
            int emptyBucketSlot = findEmptyBucket(player);
            if (emptyBucketSlot != -1) {
                ItemStack fluidBucket = getFluidBucket(stackInSlot.getItem());
                if (!fluidBucket.isEmpty()) {
                    // 先尝试扣除仓库库存，避免库存为 0 时仍能产出流体桶
                    ItemStack extracted = removeItem(warehouse, slotIndex, 1, true);
                    if (extracted.isEmpty()) {
                        return;
                    }

                    Slot slot = player.containerMenu.getSlot(emptyBucketSlot);
                    ItemStack bucketStack = slot.getItem();

                    bucketStack.shrink(1);
                    if (bucketStack.isEmpty())
                        slot.set(ItemStack.EMPTY);

                    if (!player.getInventory().add(fluidBucket)) {
                        player.drop(fluidBucket, false, net.minecraft.util.Prediction.PREDICTED);
                    }
                    player.containerMenu.broadcastChanges();
                }
            }
            return;
        }

        // 经验提取逻辑（Shift 点击尝试灌满背包中所有玻璃瓶）
        if (stackInSlot.is(com.portablestorage.item.ModItems.BOTTLED_EXPERIENCE)) {
            handleExperienceQuickTransfer(warehouse, player);
            return;
        }

        long realCount = warehouse.getRealCount(slotIndex);
        if (realCount <= 0) {
            return; // 确保有物品可提取
        }
        int toTake = (int) Math.min(stackInSlot.getMaxStackSize(), realCount);
        // Only give a stack that has actually been withdrawn. Reserve space in real inventory slots.
        for (int pass = 0; pass < 2 && toTake > 0; pass++) {
            for (int i = player.containerMenu.slots.size() - 1; i >= 0 && toTake > 0; i--) {
                Slot slot = player.containerMenu.slots.get(i);
                if (slot.container != player.getInventory() || slot.getContainerSlot() < 0
                        || slot.getContainerSlot() >= 36 || !slot.mayPlace(stackInSlot)) continue;
                ItemStack existing = slot.getItem();
                if (existing.isEmpty() != (pass == 1)) continue;
                if (!existing.isEmpty() && !ItemStack.isSameItemSameComponents(existing, stackInSlot)) continue;
                int space = Math.min(slot.getMaxStackSize(stackInSlot), stackInSlot.getMaxStackSize()) - existing.getCount();
                if (space <= 0) continue;
                ItemStack taken = removeItem(warehouse, slotIndex, Math.min(space, toTake), true);
                if (taken.isEmpty()) return;
                toTake -= taken.getCount();
                if (existing.isEmpty()) slot.set(taken);
                else { existing.grow(taken.getCount()); slot.setChanged(); }
            }
        }
    }

    /**
     * 移除物品逻辑
     */
    public static ItemStack removeItem(PlayerWarehouse warehouse, int slot, int amount, boolean force) {
        WarehouseEntry entry = warehouse.resolveVisibleEntry(slot);
        if (entry != null && amount > 0) {
            ItemStack itemType = entry.getItemStack();

            CustomData customData = itemType.get(net.minecraft.core.component.DataComponents.CUSTOM_DATA);
            boolean isCollapsed = false;
            if (customData != null) {
                isCollapsed = customData.copyTag().getBoolean(WarehouseConstants.SMART_COLLAPSE_TAG).orElse(false);
            }

            // 严禁提取折叠项
            if (isCollapsed) {
                return ItemStack.EMPTY;
            }

            // 严禁提取经验项 (虚拟物品)
            if (itemType.is(com.portablestorage.item.ModItems.BOTTLED_EXPERIENCE)) {
                return ItemStack.EMPTY;
            }

            if (!force && isVirtualFluid(itemType.getItem())) {
                return ItemStack.EMPTY;
            }

            // 流体提取逻辑
            FluidVariant fluid = getFluidForVirtualItem(itemType.getItem());
            if (fluid != null) {
                StorageWriteAudit.record("warehouse_manager.remove_fluid", "attempt");
                int bucketsExtracted;
                try (Transaction transaction = Transaction.openOuter()) {
                    long extracted = warehouse.extract(fluid, (long) amount * FluidConstants.BUCKET, transaction);
                    if (extracted % FluidConstants.BUCKET != 0) return ItemStack.EMPTY;
                    bucketsExtracted = (int) (extracted / FluidConstants.BUCKET);
                    transaction.commit();
                }
                if (bucketsExtracted > 0) {
                    StorageWriteAudit.record("warehouse_manager.remove_fluid", "success");
                    return itemType.copyWithCount(bucketsExtracted);
                }
                return ItemStack.EMPTY;
            }

            // 物品提取逻辑
            long toRemoveTotal = Math.min(amount, entry.getCount());
            if (!force) {
                toRemoveTotal = Math.min(toRemoveTotal, itemType.getMaxStackSize());
            }

            long remainingToRemove = toRemoveTotal;
            List<PlayerWarehouse> group = warehouse.getSharedGroupWarehouses();

            // 优先从当前仓库提取
            for (PlayerWarehouse pw : group) {
                if (remainingToRemove <= 0)
                    break;
                if (!pw.prepareItem(itemType)) break;
                remainingToRemove -= removeFromSingleWarehouse(pw, itemType, (int) remainingToRemove);
            }

            if (remainingToRemove < toRemoveTotal) {
                warehouse.markDirty();
                return itemType.copyWithCount((int) (toRemoveTotal - remainingToRemove));
            }
        }
        return ItemStack.EMPTY;
    }

    private static int removeFromSingleWarehouse(PlayerWarehouse warehouse, ItemStack template, int amount) {
        StorageWriteAudit.record("warehouse_manager.remove_item", "attempt");
        long removed = warehouse.extractItemFromUnified(template, amount, false);
        if (removed > 0) {
            warehouse.markDirty();
            StorageWriteAudit.record("warehouse_manager.remove_item", "success");
        }
        return (int) removed;
    }

    /**
     * 补货逻辑用的匹配提取
     */
    public static ItemStack takeMatching(PlayerWarehouse warehouse, ItemStack template, int amount,
            boolean matchComponents) {
        if (template.isEmpty() || amount <= 0) return ItemStack.EMPTY;
        ItemStack chosen = matchComponents ? template : ItemStack.EMPTY;
        int taken = 0;
        for (var member : warehouse.getSharedGroupWarehouses()) {
            if (chosen.isEmpty()) {
                var match = member.firstOfItem(template.getItem(), true);
                if (match == null) continue;
                chosen = match.getItemStack();
            }
            if (!member.prepareItem(chosen)) break;
            taken += (int)member.extractItemFromUnified(chosen, amount - taken, false);
            if (taken == amount) break;
        }
        return taken == 0 ? ItemStack.EMPTY : chosen.copyWithCount(taken);
    }

    public static ItemStack takeMatchingIngredient(PlayerWarehouse warehouse, Ingredient ingredient, int amount) {
        if (ingredient == null || ingredient.isEmpty() || amount <= 0) return ItemStack.EMPTY;
        for (var member : warehouse.getSharedGroupWarehouses()) {
            var match = member.firstMatchingItem(ingredient, true);
            if (match != null) return takeMatching(warehouse, match.getItemStack(), amount, true);
        }
        return ItemStack.EMPTY;
    }

    // 辅助方法

    private static void handleExperienceQuickTransfer(PlayerWarehouse warehouse, Player player) {
        if (!warehouse.writable()) return;
        long availableXp = 0;
        List<PlayerWarehouse> group = warehouse.getSharedGroupWarehouses();
        for (PlayerWarehouse pw : group) {
            availableXp = PlayerWarehouse.saturatedSum(availableXp, pw.getExperience());
        }

        if (availableXp < 11)
            return; // 11 XP per bottle

        int totalBottlesFilled = 0;
        // 扫描玩家整个背包找玻璃瓶
        for (int i = 0; i < player.containerMenu.slots.size(); i++) {
            Slot slot = player.containerMenu.slots.get(i);
            if (slot.container instanceof Inventory) {
                int containerSlot = slot.getContainerSlot();
                if (containerSlot >= 0 && containerSlot < 36) { // 仅限主背包和快捷栏
                    ItemStack stack = slot.getItem();
                    if (stack.is(Items.GLASS_BOTTLE)) {
                        int canFill = (int) Math.min(Integer.MAX_VALUE, availableXp / 11);
                        int toFill = Math.min(stack.getCount(), canFill);

                        long usedXp = (long) toFill * 11;
                        if (toFill > 0 && warehouse.spendSharedExperience(usedXp)) {
                            stack.shrink(toFill);
                            if (stack.isEmpty())
                                slot.set(ItemStack.EMPTY);

                            ItemStack expBottles = new ItemStack(Items.EXPERIENCE_BOTTLE, toFill);
                            if (!player.getInventory().add(expBottles)) {
                                player.drop(expBottles, false, net.minecraft.util.Prediction.PREDICTED);
                            }

                            availableXp -= usedXp;

                            totalBottlesFilled += toFill;
                            slot.setChanged();
                        }
                    }
                }
            }
            if (availableXp < 11)
                break;
        }

        if (totalBottlesFilled > 0) {
            warehouse.markDirty();
            player.containerMenu.broadcastChanges();
        }
    }

    public static ItemStack depositTemplate(PlayerWarehouse warehouse, ItemStack stack) {
        if (warehouse.isQuickInteraction()) {
            var virtual = getVirtualFluidForItem(stack.getItem());
            if (virtual != null) return new ItemStack(virtual);
        }
        return stack;
    }

    private static net.minecraft.world.item.Item getVirtualFluidForItem(net.minecraft.world.item.Item item) {
        if (item == Items.LAVA_BUCKET)
            return com.portablestorage.item.ModItems.VIRTUAL_LAVA;
        if (item == Items.WATER_BUCKET)
            return com.portablestorage.item.ModItems.VIRTUAL_WATER;
        if (item == Items.MILK_BUCKET)
            return com.portablestorage.item.ModItems.VIRTUAL_MILK;
        return null;
    }

    public static boolean isVirtualFluid(net.minecraft.world.item.Item item) {
        return item == com.portablestorage.item.ModItems.VIRTUAL_LAVA ||
                item == com.portablestorage.item.ModItems.VIRTUAL_WATER ||
                item == com.portablestorage.item.ModItems.VIRTUAL_MILK;
    }

    public static FluidVariant getFluidForVirtualItem(net.minecraft.world.item.Item item) {
        if (item == com.portablestorage.item.ModItems.VIRTUAL_LAVA)
            return FluidVariant.of(Fluids.LAVA);
        if (item == com.portablestorage.item.ModItems.VIRTUAL_WATER)
            return FluidVariant.of(Fluids.WATER);
        return null;
    }

    private static ItemStack getFluidBucket(net.minecraft.world.item.Item virtualFluid) {
        if (virtualFluid == com.portablestorage.item.ModItems.VIRTUAL_LAVA)
            return new ItemStack(Items.LAVA_BUCKET);
        if (virtualFluid == com.portablestorage.item.ModItems.VIRTUAL_WATER)
            return new ItemStack(Items.WATER_BUCKET);
        if (virtualFluid == com.portablestorage.item.ModItems.VIRTUAL_MILK)
            return new ItemStack(Items.MILK_BUCKET);
        return ItemStack.EMPTY;
    }

    private static int findEmptyBucket(Player player) {
        for (int i = 0; i < player.containerMenu.slots.size(); i++) {
            Slot slot = player.containerMenu.slots.get(i);
            // 仅搜索玩家主背包和快捷栏
            if (slot.container instanceof Inventory && slot.getContainerSlot() < 36
                    && slot.getItem().is(Items.BUCKET)) {
                return i;
            }
        }
        return -1;
    }

    public static boolean canStoreItem(PlayerWarehouse warehouse, ItemStack stack, Player player, String source) {
        if (stack.isEmpty()) {
            return false;
        }
        if (!checkItemNbtSize(stack, player)) {
            return false;
        }
        InsertDecision decision = WarehouseWritePipeline.beforeInsert(warehouse, stack, stack.getCount(), player, source);
        return decision.allowed();
    }

    /**
     * 检查物品NBT数据大小是否超过限制
     * 
     * @param stack  要检查的物品
     * @param player 玩家对象，用于获取registries
     * @return true表示可以存入，false表示超过限制
     */
    private static boolean checkItemNbtSize(ItemStack stack, Player player) {
        int maxSize = com.portablestorage.config.ModConfig.maxItemNbtSize;
        if (maxSize < 0) {
            return true; // -1表示不限制
        }

        try {
            // 从玩家的level获取registries
            if (player == null || player.level() == null) {
                return true; // 无法获取registries，允许存入
            }

            net.minecraft.nbt.Tag savedTag = net.minecraft.world.item.ItemStack.CODEC
                    .encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, stack)
                    .result()
                    .orElse(null);

            if (savedTag == null) {
                return true; // 没有NBT数据，允许存入
            }

            // 将NBT序列化为字节数组来计算大小
            // 使用 Tag 而不是 CompoundTag，因为 saveOptional 可能返回其他类型的 Tag
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            try (java.io.DataOutputStream dos = new java.io.DataOutputStream(baos)) {
                net.minecraft.nbt.NbtIo.writeUnnamedTag(savedTag, dos);
            }
            int size = baos.size();

            return size <= maxSize;
        } catch (Exception e) {
            // 如果检查失败，允许存入（避免阻止正常物品）
            com.portablestorage.PortableStorage.LOGGER.warn("Failed to check item NBT size", e);
            return true;
        }
    }
}
