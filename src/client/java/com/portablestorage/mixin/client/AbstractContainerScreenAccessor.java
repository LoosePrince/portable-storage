package com.portablestorage.mixin.client;

import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(AbstractContainerScreen.class)
public interface AbstractContainerScreenAccessor {
    @Accessor("leftPos")
    int portablestorage$getLeftPos();

    @Accessor("leftPos")
    void portablestorage$setLeftPos(int leftPos);

    @Accessor("topPos")
    int portablestorage$getTopPos();

    @Accessor("topPos")
    void portablestorage$setTopPos(int topPos);

    @Accessor("imageHeight")
    int portablestorage$getImageHeight();

    @Accessor("imageWidth")
    int portablestorage$getImageWidth();

    @Invoker("updateSlotWidgets")
    void portablestorage$updateSlotWidgets();

    @Invoker("getHoveredSlot")
    SlotWidget portablestorage$getHoveredSlotWidget();

    @Invoker("getFocusedSlotWidget")
    SlotWidget portablestorage$getFocusedSlotWidget();
}
