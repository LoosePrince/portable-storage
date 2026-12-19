package com.portablestorage.block.entity;

import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.logic.WarehouseManager;
import com.portablestorage.storage.service.WarehouseService;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.fabricmc.fabric.api.transfer.v1.storage.StorageView;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 绑定木桶的自动化物品存储。
 *
 * <h2>为什么不再复制共享组整表</h2>
 * 旧实现对共享组内每个成员调用 {@code unifiedStorageSnapshot()} 保存整张表，
 * 每次漏斗/管道操作的成本与仓库规模成正比，百万条目下会直接卡死主线程。
 * 现在只按<b>白名单</b>（木桶内最多 5 个标记物品）做变体点查：
 * <ul>
 *   <li>枚举：白名单去重后逐个变体跨成员求和，成本 O(白名单 × 成员数)；</li>
 *   <li>模拟（可插入量）：按精确变体查余额与种类上限，不遍历仓库；</li>
 *   <li>直接提取 / 视图提取：按精确变体逐成员扣减，成本 O(成员数)。</li>
 * </ul>
 *
 * <h2>事务</h2>
 * 所有修改都发生在调用方传入的 Fabric 交易里。回滚不再手工恢复快照，而是通过
 * {@link PlayerWarehouse#participateIn(TransactionContext, Runnable)} 把共享组各成员
 * 登记为交易参与者：嵌套交易只回滚本层，最外层提交后才触发一次仓库提交。
 * 因此“模拟”（打开嵌套交易后 abort）与真实操作的代码路径完全一致。
 */
public class BoundBarrelItemStorage implements Storage<ItemVariant> {
    private final PlayerWarehouse warehouse;
    private final SimpleContainer filters;
    private final MinecraftServer server;
    private final UUID ownerUuid;

    public BoundBarrelItemStorage(PlayerWarehouse warehouse, SimpleContainer filters, MinecraftServer server, UUID ownerUuid) {
        this.warehouse = warehouse;
        this.filters = filters;
        this.server = server;
        this.ownerUuid = ownerUuid;
    }

    private boolean isAllowed(ItemVariant resource) {
        for (int i = 0; i < filters.getContainerSize(); i++) {
            ItemStack filterStack = filters.getItem(i);
            if (!filterStack.isEmpty() && resource.matches(filterStack)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public long insert(ItemVariant resource, long maxAmount, TransactionContext transaction) {
        if (!isAllowed(resource) || maxAmount <= 0) return 0;

        // 物品堆叠数是 int：先截断再构造，避免 (int) 强转溢出成负数。
        long requested = Math.min(maxAmount, Integer.MAX_VALUE);
        ItemStack stack = resource.toStack((int) requested);

        // 在修改之前登记交易参与者：abort 时由 Fabric 的 savepoint 回滚所有成员，
        // 最外层 commit 时只提交一次仓库（替换旧的整表快照 + 手工恢复）。
        warehouse.participateIn(transaction, () -> commitOwnerWarehouse("bound_barrel.insert"));
        warehouse.withSuppressedDirtyNotifications(() -> {
            WarehouseManager.addItem(warehouse, stack, null, "bound_barrel.insert");
            return null;
        });

        // addItem 会按成员容量/种类上限实际接收，剩余数量留在 stack 里。
        return requested - stack.getCount();
    }

    @Override
    public long extract(ItemVariant resource, long maxAmount, TransactionContext transaction) {
        if (!isAllowed(resource) || maxAmount <= 0) return 0;

        long requested = Math.min(countStored(warehouse, resource.toStack(1)), maxAmount);
        if (requested <= 0) return 0;

        warehouse.participateIn(transaction, () -> commitOwnerWarehouse("bound_barrel.extract"));
        long extracted = warehouse.withSuppressedDirtyNotifications(
                () -> extractStored(warehouse, resource.toStack(1), requested));
        return Math.max(0, extracted);
    }

    /**
     * 按白名单枚举可用变体。
     *
     * <p>白名单最多 5 项，去重后逐个变体跨成员求和即可；不再遍历成员仓库的整张物品表。
     */
    @Override
    public Iterator<StorageView<ItemVariant>> iterator() {
        List<StorageView<ItemVariant>> views = new ArrayList<>();
        Set<ItemVariant> seen = new LinkedHashSet<>();

        for (int i = 0; i < filters.getContainerSize(); i++) {
            ItemStack filterStack = filters.getItem(i);
            if (filterStack.isEmpty()) {
                continue;
            }
            ItemVariant variant = ItemVariant.of(filterStack);
            if (!seen.add(variant)) {
                continue; // 同一变体重复标记只算一次
            }
            ItemStack template = filterStack.copyWithCount(1);
            long total = countStored(warehouse, template);
            if (total > 0) {
                views.add(new WarehouseItemStorageView(warehouse, variant, template, total,
                        reason -> commitOwnerWarehouse(reason)));
            }
        }

        return views.iterator();
    }

    private void commitOwnerWarehouse(String reason) {
        if (server != null && ownerUuid != null) {
            WarehouseService.commit(server, ownerUuid, reason);
        }
    }

    /** 共享组内某个精确变体的当前总数量（只读，O(成员数)）。 */
    private static long countStored(PlayerWarehouse root, ItemStack template) {
        long total = 0;
        for (PlayerWarehouse pw : root.getSharedGroupWarehouses()) {
            long amount = pw.getStoredItemAmount(template);
            if (amount <= 0) {
                continue;
            }
            if (Long.MAX_VALUE - total < amount) {
                return Long.MAX_VALUE;
            }
            total += amount;
        }
        return total;
    }

    /** 按共享组优先顺序扣减某个精确变体，返回实际扣减量（O(成员数)）。 */
    private static long extractStored(PlayerWarehouse root, ItemStack template, long amount) {
        long extracted = 0;
        for (PlayerWarehouse pw : root.getSharedGroupWarehouses()) {
            if (extracted >= amount) {
                break;
            }
            if (!pw.prepareItem(template)) break;
            long got = pw.extractItemFromUnified(template, amount - extracted, false);
            if (got > 0) {
                extracted += got;
                pw.markDirty();
            }
        }
        if (extracted > 0) {
            root.markDirty();
        }
        return extracted;
    }

    private static class WarehouseItemStorageView implements StorageView<ItemVariant> {
        private final PlayerWarehouse warehouse;
        private final ItemVariant variant;
        private final ItemStack template;
        private final Consumer<String> onCommitted;

        public WarehouseItemStorageView(PlayerWarehouse warehouse, ItemVariant variant, ItemStack template,
                long ignoredAmount, Consumer<String> onCommitted) {
            this.warehouse = warehouse;
            this.variant = variant;
            this.template = template;
            this.onCommitted = onCommitted;
        }

        @Override
        public long extract(ItemVariant resource, long maxAmount, TransactionContext transaction) {
            if (!resource.equals(variant) || maxAmount <= 0) return 0;

            // 用实时余额（而不是枚举时的快照）决定可提取量，避免同一交易内多视图重复超额提取。
            long requested = Math.min(countStored(warehouse, template), maxAmount);
            if (requested <= 0) return 0;

            warehouse.participateIn(transaction, () -> onCommitted.accept("bound_barrel.view_extract"));
            long extracted = warehouse.withSuppressedDirtyNotifications(
                    () -> extractStored(warehouse, template, requested));
            return Math.max(0, extracted);
        }

        @Override
        public boolean isResourceBlank() {
            return variant.isBlank();
        }

        @Override
        public ItemVariant getResource() {
            return variant;
        }

        @Override
        public long getAmount() {
            return countStored(warehouse, template);
        }

        @Override
        public long getCapacity() {
            long capacity = 0;
            for (PlayerWarehouse member : warehouse.getSharedGroupWarehouses()) {
                long limit = member.getMaxItemStackSize();
                if (limit <= 0 || limit > Long.MAX_VALUE - capacity) return Long.MAX_VALUE;
                capacity += limit;
            }
            return capacity;
        }
    }
}
