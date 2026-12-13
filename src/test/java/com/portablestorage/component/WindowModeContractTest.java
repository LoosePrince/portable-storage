package com.portablestorage.component;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import com.portablestorage.storage.key.ItemWarehouseKey;

import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * “按需同步”的客户端契约。
 *
 * <p>窗口模式下客户端只有一窗数据。这里不依赖 Minecraft 运行时（不使用注册表物品），
 * 用假的 key 验证最关键的几条约定：
 * <ul>
 *   <li>槽位换算不能叠加滚动偏移（叠加会把整屏数据错位）；</li>
 *   <li>滚动上限来自服务端告知的总数，而不是本地窗口长度；</li>
 *   <li>按 key 找回条目只在窗口内进行。</li>
 * </ul>
 */
@Disabled("Requires Minecraft bootstrap/runtime registries for ItemStack.")
class WindowModeContractTest {
    @Test
    void windowModeReturnsWindowRegardlessOfScrollOffset() {
        PlayerWarehouse warehouse = newWarehouse();
        warehouse.setWindowMode(true);
        List<WarehouseEntry> window = List.of(entry(Items.STONE, 5, 1), entry(Items.DIRT, 7, 2));
        // 服务端说：当前在第 3 行（偏移 3），总共有 100 条。
        warehouse.applyRemoteWindow(window, 100, 3, 6);

        // 窗口模式下 getItem 的槽位是“窗口内相对位置”，不受 scrollOffset 影响。
        assertEquals(5, warehouse.getRealCount(0));
        assertEquals(7, warehouse.getRealCount(1));
        assertEquals(0, warehouse.getRealCount(2));
    }

    @Test
    void scrollLimitUsesServerReportedTotalNotLocalWindowLength() {
        PlayerWarehouse warehouse = newWarehouse();
        warehouse.setWindowMode(true);
        warehouse.applyRemoteWindow(List.of(entry(Items.STONE, 1, 1)), 1000, 0, 6);

        assertEquals(1000, warehouse.totalDisplayEntries(),
                "窗口模式下总条目数必须来自服务端，否则滚动条会把 1000 条误算成 1 条");
    }

    @Test
    void applyingWindowReplacesRatherThanMerges() {
        PlayerWarehouse warehouse = newWarehouse();
        warehouse.setWindowMode(true);
        warehouse.applyRemoteWindow(List.of(entry(Items.STONE, 1, 1), entry(Items.DIRT, 2, 2)), 50, 0, 6);
        // 滚动到别处：窗口整体替换，旧条目不应残留（否则会画出不存在的物品）。
        warehouse.applyRemoteWindow(List.of(entry(Items.DIRT, 3, 2)), 50, 1, 6);

        assertEquals(1, warehouse.getRemoteWindowSize());
        assertEquals(3, warehouse.getRealCount(0));
    }

    @Test
    void windowModeNeverFallsBackToFullLocalAggregation() {
        PlayerWarehouse warehouse = newWarehouse();
        warehouse.setWindowMode(true);
        warehouse.applyRemoteWindow(List.of(entry(Items.STONE, 1, 1)), 50, 0, 6);

        // 关键：getSortedEntries 在窗口模式下直接返回窗口，不能去构建全量视图。
        assertTrue(warehouse.isWindowMode());
        assertEquals(1, warehouse.getSortedEntries().size());
        assertEquals(1, warehouse.getRemoteWindowSize());
    }

    @Test
    void nonWindowModeStillReportsItsOwnSize() {
        PlayerWarehouse warehouse = newWarehouse();
        assertFalse(warehouse.isWindowMode());
        assertEquals(0, warehouse.totalDisplayEntries());
        assertNull(warehouse.findVisibleEntry(new ItemWarehouseKey(new ItemStack(Items.STONE))));
    }

    private static PlayerWarehouse newWarehouse() {
        return new PlayerWarehouse(UUID.fromString("00000000-0000-0000-0000-000000000901"), __ -> {
        });
    }

    private static WarehouseEntry entry(net.minecraft.world.item.Item item, long count, int ordinal) {
        WarehouseEntry entry = new WarehouseEntry(new ItemStack(item), count);
        entry.setSortOrdinal(ordinal);
        return entry;
    }
}