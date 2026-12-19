package com.portablestorage.item;

import com.portablestorage.testing.WarehouseTrial;
import com.portablestorage.testing.WarehouseTrials;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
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

    public void appendTooltip(Consumer<Component> tooltip) {
        tooltip.accept(Component.translatable("item.portablestorage.trial.hint"));
        tooltip.accept(Component.translatable(test.key() + ".hint"));
    }
}
