package com.portablestorage.mixin.client;

import com.portablestorage.client.handler.TooltipHandler;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SlotWidget.class)
public abstract class SlotWidgetMixin {
    @Inject(method = "extractTooltipForNextRenderPass", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/gui/components/inventory/SlotWidget;updateTooltip()V"), cancellable = true)
    private void portablestorage$extractWarehouseTooltip(GuiGraphicsExtractor graphics, CallbackInfo ci) {
        SlotWidget widget = (SlotWidget) (Object) this;
        int x = widget.isHovered() ? graphics.mouseX() : widget.getX() + widget.getWidth() / 2;
        int y = widget.isHovered() ? graphics.mouseY() : widget.getY() + widget.getHeight() / 2;
        if (TooltipHandler.handleTooltip(graphics, widget.slot(), x, y)) {
            ci.cancel();
        }
    }
}
