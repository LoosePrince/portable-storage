package com.portablestorage.item;

import com.portablestorage.testing.WarehouseTrial;
import com.portablestorage.testing.WarehouseTrials;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import net.minecraft.world.level.Level;
import java.util.function.Consumer;

public final class WarehouseTrialItem extends Item {
    private final WarehouseTrial test;

    public WarehouseTrialItem(Properties properties, WarehouseTrial test) {
        super(properties);
        this.test = test;
    }

    @Override
    public InteractionResult use(Level level, Player player, InteractionHand hand) {
        if (level.isClientSide()) return InteractionResult.SUCCESS;
        if (player instanceof net.minecraft.server.level.ServerPlayer serverPlayer)
            WarehouseTrials.use(serverPlayer, test, player.isShiftKeyDown());
        return InteractionResult.SUCCESS;
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, TooltipDisplay display,
            Consumer<Component> tooltip, TooltipFlag flag) {
        tooltip.accept(Component.translatable("item.portablestorage.trial.hint"));
        tooltip.accept(Component.translatable(test.key() + ".hint"));
    }
}
