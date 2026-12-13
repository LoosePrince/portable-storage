package com.portablestorage.storage.key;

import java.util.Objects;

import com.mojang.serialization.DynamicOps;
import com.portablestorage.component.WarehouseEntry;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;

public final class ItemWarehouseKey implements WarehouseStackKey {
    private final ItemStack template;
    private final DataComponentPatch componentsPatch;

    public ItemWarehouseKey(ItemStack stack) {
        this.template = stack.copyWithCount(1);
        this.componentsPatch = this.template.getComponentsPatch();
    }

    public ItemStack toStack() {
        return template.copyWithCount(1);
    }

    /**
     * 物品类型本身（不含组件与数量）。
     *
     * <p>存档写盘与收藏判断只需要物品 ID，用它可以避免为百万条目逐个调用
     * {@link #toStack()} 复制 ItemStack。
     */
    public net.minecraft.world.item.Item item() {
        return template.getItem();
    }

    /**
     * 显示名称（不复制 ItemStack）。
     *
     * <p>按名称排序时要用；{@code template} 是构造时复制的私有副本，只读访问安全。
     */
    public net.minecraft.network.chat.Component displayName() {
        return template.getHoverName();
    }

    public boolean matches(ItemStack stack) {
        return ItemStack.isSameItemSameComponents(this.template, stack);
    }

    public DataComponentPatch getComponentsPatch() {
        return componentsPatch;
    }

    @Override
    public String typeId() {
        return TYPE_ITEM;
    }

    @Override
    public CompoundTag toNbt(HolderLookup.Provider registries) {
        return toNbt(registries.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE));
    }

    @Override
    public CompoundTag toNbt(DynamicOps<Tag> ops) {
        CompoundTag tag = new CompoundTag();
        tag.putString("type", TYPE_ITEM);
        tag.put("stack", WarehouseEntry.itemToNbt(template, ops));
        return tag;
    }

    public static ItemWarehouseKey fromNbt(CompoundTag tag, HolderLookup.Provider registries) {
        return fromNbt(tag, registries.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE));
    }

    public static ItemWarehouseKey fromNbt(CompoundTag tag, DynamicOps<Tag> ops) {
        CompoundTag stackTag = tag.getCompound("stack").orElse(new CompoundTag());
        ItemStack stack = WarehouseEntry.itemFromNbt(stackTag, ops);
        if (stack.isEmpty()) {
            throw new IllegalArgumentException("Invalid item key payload");
        }
        return new ItemWarehouseKey(stack);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof ItemWarehouseKey other)) {
            return false;
        }
        return ItemStack.isSameItemSameComponents(this.template, other.template);
    }

    @Override
    public int hashCode() {
        return Objects.hash(template.getItem(), componentsPatch);
    }
}
