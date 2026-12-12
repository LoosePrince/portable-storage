package com.portablestorage.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.portablestorage.client.gui.WarehouseScreen;
import com.portablestorage.client.gui.WarehouseWidget;

import net.minecraft.client.gui.screens.inventory.AbstractRecipeBookScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;

@Mixin(AbstractRecipeBookScreen.class)
public abstract class AbstractRecipeBookScreenMixin {

    @Inject(method = "charTyped", at = @At("HEAD"), cancellable = true)
    private void portablestorage$charTypedWarehouseSearchFirst(CharacterEvent event, CallbackInfoReturnable<Boolean> cir) {
        if (!((Object) this instanceof WarehouseScreen s))
            return;
        WarehouseWidget w = s.portablestorage$getWarehouseWidget();
        if (w != null && w.tryConsumeCharForSearch(event))
            cir.setReturnValue(true);
    }

    /**
     * 配方书界面会先处理按键（例如 ESC 关闭配方书、快捷键抢走输入），
     * 搜索框聚焦时优先把按键交给仓库搜索框。
     */
    @Inject(method = "keyPressed", at = @At("HEAD"), cancellable = true)
    private void portablestorage$keyPressedWarehouseSearchFirst(KeyEvent event, CallbackInfoReturnable<Boolean> cir) {
        if (!((Object) this instanceof WarehouseScreen s))
            return;
        WarehouseWidget w = s.portablestorage$getWarehouseWidget();
        if (w != null && w.isSearchFocused() && w.keyPressed(event))
            cir.setReturnValue(true);
    }

    /**
     * 点击配方书面板时不会走到 AbstractContainerScreen 的鼠标处理，
     * 这里补充“点击搜索框外取消焦点”的行为。
     */
    @Inject(method = "mouseClicked", at = @At("HEAD"))
    private void portablestorage$clickOutsideUnfocusWarehouseSearch(MouseButtonEvent event, boolean doubleClick, CallbackInfoReturnable<Boolean> cir) {
        if (!((Object) this instanceof WarehouseScreen s))
            return;
        WarehouseWidget w = s.portablestorage$getWarehouseWidget();
        if (w != null)
            w.dropSearchFocusIfClickedOutside(event.x(), event.y());
    }
}
