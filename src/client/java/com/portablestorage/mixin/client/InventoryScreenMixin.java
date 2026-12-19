package com.portablestorage.mixin.client;

import com.portablestorage.client.gui.WarehouseScreen;
import com.portablestorage.util.WarehouseUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenPosition;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(InventoryScreen.class)
public abstract class InventoryScreenMixin {
    @Inject(method = "getRecipeBookButtonPosition", at = @At("RETURN"), cancellable = true)
    private void portablestorage$positionRecipeButton(CallbackInfoReturnable<ScreenPosition> cir) {
        var widget = ((WarehouseScreen) this).portablestorage$getWarehouseWidget();
        if (widget == null || !widget.shouldShow()) return;
        var screen = (AbstractContainerScreenAccessor) this;
        boolean expandedCrafting = WarehouseUtils.is3x3Enabled(Minecraft.getInstance().player);
        // The vanilla Y uses screen.height / 2, not the relocated inventory origin.
        // With a 3x3 grid the original button position would also cover crafting slots.
        cir.setReturnValue(new ScreenPosition(
                screen.portablestorage$getLeftPos() + (expandedCrafting ? 77 : 104),
                screen.portablestorage$getTopPos() + (expandedCrafting ? 5 : 61)));
    }
}
