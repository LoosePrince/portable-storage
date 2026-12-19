package com.portablestorage.storage;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.portablestorage.MinecraftTest;
import org.junit.jupiter.api.Test;

import com.portablestorage.storage.core.UnifiedWarehouseStorage;
import com.portablestorage.storage.key.ItemWarehouseKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

class UnifiedWarehouseStorageTest extends MinecraftTest {
    @Test
    void shouldSetDirtyOnMutation() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        ItemWarehouseKey itemA = new ItemWarehouseKey(new ItemStack(Items.STONE));
        assertFalse(storage.isDirty());
        storage.insert(itemA, 1, false);
        assertTrue(storage.isDirty());
        storage.clearDirty();
        assertFalse(storage.isDirty());
    }
}
