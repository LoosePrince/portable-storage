package com.portablestorage.component;

import java.util.Collection;
import java.util.UUID;

import com.portablestorage.storage.key.WarehouseStackKey;

public interface WarehouseDirectory {
    PlayerWarehouse getWarehouse(UUID uuid);

    Collection<PlayerWarehouse> getAllWarehouses();

    /**
     * 为某个仓库 key 分配一个在本次运行内稳定、且服务端/客户端一致的排序序号。
     *
     * <p>为什么需要它：仓库排序的比较器在“置顶 + 排序模式”全部相等时，最后只剩稳定性。
     * 如果服务端与客户端对同一批物品的插入顺序不同，排序结果就会不同，槽位索引随之错位，
     * 点击会取到别的物品。这里给每个 key 一个显式序号作为最终 tiebreaker，两边都使用它。
     *
     * <p>序号只需要在“一次会话内”稳定：它不参与持久化，重登后重新分配即可。
     */
    default int ordinalOf(WarehouseStackKey key) {
        return key.hashCode();
    }

    default Collection<PlayerWarehouse> consumers(UUID provider) { return getAllWarehouses(); }

    default void sharingChanged(PlayerWarehouse changed) { invalidateSharedGroupCaches(); }

    default void invalidateSharedGroupCaches() {
        for (PlayerWarehouse warehouse : getAllWarehouses()) {
            warehouse.invalidateSharedGroupCacheOnly();
        }
    }
}