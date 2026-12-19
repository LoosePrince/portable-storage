package com.portablestorage.item;

import com.portablestorage.PortableStorage;

import net.fabricmc.fabric.api.creativetab.v1.FabricCreativeModeTab;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;

/**
 * 模组专属的创造模式标签页。
 *
 * <p>为什么需要它：本模组的物品（虚拟流体、调试工具）在创造模式里原本混在原版标签页中，
 * 既不好找，也会让“模组物品”看起来像原版物品。独立标签页让所有物品集中可见，
 * 调试工具也只在需要时才被发现。
 *
 * <p>调试工具会加入标签页，但物品本身只在创造模式可正常获得；在生存里使用生成器会被拒绝
 * （见 {@code StressGeneratorItem}），因此它不会成为破坏平衡的入口。
 */
public final class ModCreativeTab {
    public static final ResourceKey<CreativeModeTab> KEY =
            ResourceKey.create(Registries.CREATIVE_MODE_TAB, PortableStorage.id("main"));

    private ModCreativeTab() {
    }

    public static void register() {
        CreativeModeTab tab = FabricCreativeModeTab.builder()
                .title(Component.translatable("itemgroup.portablestorage.main"))
                .icon(() -> new ItemStack(ModItems.STORAGE_KEY))
                .displayItems((context, entries) -> {
                    entries.accept(ModItems.STORAGE_KEY);
                    entries.accept(ModItems.BOUND_BARREL);
                    entries.accept(ModItems.BOTTLED_EXPERIENCE);
                    entries.accept(ModItems.VIRTUAL_WATER);
                    entries.accept(ModItems.VIRTUAL_LAVA);
                    entries.accept(ModItems.VIRTUAL_MILK);
                    // 调试工具放在最后：平时用不到，但排查同步问题时会来找。
                    entries.accept(WarehouseDebugItems.STRESS_GENERATOR);
                    entries.accept(WarehouseDebugItems.WAREHOUSE_METER);
                    for (var test : com.portablestorage.testing.WarehouseTrial.values())
                        entries.accept(WarehouseDebugItems.trial(test));
                })
                .build();

        Registry.register(BuiltInRegistries.CREATIVE_MODE_TAB, KEY, tab);
        PortableStorage.LOGGER.info("Registered creative tab " + KEY.identifier());
    }
}