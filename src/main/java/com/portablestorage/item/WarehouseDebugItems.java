package com.portablestorage.item;

import java.util.function.Function;

import com.portablestorage.PortableStorage;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.Item;

/**
 * 调试物品的注册入口。
 *
 * <p>这些物品只在开发环境 / 创造模式标签页里出现，用来复现“大量、复杂、互不相同”的
 * 仓库数据，验证同步与渲染在极端情况下的表现。
 */
public final class WarehouseDebugItems {
    /** 右键：向仓库 / 背包批量注入随机物品（合法与非法数据都会生成）。 */
    public static final Item STRESS_GENERATOR = register("debug_stress_generator",
            StressGeneratorItem::new, new Item.Properties().stacksTo(1));

    /** 手持即可在屏幕上显示仓库/同步的实时统计，并在日志中周期性输出汇总。 */
    public static final Item WAREHOUSE_METER = register("debug_warehouse_meter",
            WarehouseMeterItem::new, new Item.Properties().stacksTo(1));

    private static final java.util.Map<com.portablestorage.testing.WarehouseTrial, Item> TRIALS =
            new java.util.EnumMap<>(com.portablestorage.testing.WarehouseTrial.class);

    static {
        for (var test : com.portablestorage.testing.WarehouseTrial.values()) {
            TRIALS.put(test, register("trial_" + test.id, properties -> new WarehouseTrialItem(properties, test),
                    new Item.Properties().stacksTo(1)));
        }
    }

    public static Item trial(com.portablestorage.testing.WarehouseTrial test) {
        return TRIALS.get(test);
    }

    private WarehouseDebugItems() {
    }

    private static <T extends Item> T register(String name, Function<Item.Properties, T> factory,
            Item.Properties properties) {
        ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, PortableStorage.id(name));
        T item = factory.apply(properties.setId(key));
        return Registry.register(BuiltInRegistries.ITEM, PortableStorage.id(name), item);
    }

    public static void register() {
        PortableStorage.LOGGER.info("Registering warehouse debug tools for " + PortableStorage.MOD_ID);
    }
}