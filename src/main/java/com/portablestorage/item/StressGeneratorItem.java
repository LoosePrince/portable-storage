package com.portablestorage.item;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import com.portablestorage.PortableStorage;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.storage.service.WarehouseService;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.Level;

/**
 * 压力测试用的物品生成器。
 *
 * <h2>为什么需要它</h2>
 * 仓库同步的正确性问题几乎只在“大量、互不相同、NBT 极大”的数据下才会暴露：
 * 分页边界、单包上限、增量日志淘汰、组件组合爆炸。手动往箱子塞几百个物品无法复现，
 * 所以这里提供一个可调参数的生成器。
 *
 * <h2>用法</h2>
 * <ul>
 *   <li>右键：按当前档位生成一批物品到背包（放不下就掉落）。</li>
 *   <li>潜行 + 右键：直接写入仓库（绕过背包容量，用来制造极端数据）。</li>
 *   <li>看向天空（抬头超过 45°）右键：切换档位（见 {@link Mode}），不发物品。</li>
 * </ul>
 *
 * <p><b>故意生成“不合法”数据</b>：超过 {@code maxItemNbtSize} 的超长 NBT、
 * 奇怪的堆叠数、空名称等，都是为了让后续的“按 ID 排序 / 分页 / 序列化”路径
 * 遇到它们时不要崩。这类数据本不该出现在正常存档里，所以只在创造模式调试时生成。
 */
public class StressGeneratorItem extends Item {
    /**
     * 生成档位。
     *
     * <p>前四档是“少量极端数据”，用来快速验证单条上限与排序；
     * 后两档是“海量不同物品”，用来压分页与增量整体吞吐 —— 它们量大到无法装进背包，
     * 因此<b>只允许直接写入仓库</b>（见 {@link #warehouseOnly()}）。
     */
    public enum Mode {
        /** 32 个普通物品，少量 NBT。 */
        SMALL("small", 32, 0, 0, false),
        /** 128 个，部分带中等 NBT。 */
        MEDIUM("medium", 128, 8, 512, false),
        /** 512 个，大量中等 NBT。 */
        LARGE("large", 512, 32, 2048, false),
        /** 256 个，其中一半带超大 NBT（5~40 KB），用来撞单包与单条上限。 */
        EXTREME("extreme", 256, 128, 40 * 1024, false),
        /** 1 万种互不相同的物品，数量随机；仅写仓库。 */
        VARIANTS_10K("variants_10k", 10_000, 0, 0, true),
        /** 100 万种互不相同的物品，数量随机；仅写仓库。 */
        VARIANTS_1M("variants_1m", 1_000_000, 0, 0, true);

        private final String id;
        private final int count;
        private final int bigNbtCount;
        private final int maxNbtBytes;
        private final boolean warehouseOnly;

        Mode(String id, int count, int bigNbtCount, int maxNbtBytes, boolean warehouseOnly) {
            this.id = id;
            this.count = count;
            this.bigNbtCount = bigNbtCount;
            this.maxNbtBytes = maxNbtBytes;
            this.warehouseOnly = warehouseOnly;
        }

        /** 档位标识，用于日志与物品 NBT。 */
        public String id() {
            return id;
        }

        /** 该档位生成的条目数。 */
        public int count() {
            return count;
        }

        /** 是否只能直接写入仓库（数量太大，背包/掉落物无法承载）。 */
        public boolean warehouseOnly() {
            return warehouseOnly;
        }
    }

    /** 候选项池：优先用原版物品，再按需追加当前注册表里的物品，保证“互不相同”。 */
    private static final String[] LORE_WORDS = {
            "stress", "warehouse", "sync", "debug", "payload", "diff", "vanilla", "portable"
    };

    public StressGeneratorItem(Properties properties) {
        super(properties);
    }

