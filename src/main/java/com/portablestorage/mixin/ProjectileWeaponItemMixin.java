package com.portablestorage.mixin;

import com.portablestorage.logic.WarehouseAmmoBridge;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ProjectileWeaponItem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ProjectileWeaponItem.class)
public abstract class ProjectileWeaponItemMixin {
    @Inject(method = "draw", at = @At("RETURN"), cancellable = true)
    private static void onDraw(ItemStack weapon, ItemStack ammo, LivingEntity shooter,
                               CallbackInfoReturnable<List<ItemStack>> result) {
        if (shooter instanceof ServerPlayer player && !WarehouseAmmoBridge.acceptDraw(player, ammo, result.getReturnValue())) {
            result.setReturnValue(List.of());
        }
    }
}
