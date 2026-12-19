package com.portablestorage.network;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.portablestorage.component.PlayerWarehouse;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;

/**
 * 仓库的“非物品状态”：开关/类型/偏好、升级槽、过滤器、收藏、经验、裂隙定位等。
 *
 * <p>它在同步包里只随<b>第一页</b>发送一次，而不是像旧实现那样跟着每一次数据变更整包重发。
 * 这些字段大多只在玩家主动操作时变化，体积也很小，和“几千个物品”完全不是一个量级。
 */
public record WarehouseClientState(
        UUID ownerUuid,
        String ownerName,
        boolean enabled,
        int warehouseTypeOrdinal,
        boolean folded,
        int visibleRows,
        int upgradeScrollOffset,
        int sortMode,
        boolean ascending,
        boolean quickInteraction,
        boolean smartCollapse,
        boolean craftRefill,
        long experience,
        List<String> pinnedItemIds,
        List<UpgradeEntry> upgrades,
        List<String> hopperFilters,
        boolean hopperFilterBlacklist,
        List<String> foodFilters,
        boolean foodFilterBlacklist,
        List<UUID> forbiddenPlayers,
        RiftState rift) {

    /**
     * 升级槽里的一个物品。
     *
     * <p>{@link ItemStack} 没有覆写 {@code equals}（按引用比较），如果直接用 record 生成的相等性，
     * {@link WarehouseClientState} 每次 {@code capture()} 都会被判定为“变了”，导致每 tick 重复下发状态。
     * 因此这里按“物品 + 组件 + 数量”显式比较。
     */
    public record UpgradeEntry(Identifier id, ItemStack stack) {
        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            return obj instanceof UpgradeEntry other
                    && id.equals(other.id)
                    && ItemStack.matches(stack, other.stack);
        }

        @Override
        public int hashCode() {
            return 31 * id.hashCode() + ItemStack.hashItemAndComponents(stack);
        }
    }

    /** 裂隙升级的定位数据。 */
    public record RiftState(Identifier returnDim, Integer returnX, Integer returnY, Integer returnZ,
            float returnYaw, float returnPitch, int plotX, int plotZ, boolean initialized,
            Integer lastX, Integer lastY, Integer lastZ, float lastYaw, float lastPitch, UUID avatarUuid) {
    }

    /** 从服务端仓库快照出状态。 */
    public static WarehouseClientState capture(PlayerWarehouse warehouse) {
        List<UpgradeEntry> upgrades = new ArrayList<>();
        for (var entry : warehouse.getUpgradeStorage().entrySet()) {
            if (!entry.getValue().isEmpty()) {
                upgrades.add(new UpgradeEntry(entry.getKey(), entry.getValue().copy()));
            }
        }
        net.minecraft.core.BlockPos returnPos = warehouse.getRiftReturnPos();
        net.minecraft.core.BlockPos lastPos = warehouse.getRiftLastPos();
        RiftState rift = new RiftState(
                warehouse.getRiftReturnDim(),
                returnPos == null ? null : returnPos.getX(),
                returnPos == null ? null : returnPos.getY(),
                returnPos == null ? null : returnPos.getZ(),
                warehouse.getRiftReturnYaw(), warehouse.getRiftReturnPitch(),
                warehouse.getRiftPlotX(), warehouse.getRiftPlotZ(), warehouse.isRiftInitialized(),
                lastPos == null ? null : lastPos.getX(),
                lastPos == null ? null : lastPos.getY(),
                lastPos == null ? null : lastPos.getZ(),
                warehouse.getRiftLastYaw(), warehouse.getRiftLastPitch(),
                warehouse.getAvatarUuid());
        List<UUID> forbidden = new ArrayList<>(warehouse.getForbiddenPlayers());
        // 两个集合在仓库里是 HashSet：迭代顺序虽然在同一运行期内稳定，但“增删一次后重新加回”
        // 会改变顺序。这里排序，避免内容相同却被判成“状态变了”，从而每 tick 多发一次状态包。
        forbidden.sort(null);
        List<String> pinned = new ArrayList<>();
        for (Identifier id : warehouse.getPinnedItemIds()) {
            pinned.add(id.toString());
        }
        pinned.sort(null);
        return new WarehouseClientState(
                warehouse.getOwnerUuid(),
                warehouse.getOwnerName(),
                warehouse.isEnabled(),
                warehouse.getType().ordinal(),
                warehouse.isFolded(),
                warehouse.getVisibleRows(),
                warehouse.getUpgradeScrollOffset(),
                warehouse.getSortMode(),
                warehouse.isAscending(),
                warehouse.isQuickInteraction(),
                warehouse.isSmartCollapse(),
                warehouse.isCraftRefill(),
                warehouse.getExperience(),
                List.copyOf(pinned),
                List.copyOf(upgrades),
                List.copyOf(warehouse.getHopperFilters()),
                warehouse.isHopperFilterBlacklist(),
                List.copyOf(warehouse.getFoodFilters()),
                warehouse.isFoodFilterBlacklist(),
                List.copyOf(forbidden),
                rift);
    }

    /** 把状态应用到客户端本地镜像（不触发回写同步）。 */
    public void applyTo(PlayerWarehouse warehouse) {
        warehouse.withSuppressedDirtyNotifications(() -> {
            warehouse.applyRemoteState(
                    ownerName, enabled, WarehouseTypeResolver.of(warehouseTypeOrdinal), folded, visibleRows,
                    upgradeScrollOffset, sortMode, ascending, quickInteraction, smartCollapse, craftRefill,
                    experience, pinnedItemIds, upgrades, hopperFilters, hopperFilterBlacklist, foodFilters,
                    foodFilterBlacklist, forbiddenPlayers, rift);
            return null;
        });
    }

    // ========== 编解码 ==========

    public void write(FriendlyByteBuf buf) {
        buf.writeUUID(ownerUuid);
        buf.writeUtf(ownerName, 64);
        buf.writeBoolean(enabled);
        buf.writeByte(warehouseTypeOrdinal);
        buf.writeBoolean(folded);
        buf.writeVarInt(visibleRows);
        buf.writeVarInt(upgradeScrollOffset);
        buf.writeByte(sortMode);
        buf.writeBoolean(ascending);
        buf.writeBoolean(quickInteraction);
        buf.writeBoolean(smartCollapse);
        buf.writeBoolean(craftRefill);
        buf.writeVarLong(experience);
        writeStringList(buf, pinnedItemIds);
        buf.writeVarInt(upgrades.size());
        for (UpgradeEntry entry : upgrades) {
            buf.writeUtf(entry.id().toString(), 128);
            buf.writeNbt(com.portablestorage.component.WarehouseEntry.itemToNbt(entry.stack(),
                    net.minecraft.nbt.NbtOps.INSTANCE));
        }
        writeStringList(buf, hopperFilters);
        buf.writeBoolean(hopperFilterBlacklist);
        writeStringList(buf, foodFilters);
        buf.writeBoolean(foodFilterBlacklist);
        buf.writeVarInt(forbiddenPlayers.size());
        for (UUID uuid : forbiddenPlayers) {
            buf.writeUUID(uuid);
        }
        buf.writeBoolean(rift != null);
        if (rift != null) {
            buf.writeBoolean(rift.returnDim() != null);
            if (rift.returnDim() != null) {
                buf.writeUtf(rift.returnDim().toString(), 128);
            }
            writeOptionalInt(buf, rift.returnX());
            writeOptionalInt(buf, rift.returnY());
            writeOptionalInt(buf, rift.returnZ());
            buf.writeFloat(rift.returnYaw());
            buf.writeFloat(rift.returnPitch());
            buf.writeInt(rift.plotX());
            buf.writeInt(rift.plotZ());
            buf.writeBoolean(rift.initialized());
            writeOptionalInt(buf, rift.lastX());
            writeOptionalInt(buf, rift.lastY());
            writeOptionalInt(buf, rift.lastZ());
            buf.writeFloat(rift.lastYaw());
            buf.writeFloat(rift.lastPitch());
            buf.writeBoolean(rift.avatarUuid() != null);
            if (rift.avatarUuid() != null) {
                buf.writeUUID(rift.avatarUuid());
            }
        }
    }

    public static WarehouseClientState read(FriendlyByteBuf buf) {
        UUID owner = buf.readUUID();
        String ownerName = buf.readUtf(64);
        boolean enabled = buf.readBoolean();
        int typeOrdinal = buf.readByte();
        boolean folded = buf.readBoolean();
        int visibleRows = buf.readVarInt();
        int upgradeScrollOffset = buf.readVarInt();
        int sortMode = buf.readByte();
        boolean ascending = buf.readBoolean();
        boolean quick = buf.readBoolean();
        boolean smart = buf.readBoolean();
        boolean craftRefill = buf.readBoolean();
        long experience = buf.readVarLong();
        List<String> pinned = readStringList(buf);
        int upgradeCount = buf.readVarInt();
        List<UpgradeEntry> upgrades = new ArrayList<>(upgradeCount);
        for (int i = 0; i < upgradeCount; i++) {
            Identifier id = Identifier.parse(buf.readUtf(128));
            CompoundTag tag = buf.readNbt();
            ItemStack stack = tag == null ? ItemStack.EMPTY
                    : com.portablestorage.component.WarehouseEntry.itemFromNbt(tag,
                            net.minecraft.nbt.NbtOps.INSTANCE);
            upgrades.add(new UpgradeEntry(id, stack));
        }
        List<String> hopperFilters = readStringList(buf);
        boolean hopperBlacklist = buf.readBoolean();
        List<String> foodFilters = readStringList(buf);
        boolean foodBlacklist = buf.readBoolean();
        int forbiddenCount = buf.readVarInt();
        List<UUID> forbidden = new ArrayList<>(forbiddenCount);
        for (int i = 0; i < forbiddenCount; i++) {
            forbidden.add(buf.readUUID());
        }
        RiftState rift = null;
        if (buf.readBoolean()) {
            Identifier dim = buf.readBoolean() ? Identifier.parse(buf.readUtf(128)) : null;
            Integer rx = readOptionalInt(buf);
            Integer ry = readOptionalInt(buf);
            Integer rz = readOptionalInt(buf);
            float returnYaw = buf.readFloat();
            float returnPitch = buf.readFloat();
            int plotX = buf.readInt();
            int plotZ = buf.readInt();
            boolean initialized = buf.readBoolean();
            Integer lx = readOptionalInt(buf);
            Integer ly = readOptionalInt(buf);
            Integer lz = readOptionalInt(buf);
            float lastYaw = buf.readFloat();
            float lastPitch = buf.readFloat();
            UUID avatar = buf.readBoolean() ? buf.readUUID() : null;
            rift = new RiftState(dim, rx, ry, rz, returnYaw, returnPitch, plotX, plotZ, initialized,
                    lx, ly, lz, lastYaw, lastPitch, avatar);
        }
        return new WarehouseClientState(owner, ownerName, enabled, typeOrdinal, folded, visibleRows,
                upgradeScrollOffset, sortMode, ascending, quick, smart, craftRefill, experience,
                List.copyOf(pinned), List.copyOf(upgrades), List.copyOf(hopperFilters), hopperBlacklist,
                List.copyOf(foodFilters), foodBlacklist, List.copyOf(forbidden), rift);
    }

    private static void writeStringList(FriendlyByteBuf buf, List<String> values) {
        buf.writeVarInt(values.size());
        for (String value : values) {
            buf.writeUtf(value, 256);
        }
    }

    private static List<String> readStringList(FriendlyByteBuf buf) {
        int size = buf.readVarInt();
        List<String> values = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            values.add(buf.readUtf(256));
        }
        return values;
    }

    private static void writeOptionalInt(FriendlyByteBuf buf, Integer value) {
        buf.writeBoolean(value != null);
        if (value != null) {
            buf.writeInt(value);
        }
    }

    private static Integer readOptionalInt(FriendlyByteBuf buf) {
        return buf.readBoolean() ? buf.readInt() : null;
    }

    /** 小工具：把序号解析回仓库类型，越界时退回 NONE。 */
    private static final class WarehouseTypeResolver {
        static PlayerWarehouse.WarehouseType of(int ordinal) {
            PlayerWarehouse.WarehouseType[] values = PlayerWarehouse.WarehouseType.values();
            return ordinal >= 0 && ordinal < values.length ? values[ordinal] : PlayerWarehouse.WarehouseType.NONE;
        }
    }

    }