    @Override
    public InteractionResult use(Level level, Player player, InteractionHand hand) {
        ItemStack self = player.getItemInHand(hand);
        if (level.isClientSide()) {
            return InteractionResult.SUCCESS;
        }
        if (!(player instanceof ServerPlayer serverPlayer)) {
            return InteractionResult.PASS;
        }
        if (!player.getAbilities().instabuild) {
            // 只允许创造模式使用：它会生成无法正常获得的数据。
            serverPlayer.sendSystemMessage(Component.translatable("item.portablestorage.debug.stress.creative_only")
                    .withStyle(ChatFormatting.RED));
            return InteractionResult.FAIL;
        }

        // 抬头超过 45° 视为“切换档位”，而不是生成：这样不占用潜行键（留给“直接入库”）。
        if (player.getXRot() < -45.0f) {
            cycleMode(self, player);
            return InteractionResult.SUCCESS;
        }

        Mode mode = readMode(self);

        // 海量档位走“分批写入任务”：单 tick 写完 100 万条会卡住服务器数秒并可能踢出玩家。
        if (mode.warehouseOnly()) {
            return startBatchWrite(serverPlayer, mode);
        }

        boolean straightToWarehouse = player.isShiftKeyDown();
        long seed = level.getRandom().nextLong();
        int added = straightToWarehouse
                ? storeIntoWarehouse(serverPlayer, mode, seed)
                : giveToInventory(serverPlayer, mode, seed);

        serverPlayer.sendSystemMessage(Component.translatable(
                straightToWarehouse
                        ? "item.portablestorage.debug.stress.stored"
                        : "item.portablestorage.debug.stress.given",
                mode.id(), added)
                .withStyle(ChatFormatting.GOLD));
        PortableStorage.LOGGER.info(
                "[debug] stress generator mode={} target={} stacks={} seed={}",
                mode.id(), straightToWarehouse ? "warehouse" : "inventory", added, seed);
        return InteractionResult.SUCCESS;
    }

    /**
     * 启动海量档位的分批写入。
     *
     * <p>再次点击同一档位时视为“取消”：百万级任务跑起来后必须能停下来，
     * 否则玩家只能等它跑完或者退出游戏。
     */
    private static InteractionResult startBatchWrite(ServerPlayer player, Mode mode) {
        if (com.portablestorage.storage.sync.StressWriteTask.isRunning(player.getUUID())) {
            // 取消由任务自己负责“提交已写入的部分”并提示玩家，这里不要重复提示。
            com.portablestorage.storage.sync.StressWriteTask.cancel(player.level().getServer(), player.getUUID());
            return InteractionResult.SUCCESS;
        }

        long seed = player.level().getRandom().nextLong();
        if (!com.portablestorage.storage.sync.StressWriteTask.start(player, mode, seed)) {
            player.sendSystemMessage(Component.translatable("item.portablestorage.debug.stress.busy")
                    .withStyle(ChatFormatting.RED));
            return InteractionResult.FAIL;
        }
        player.sendSystemMessage(Component.translatable("item.portablestorage.debug.stress.started",
                mode.id(), mode.count()).withStyle(ChatFormatting.GOLD));
        player.sendSystemMessage(Component.translatable("item.portablestorage.debug.stress.cancel_hint")
                .withStyle(ChatFormatting.DARK_GRAY));
        return InteractionResult.SUCCESS;
    }

    // ========== 档位切换 ==========

    private static Mode readMode(ItemStack stack) {
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        if (data == null) {
            return Mode.MEDIUM;
        }
        String id = data.copyTag().getString("mode").orElse(Mode.MEDIUM.id);
        for (Mode mode : Mode.values()) {
            if (mode.id().equals(id)) {
                return mode;
            }
        }
        return Mode.MEDIUM;
    }

    /**
     * 切换档位并写回物品的自定义数据。
     *
     * <p>档位存在物品自身而不是静态字段里：多人同时调试时互不干扰，也随物品一起被复制/存档。
     */
    public static Mode cycleMode(ItemStack stack, Player player) {
        Mode next = Mode.values()[(readMode(stack).ordinal() + 1) % Mode.values().length];
        CompoundTag tag = new CompoundTag();
        tag.putString("mode", next.id);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        if (player instanceof ServerPlayer serverPlayer) {
            serverPlayer.sendSystemMessage(Component.translatable("item.portablestorage.debug.stress.mode", next.id)
                    .withStyle(ChatFormatting.YELLOW));
        }
        return next;
    }

