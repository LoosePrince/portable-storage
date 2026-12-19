package com.portablestorage.logic;

import com.portablestorage.storage.service.WarehouseService;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

/** A getProjectile probe may never be drawn. Track only its exact, transient stack. */
public final class WarehouseAmmoBridge {
    private static final Map<ItemStack,UUID> VIRTUAL = Collections.synchronizedMap(new WeakHashMap<>());

    private WarehouseAmmoBridge() {}

    public static void remember(ServerPlayer player, ItemStack ammo) {
        if (!ammo.isEmpty()) VIRTUAL.put(ammo, player.getUUID());
    }

    /** Called after vanilla computes ammo use, before the caller receives any projectiles. */
    public static boolean acceptDraw(ServerPlayer player, ItemStack ammo, List<ItemStack> projectiles) {
        UUID owner = VIRTUAL.get(ammo);
        if (owner == null) return true;
        if (!owner.equals(player.getUUID()) || projectiles.isEmpty()) return false;
        var warehouse = WarehouseService.get(player);
        if (warehouse == null || !warehouse.isEnabled() || !warehouse.writable()) return false;
        // Infinity and other no-consumption effects leave the virtual stack intact.
        if (!ammo.isEmpty()) return warehouse.getStoredItemAmount(ammo) > 0;
        VIRTUAL.remove(ammo);
        ItemStack drawn = projectiles.getFirst();
        if (drawn.isEmpty()) return false;
        return WarehouseService.commitIfWarehouseChanged(player, warehouse, "warehouse_ammo.draw",
                () -> warehouse.extractItemFromUnified(drawn, 1, false) == 1);
    }
}
