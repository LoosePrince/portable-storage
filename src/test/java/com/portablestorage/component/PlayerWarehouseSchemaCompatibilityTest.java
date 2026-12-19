package com.portablestorage.component;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.portablestorage.MinecraftTest;
import org.junit.jupiter.api.Test;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;

class PlayerWarehouseSchemaCompatibilityTest extends MinecraftTest {
    @Test
    void v2NbtRoundTripKeepsStateFieldsWithoutDirtyCallbackOnLoad() {
        UUID owner = UUID.fromString("00000000-0000-0000-0000-000000000301");
        UUID forbidden = UUID.fromString("00000000-0000-0000-0000-000000000302");
        PlayerWarehouse source = new PlayerWarehouse(owner, __ -> {
        });
        source.setOwnerName("Alice");
        source.setEnabled(true);
        source.setType(PlayerWarehouse.WarehouseType.FULL);
        source.setFolded(false);
        source.setVisibleRows(9);
        source.setSortMode(2);
        source.setAscending(true);
        source.setQuickInteraction(false);
        source.setSmartCollapse(true);
        source.setCraftRefill(false);
        source.setExperience(123L);
        source.setHopperFilters(List.of("minecraft:stone", "minecraft:dirt"), false);
        source.setFoodFilters(List.of("minecraft:apple"), true);
        source.setForbidden(forbidden, true);
        source.setRiftPlotX(11);
        source.setRiftPlotZ(12);
        source.setRiftInitialized(true);

        CompoundTag tag = new CompoundTag();
        source.writeNbt(tag, NbtOps.INSTANCE);

        AtomicInteger callbacks = new AtomicInteger();
        PlayerWarehouse target = new PlayerWarehouse(owner, __ -> callbacks.incrementAndGet());
        target.loadFromNbt(tag.copy(), NbtOps.INSTANCE);

        assertEquals(0, callbacks.get());
        assertEquals(0, target.getDirtyCount());
        assertEquals(2, target.getLoadedSchemaVersion());
        assertTrue(target.isLoadedFromUnifiedStorage());
        assertEquals("Alice", target.getOwnerName());
        assertEquals(PlayerWarehouse.WarehouseType.FULL, target.getType());
        assertTrue(target.isEnabled());
        assertFalse(target.isFolded());
        assertEquals(9, target.getVisibleRows());
        assertEquals(2, target.getSortMode());
        assertTrue(target.isAscending());
        assertFalse(target.isQuickInteraction());
        assertTrue(target.isSmartCollapse());
        assertFalse(target.isCraftRefill());
        assertEquals(123L, target.getExperience());
        assertEquals(List.of("minecraft:stone", "minecraft:dirt"), target.getHopperFilters());
        assertFalse(target.isHopperFilterBlacklist());
        assertEquals(List.of("minecraft:apple"), target.getFoodFilters());
        assertTrue(target.isFoodFilterBlacklist());
        assertTrue(target.isForbidden(forbidden));
        assertEquals(11, target.getRiftPlotX());
        assertEquals(12, target.getRiftPlotZ());
        assertTrue(target.isRiftInitialized());
    }

    @Test
    void malformedLegacyFluidEntryDoesNotThrowWhenRuntimeRegistriesAreAvailable() {
        PlayerWarehouse warehouse = new PlayerWarehouse(UUID.randomUUID(), __ -> {
        });
        CompoundTag v1 = new CompoundTag();

        ListTag fluids = new ListTag();
        CompoundTag broken = new CompoundTag();
        broken.putString("fluid", "not-a-valid-fluid");
        broken.putLong("amount", 1000L);
        fluids.add(broken);
        v1.put("fluids", fluids);

        assertDoesNotThrow(() -> warehouse.readNbt(v1, registry));
        assertTrue(warehouse.getFluidStorageMap().isEmpty());
    }
}
