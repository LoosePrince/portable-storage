package com.portablestorage.mixin.client;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.portablestorage.client.gui.WarehouseScreen;
import com.portablestorage.client.gui.WarehouseWidget;

import com.portablestorage.config.ModConfig;
import net.minecraft.client.gui.components.Renderable;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.inventory.AbstractRecipeBookScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.gui.screens.inventory.CraftingScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;

@Mixin(AbstractRecipeBookScreen.class)
public abstract class AbstractRecipeBookScreenMixin {
    @Redirect(method = "initButton", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/gui/screens/inventory/AbstractRecipeBookScreen;addRenderableWidget(Lnet/minecraft/client/gui/components/events/GuiEventListener;)Lnet/minecraft/client/gui/components/events/GuiEventListener;"))
    private <T extends GuiEventListener & Renderable & NarratableEntry> T portablestorage$addRecipeBookButton(
            AbstractRecipeBookScreen<?> screen, T button) {
        if (ModConfig.hideRecipeBook && (screen instanceof InventoryScreen || screen instanceof CraftingScreen)) {
            return button;
        }
        return ((ScreenAccessor) screen).invokeAddRenderableWidget(button);
    }

    @Inject(method = "init", at = @At("RETURN"))
    private void portablestorage$finishInventoryLayout(CallbackInfo ci) {
        if ((Object) this instanceof InventoryScreen
                && (Object) this instanceof WarehouseScreen screen) {
            WarehouseWidget widget = screen.portablestorage$getWarehouseWidget();
            if (widget != null) {
                widget.refreshPosition();
            }
        }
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