    // ========== 生成 ==========

    /**
     * 生成一批物品（仅用于能装进背包的小档位）。
     *
     * <p>海量档位不要用这个方法：100 万个 {@code ItemStack} 一次性堆在内存里既慢又吃内存，
     * 请用 {@link #forEachGenerated} 流式写入。
     */
    public static List<ItemStack> generate(Mode mode, long seed) {
        List<ItemStack> out = new ArrayList<>(Math.min(mode.count(), 4096));
        forEachGenerated(mode, seed, out::add);
        return out;
    }

    /** 流式生成：每生成一个物品就交给 {@code sink}，不保留整批列表。 */
    public static void forEachGenerated(Mode mode, long seed, java.util.function.Consumer<ItemStack> sink) {
        java.util.Iterator<ItemStack> it = stream(mode, seed);
        while (it.hasNext()) {
            sink.accept(it.next());
        }
    }

    /**
     * 惰性生成器：每次 {@link java.util.Iterator#next()} 产出一个物品。
     *
     * <p>海量档位必须用这个而不是 {@link #forEachGenerated}：
     * 分批任务每 tick 只取自己那一份，内存占用与总量无关。
     * 生成状态（{@link Random} 与序号）保存在迭代器内部，不需要重放已生成的部分。
     */
    public static java.util.Iterator<ItemStack> stream(Mode mode, long seed) {
        List<Item> pool = itemPool();
        int largeStart = mode.count() - Math.min(mode.bigNbtCount, mode.count());
        return new java.util.Iterator<>() {
            private final Random random = new Random(seed);
            private int index;

            @Override
            public boolean hasNext() {
                return index < mode.count();
            }

            @Override
            public ItemStack next() {
                Item item = pool.get(random.nextInt(pool.size()));
                // 数量随机但不超过该物品自身的堆叠上限。
                ItemStack stack = new ItemStack(item, 1 + random.nextInt(stackLimit(item)));
                // 生成顺序里后一批才带大 NBT：这样同一档位既能测“普通物品多”，也能测“单条巨大”。
                if (index >= largeStart) {
                    applyLargeNbt(stack, random, mode.maxNbtBytes);
                } else {
                    applySmallVariation(stack, random, index);
                }
                index++;
                return stack;
            }
        };
    }

    private static List<Item> itemPool() {
        List<Item> pool = new ArrayList<>();
        // 原版常用物品：几乎每种组件组合都能被区分，适合制造“大量互不相同”的条目。
        pool.add(Items.STONE);
        pool.add(Items.DIRT);
        pool.add(Items.OAK_LOG);
        pool.add(Items.DIAMOND_SWORD);
        pool.add(Items.DIAMOND_PICKAXE);
        pool.add(Items.IRON_INGOT);
        pool.add(Items.GOLDEN_APPLE);
        pool.add(Items.POTION);
        pool.add(Items.FILLED_MAP);
        pool.add(Items.WRITTEN_BOOK);
        pool.add(Items.ENCHANTED_BOOK);
        pool.add(Items.SHULKER_BOX);
        pool.add(Items.PLAYER_HEAD);
        pool.add(Items.NETHERITE_HELMET);
        pool.add(Items.ELYTRA);
        pool.add(Items.FIREWORK_ROCKET);
        return pool;
    }

    private static int stackLimit(Item item) {
        ItemStack probe = new ItemStack(item);
        Integer limit = probe.get(DataComponents.MAX_STACK_SIZE);
        return limit == null ? 64 : Math.max(1, limit);
    }

