package com.portablestorage.storage.world;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.portablestorage.PortableStorage;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.component.WarehouseDirectory;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

public final class PortablestorageSavedData extends SavedData implements WarehouseDirectory {
    public static final int SCHEMA_VERSION = 1;
    public static final String FILE_ID = "portablestorage";

    public static final Codec<PortablestorageSavedData> CODEC = new Codec<>() {
        @Override
        public <T> DataResult<T> encode(PortablestorageSavedData input, DynamicOps<T> ops, T prefix) {
            // 关键：这里刻意不使用 CompoundTag.CODEC。
            //
            // CompoundTag.CODEC 的 encode 实现是
            //   compoundTag -> new Dynamic<>(NbtOps.INSTANCE, compoundTag.copy())
            // 也就是“把整棵 NBT 树深拷贝一遍”再交给写出层。百万条物品的仓库
            // 备份这样一份拷贝，保存时必然 OutOfMemoryError
            // （崩溃栈顶正是 CompoundTag.copy / HashMap.putVal）。
            //
            // 这里改为把已构建好的 CompoundTag 直接用 ops 包装成 T：
            // NbtOps 的 Dynamic 只是持有引用，不会复制整棵树。
            return DataResult.success(encodeWithoutCopy(input.writeRoot(castTagOps(ops)), ops));
        }

        @Override
        public <T> DataResult<com.mojang.datafixers.util.Pair<PortablestorageSavedData, T>> decode(
                DynamicOps<T> ops,
                T input) {
            // 与 encode 对称：NBT 输入直接当成 CompoundTag 用，绝不能走 CompoundTag.CODEC。
            // 它的 decode 内部会 `tag.copy()` —— 读档时把整棵 NBT 树（含百万条目）深拷贝一次，
            // 和保存时的问题完全一样。实际读档路径的 input 就是 CompoundTag。
            if (input instanceof CompoundTag tag) {
                return DataResult.success(com.mojang.datafixers.util.Pair.of(readRoot(tag, castTagOps(ops)), input));
            }
            return CompoundTag.CODEC.decode(ops, input)
                    .map(pair -> pair.mapFirst(tag -> readRoot(tag, castTagOps(ops))));
        }
    };

    /**
     * 把已构建好的 {@link CompoundTag} 交给目标 ops，尽量零拷贝。
     *
     * <p>判断依据是 {@code ops.emptyMap()} 的运行时类型：NbtOps 及其包装类
     * （存档写入用的 {@code RegistryOps<NbtOps>}）返回的都是 {@link CompoundTag}，
     * 说明该 ops 的中间表示就是 NBT Tag 本身，可以直接返回构建好的树。
     *
     * <p>不能只判断 {@code ops instanceof NbtOps}：{@code SavedDataStorage} 实际传入的是
     * {@code registries.createSerializationContext(NbtOps.INSTANCE)}，即包了一层的
     * {@code RegistryOps}，直接判断会漏掉真实写盘路径，退回到会深拷贝整棵树的
     * {@link CompoundTag#CODEC} —— 那正是百万条目存档 OOM 的原因。
     */
    @SuppressWarnings("unchecked")
    private static <T> T encodeWithoutCopy(CompoundTag tag, DynamicOps<T> ops) {
        if (ops.emptyMap() instanceof CompoundTag) {
            // 中间表示就是 Tag，直接返回即完成编码，无需复制整棵树。
            return (T) tag;
        }
        // 非 NBT 目标（例如 JSON，仅测试/调试可能用到）：只能走通用编码。
        return CompoundTag.CODEC.encodeStart(ops, tag).getOrThrow();
    }

    public static final SavedDataType<PortablestorageSavedData> TYPE = new SavedDataType<>(
            PortableStorage.id(FILE_ID),
            PortablestorageSavedData::new,
            CODEC,
            DataFixTypes.SAVED_DATA_COMMAND_STORAGE);

    private final Map<UUID, PlayerWarehouse> warehouses = new LinkedHashMap<>();

    public static PortablestorageSavedData loadFor(HolderLookup.Provider registries, CompoundTag root) {
        return readRoot(root, registries);
    }

    @Override
    public PlayerWarehouse getWarehouse(UUID uuid) {
        return warehouses.get(uuid);
    }

    public PlayerWarehouse getOrCreateWarehouse(UUID uuid, String ownerName) {
        PlayerWarehouse warehouse = warehouses.computeIfAbsent(uuid, this::createWarehouse);
        if (ownerName != null && !ownerName.isBlank()) {
            warehouse.setOwnerName(ownerName);
        }
        return warehouse;
    }

    @Override
    public Collection<PlayerWarehouse> getAllWarehouses() {
        return warehouses.values();
    }

    public void markWarehouseDirty(UUID uuid, String reason) {
        setDirty();
    }

    public CompoundTag writeRoot(HolderLookup.Provider registries) {
        return writeRoot(registries.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE));
    }

    public CompoundTag writeRoot(DynamicOps<Tag> ops) {
        CompoundTag root = new CompoundTag();
        root.putInt("portablestorage_schema_version", SCHEMA_VERSION);

        ListTag list = new ListTag();
        for (Map.Entry<UUID, PlayerWarehouse> entry : warehouses.entrySet()) {
            CompoundTag warehouseTag = new CompoundTag();
            warehouseTag.putString("id", entry.getKey().toString());

            CompoundTag dataTag = new CompoundTag();
            entry.getValue().writeNbt(dataTag, ops);
            warehouseTag.put("data", dataTag);

            list.add(warehouseTag);
        }
        root.put("warehouses", list);
        return root;
    }

    private PlayerWarehouse createWarehouse(UUID uuid) {
        // 每个仓库必须把自己的改动上报给存档：否则玩家修改物品后，数据只在内存里，
        // 关服/崩溃时整座仓库丢失（只有下一次恰好有别的原因触发 setDirty 才会被保存）。
        PlayerWarehouse warehouse = new PlayerWarehouse(uuid, changed -> setDirty());
        warehouse.setWarehouseDirectory(this);
        return warehouse;
    }

    private static PortablestorageSavedData readRoot(CompoundTag root, HolderLookup.Provider registries) {
        return readRoot(root, registries.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE));
    }

    private static PortablestorageSavedData readRoot(CompoundTag root, DynamicOps<Tag> ops) {
        PortablestorageSavedData data = new PortablestorageSavedData();

        ListTag list = root.getList("warehouses").orElseGet(ListTag::new);
        for (int i = 0; i < list.size(); i++) {
            java.util.Optional<CompoundTag> warehouseTagOpt = list.getCompound(i);
            if (warehouseTagOpt.isEmpty()) {
                continue;
            }

            CompoundTag warehouseTag = warehouseTagOpt.get();
            UUID uuid = parseUuid(warehouseTag.getString("id").orElse(""));
            if (uuid == null) {
                continue;
            }

            CompoundTag dataTag = warehouseTag.getCompoundOrEmpty("data");
            PlayerWarehouse warehouse = data.createWarehouse(uuid);
            warehouse.loadFromNbt(dataTag, ops);
            data.warehouses.put(uuid, warehouse);
        }

        data.setDirty(false);
        return data;
    }

    private static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> DynamicOps<Tag> castTagOps(DynamicOps<T> ops) {
        return (DynamicOps<Tag>) ops;
    }
}