    /**
     * 小变化：名称 + 少量自定义数据，产生“同物品、不同组件”的天然区分。
     *
     * <p>{@code variant} 是生成序号（不是随机数）：它保证同一档位内的每个条目都拥有唯一的
     * 组件组合，从而真正产生 {@code count} 个不同的仓库 key。若用随机数，128 个物品在
     * 1e9 的空间里就已经有可观测的碰撞，百万级会退化成“大量重复条目”。
     */
    private static void applySmallVariation(ItemStack stack, Random random, int variant) {
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(
                "Debug " + stack.getItem().toString() + " #" + variant)
                .withStyle(ChatFormatting.AQUA));
        CompoundTag tag = new CompoundTag();
        tag.putInt("debugVariant", variant);
        tag.putInt("debugSalt", random.nextInt());
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
    }

    /**
     * 大 NBT：写入接近上限的自定义数据。
     *
     * <p>故意包含 <b>非 ASCII</b> 文本：网络 NBT 用 UTF-8，中文每字符 3 字节，
     * 而尺寸估算按每字符 2 字节 —— 这里正是用来验证“估算偏低时页预算是否仍然安全”。
     */
    private static void applyLargeNbt(ItemStack stack, Random random, int maxBytes) {
        int target = 1024 + random.nextInt(Math.max(1, maxBytes));
        CompoundTag tag = new CompoundTag();

        // 长字符串：大约每字符 2 字节（UTF-16 内存估算）与 3 字节（UTF-8 网络）的差异来源。
        String payload = "仓库压力测试-".repeat(target / 24);
        tag.putString("payload", payload);

        // 长列表：大量小字段，验证“结构开销被高估”的那一侧。
        ListTag lines = new ListTag();
        for (int i = 0; i < 64; i++) {
            lines.add(StringTag.valueOf("line-" + i + "-" + random.nextInt()));
        }
        tag.put("lines", lines);

        List<Component> lore = new ArrayList<>();
        lore.add(Component.literal("NBT payload ≈ " + target + " bytes"));
        for (int i = 0; i < 4; i++) {
            lore.add(Component.literal(LORE_WORDS[random.nextInt(LORE_WORDS.length)] + " " + random.nextInt()));
        }
        stack.set(DataComponents.LORE, new ItemLore(lore));
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
    }


    // ========== 投递 ==========

    /**
     * 投递到背包。只适用于小档位（数量 < 4096）。
     */
    private static int giveToInventory(ServerPlayer player, Mode mode, long seed) {
        int[] added = {0};
        forEachGenerated(mode, seed, stack -> {
            if (!player.getInventory().add(stack)) {
                // 背包满了必须掉落，否则物品凭空消失 —— 这在调试时会造成误导。
                player.drop(stack, false, net.minecraft.util.Prediction.PREDICTED);
            }
            added[0]++;
        });
        return added[0];
    }

    /**
     * 直接写入仓库。
     *
     * <h2>为什么不能复用 {@code WarehouseManager.addItem}</h2>
     * 那条路径是为“玩家在游戏里一件件存”设计的：每件物品都要过 NBT 大小检查、
     * 种类上限检查、写入管线规则，并且写入都会触发一次缓存失效与脏通知。
     * 百万级数据下这是 100 万次重复检查 + 100 万次通知，必然把主线程卡死。
     *
     * <h2>实际做法</h2>
     * 直接写权威数据表（{@code insertItemToUnified}），绕开“玩家操作”的规则：
     * <ul>
     *   <li>不检查 {@code maxItemNbtSize} / 种类上限 —— 本工具的目的就是制造超限数据；</li>
     *   <li>整批包在 {@code batchChanges} 里，只在结束时失效一次缓存、推进一次版本号；</li>
     *   <li>外层 {@code transaction} 提供回滚：中途异常不会留下半份数据。</li>
     * </ul>
     *
     * @return 实际写入的条目数
     */
    private static int storeIntoWarehouse(ServerPlayer player, Mode mode, long seed) {
        PlayerWarehouse warehouse = WarehouseService.get(player);
        if (warehouse == null) {
            return 0;
        }
        int[] written = {0};
        long startedAt = System.nanoTime();
        WarehouseService.transaction(player, warehouse, "debug_stress_generator", tx -> {
            warehouse.batchChanges(() -> forEachGenerated(mode, seed, stack -> {
                // copy 不需要：这里直接构造 key 并入库，原栈随后即被丢弃。
                warehouse.insertItemToUnified(stack, stack.getCount(), false);
                written[0]++;
            }));
            tx.commit();
            return null;
        });
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
        PortableStorage.LOGGER.info("[debug] generated and stored {} entries in {} ms (mode={}, seed={})",
                written[0], elapsedMs, mode.id(), seed);
        return written[0];
    }
}