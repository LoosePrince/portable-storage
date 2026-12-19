package com.portablestorage.test;

import com.portablestorage.PortableStorage;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.component.WarehouseEntry;
import com.portablestorage.network.C2SQuickToolSwapPayload;
import com.portablestorage.network.ModServerNetworking;
import com.portablestorage.storage.key.ToolWarehouseKey;
import com.portablestorage.upgrade.ToolUpgrade;
import java.util.List;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import com.portablestorage.engine.Stock;
import com.portablestorage.logic.WarehouseManager;
import com.portablestorage.storage.key.ItemWarehouseKey;
import com.portablestorage.storage.service.WarehouseService;
import com.portablestorage.block.entity.BoundBarrelItemStorage;
import com.portablestorage.storage.core.UnifiedWarehouseStorage;
import com.portablestorage.storage.key.FluidWarehouseKey;
import com.portablestorage.upgrade.BarrelUpgrade;
import java.util.UUID;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidConstants;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.transaction.Transaction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.material.Fluids;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

public class WarehouseGameTest {
    private static final UUID OWNER = UUID.fromString("3ff41fb7-56c8-4909-82eb-5f8a7a6fed5e");

    @GameTest
    public void legacyFluidRoundTrip(GameTestHelper helper) {
        var registry = helper.getLevel().registryAccess();
        var warehouse = new PlayerWarehouse(UUID.randomUUID(), ignored -> {});
        var water = new CompoundTag();
        water.putString("fluid", "minecraft:water");
        water.putLong("amount", 3 * FluidConstants.BUCKET);
        var fluids = new ListTag();
        fluids.add(water);
        var v1 = new CompoundTag();
        v1.put("fluids", fluids);
        warehouse.readNbt(v1, registry);
        var variant = FluidVariant.of(Fluids.WATER);
        if (warehouse.getFluidAmount(variant) != 3 * FluidConstants.BUCKET) {
            helper.fail("V1 water missing"); return;
        }
        var v2 = new CompoundTag();
        warehouse.writeNbt(v2, registry);
        if (v2.getInt("warehouse_schema_version").orElse(1) != 2 || !v2.contains("unified_storage")) {
            helper.fail("Missing V2 inventory"); return;
        }
        var reopened = new PlayerWarehouse(UUID.randomUUID(), ignored -> {});
        reopened.readNbt(v2, registry);
        if (reopened.getFluidAmount(variant) != 3 * FluidConstants.BUCKET) {
            helper.fail("Water lost on V2 reload"); return;
        }
        helper.succeed();
    }

    @GameTest
    public void storageRevisionAndIndexes(GameTestHelper helper) {
        var storage = new UnifiedWarehouseStorage(ignored -> {});
        var stone = new ItemWarehouseKey(new ItemStack(Items.STONE));
        var water = new FluidWarehouseKey(FluidVariant.of(Fluids.WATER));
        long revision = storage.getLastModified();
        storage.insert(stone, 10, false);
        storage.insert(water, 1000, false);
        if (storage.getLastModified() <= revision || storage.getSlotIndexSnapshot().size() != 2
                || storage.getTypeBucketsSnapshot().get("item").size() != 1
                || storage.getTypeBucketsSnapshot().get("fluid").size() != 1) {
            helper.fail("Stored types incorrectly indexed"); return;
        }
        storage.extract(stone, 5, false);
        if (storage.getAmount(stone) != 5) {helper.fail("Stone balance mismatch"); return;}
        helper.succeed();
    }

    private static PlayerWarehouse active(GameTestHelper helper) {
        var warehouse = WarehouseService.get(helper.getLevel().getServer(), UUID.randomUUID());
        warehouse.setType(PlayerWarehouse.WarehouseType.FULL);
        warehouse.setEnabled(true);
        return warehouse;
    }

    @GameTest
    public void partialBucketRollsBack(GameTestHelper helper) {
        var warehouse = active(helper);
        var water = FluidVariant.of(Fluids.WATER);
        var bucket = new ItemStack(com.portablestorage.item.ModItems.VIRTUAL_WATER);
        long original = com.portablestorage.config.ModConfig.waterInfiniteThreshold;
        try {
            com.portablestorage.config.ModConfig.waterInfiniteThreshold = -1;
            warehouse.insertFluidToUnified(water, Long.MAX_VALUE - 1, false);
            WarehouseManager.addItem(warehouse, bucket);
            if (bucket.getCount() != 1 || warehouse.getFluidAmount(water) != Long.MAX_VALUE - 1) {
                helper.fail("Partial fluid credit without a whole bucket"); return;
            }
            warehouse.extractFluidFromUnified(water, FluidConstants.BUCKET - 1, false);
            WarehouseManager.addItem(warehouse, bucket);
            if (!bucket.isEmpty() || warehouse.getFluidAmount(water) != Long.MAX_VALUE) {
                helper.fail("Whole bucket did not fill remaining capacity"); return;
            }
        } finally {
            com.portablestorage.config.ModConfig.waterInfiniteThreshold = original;
        }
        helper.succeed();
    }

    @GameTest
    public void sharedBarrelAndNestedTransfers(GameTestHelper helper) {
        var provider = active(helper);
        var consumer = active(helper);
        var barrel = new ItemStack(com.portablestorage.item.ModItems.BOUND_BARREL);
        var tag = new CompoundTag();
        tag.putString("owner", provider.getOwnerUuid().toString());
        barrel.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        consumer.setUpgrade(BarrelUpgrade.ID, barrel);
        if (!consumer.getSharedGroupWarehouses().equals(java.util.List.of(consumer, provider))) {
            helper.fail("Provider not visible to consumer"); return;
        }
        var sample = new ItemStack(Items.IRON_INGOT);
        sample.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        var resource = ItemVariant.of(sample);
        var storage = new BoundBarrelItemStorage(consumer, new SimpleContainer(sample, sample.copy()),
                helper.getLevel().getServer(), consumer.getOwnerUuid());
        provider.insertItemToUnified(sample, 7, false);
        try (var tx = Transaction.openOuter()) {
            if (storage.insert(resource, 5, tx) != 5) {helper.fail("Barrel insertion failed"); return;}
            try (var child = tx.openNested()) {
                if (storage.extract(resource, 8, child) != 8 || consumer.getStoredItemAmount(sample) != 0
                        || provider.getStoredItemAmount(sample) != 4) {
                    helper.fail("Barrel did not consume local balance first"); return;
                }
                child.commit();
            }
        }
        if (provider.getStoredItemAmount(sample) != 7 || consumer.getStoredItemAmount(sample) != 0) {
            helper.fail("Parent abort failed to restore shared balances"); return;
        }
        try (var tx = Transaction.openOuter()) {
            if (storage.insert(resource, 2, tx) != 2) {helper.fail("Barrel commit failed"); return;}
            tx.commit();
        }
        if (consumer.getStoredItemAmount(sample) != 2 || provider.getStoredItemAmount(sample) != 7) {
            helper.fail("Insert skipped the local warehouse"); return;
        }
        var views = storage.iterator();
        var view = views.next();
        if (view.getAmount() != 9 || views.hasNext()) {helper.fail("Incorrect whitelist aggregation"); return;}
        consumer.setExperience(4);
        provider.setExperience(17);
        if (consumer.spendSharedExperience(22) || consumer.getExperience() != 4 || provider.getExperience() != 17) {
            helper.fail("Insufficient XP caused a partial debit"); return;
        }
        if (!consumer.spendSharedExperience(11) || consumer.getExperience() != 0 || provider.getExperience() != 10) {
            helper.fail("Shared XP debit did not spend local XP first"); return;
        }
        provider.setForbidden(consumer.getOwnerUuid(), true);
        if (consumer.spendSharedExperience(1) || provider.getExperience() != 10) {
            helper.fail("Revoked XP still accessible"); return;
        }
        if (view.getAmount() != 2 || provider.getSharedGroupWarehouses().size() != 1) {
            helper.fail("Revoked view=" + view.getAmount() + " local=" + consumer.getStoredItemAmount(sample)
                    + " provider=" + provider.getStoredItemAmount(sample) + " group sizes="
                    + consumer.getSharedGroupWarehouses().size() + "/" + provider.getSharedGroupWarehouses().size()
                    + " bound=" + WarehouseService.data(helper.getLevel().getServer()).consumers(provider.getOwnerUuid()).size()); return;
        }
        try (var tx = Transaction.openOuter()) {
            if (view.extract(resource, 9, tx) != 2) {helper.fail("Revoked balance still accessible"); return;}
            tx.commit();
        }
        if (provider.getStoredItemAmount(sample) != 7) {helper.fail("Provider balance changed after revoke"); return;}
        helper.succeed();
    }

    private static void bind(PlayerWarehouse member, PlayerWarehouse provider) {
        var barrel = new ItemStack(com.portablestorage.item.ModItems.BOUND_BARREL);
        CustomData.update(DataComponents.CUSTOM_DATA, barrel, tag -> tag.putString("owner", provider.getOwnerUuid().toString()));
        member.setUpgrade(BarrelUpgrade.ID, barrel);
    }

    @GameTest
    public void sharedPeerRevocation(GameTestHelper helper) {
        var provider = active(helper);
        var member = active(helper);
        var peer = active(helper);
        bind(member, provider);
        bind(peer, provider);
        var sample = new ItemStack(Items.DIAMOND);
        CustomData.update(DataComponents.CUSTOM_DATA, sample, tag -> tag.putString("source", peer.getOwnerUuid().toString()));
        peer.insertItemToUnified(sample, 7, false);
        peer.setExperience(20);
        var storage = new BoundBarrelItemStorage(member, new SimpleContainer(sample), helper.getLevel().getServer(), member.getOwnerUuid());
        var view = storage.iterator().next();
        helper.assertTrue(view.getAmount() == 7 && provider.getSharedGroupWarehouses().size() == 3, "Missing shared peer");
        member.publishWindow(List.of(new WarehouseEntry(sample, 7)), 1, 0);
        peer.setForbidden(member.getOwnerUuid(), true);
        helper.assertTrue(member.getSortedEntries().isEmpty() && member.getRemoteTotalEntries() == 0, "Stale peer window");
        helper.assertTrue(view.getAmount() == 0 && !peer.getSharedGroupWarehouses().contains(member)
                && !member.spendSharedExperience(1) && peer.getExperience() == 20, "Peer block was not mutual");
        try (var tx = Transaction.openOuter()) {
            helper.assertTrue(view.extract(ItemVariant.of(sample), 7, tx) == 0, "Retained barrel view bypassed peer block");
            tx.commit();
        }
        peer.setForbidden(member.getOwnerUuid(), false);
        helper.assertTrue(view.getAmount() == 7 && provider.getSharedGroupWarehouses().contains(peer), "Unblock failed");
        var child = active(helper);
        bind(child, peer);
        helper.assertTrue(peer.isSharingConflict() && peer.getSharedGroupWarehouses().size() == 1
                && child.getSharedGroupWarehouses().size() == 1 && !provider.getSharedGroupWarehouses().contains(peer)
                && view.getAmount() == 0, "Chained member still visible upstream");
        child.setUpgrade(BarrelUpgrade.ID, ItemStack.EMPTY);
        helper.assertTrue(view.getAmount() == 7, "Removing chain did not restore access");
        peer.setEnabled(false);
        helper.assertTrue(view.getAmount() == 0 && peer.getStoredItemAmount(sample) == 7, "Disabled peer still shared or lost stock");
        helper.succeed();
    }

    private record TestContext(MinecraftServer server, ServerPlayer player) implements ServerPlayNetworking.Context {
        @Override public PacketSender responseSender() { throw new AssertionError("Unexpected packet response"); }
        void swap(int slot) { ModServerNetworking.handleQuickToolSwap(new C2SQuickToolSwapPayload(slot), this); }
    }

    @GameTest
    public void quickToolSwap(GameTestHelper helper) {
        var player = helper.makeMockServerPlayerInLevel();
        var context = new TestContext(helper.getLevel().getServer(), player);
        var warehouse = WarehouseService.get(player);
        warehouse.setType(PlayerWarehouse.WarehouseType.FULL);
        warehouse.setEnabled(true);
        var pick = new ItemStack(Items.IRON_PICKAXE);
        pick.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("矿镐"));
        pick.setDamageValue(37);
        var axe = new ItemStack(Items.DIAMOND_AXE);
        axe.setDamageValue(64);
        player.setItemInHand(InteractionHand.MAIN_HAND, pick.copy());
        context.swap(0);
        helper.assertTrue(ItemStack.matches(player.getMainHandItem(), pick) && warehouse.getToolSlotAmount(0) == 0, "Missing upgrade accepted");
        warehouse.setUpgrade(ToolUpgrade.ID, new ItemStack(Items.IRON_PICKAXE));
        context.swap(-1);
        context.swap(ToolWarehouseKey.SLOT_COUNT);
        helper.assertTrue(ItemStack.matches(player.getMainHandItem(), pick), "Invalid slot took the tool");
        context.swap(0);
        helper.assertTrue(player.getMainHandItem().isEmpty() && ItemStack.matches(warehouse.getToolSlotStack(0), pick), "Store failed");
        for (var rejected : List.of(new ItemStack(Items.STONE), axe.copyWithCount(2))) {
            player.setItemInHand(InteractionHand.MAIN_HAND, rejected.copy());
            context.swap(0);
            helper.assertTrue(ItemStack.matches(player.getMainHandItem(), rejected)
                    && ItemStack.matches(warehouse.getToolSlotStack(0), pick), "Invalid hand accepted");
        }
        player.setItemInHand(InteractionHand.MAIN_HAND, axe.copy());
        context.swap(0);
        helper.assertTrue(ItemStack.matches(player.getMainHandItem(), pick)
                && ItemStack.matches(warehouse.getToolSlotStack(0), axe), "Exchange changed tool components");
        player.getInventory().setItem(12, player.getMainHandItem());
        player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        context.swap(0);
        helper.assertTrue(ItemStack.matches(player.getMainHandItem(), axe) && warehouse.getToolSlotAmount(0) == 0
                && ItemStack.matches(player.getInventory().getItem(12), pick), "Empty hand withdrawal lost a tool");
        var error = new IllegalStateException("Simulated hand change failure");
        try {
            WarehouseService.transaction(player, warehouse, "test.rollback", tx -> {
                warehouse.setToolSlotStack(0, axe);
                tx.onRollback(() -> player.setItemInHand(InteractionHand.MAIN_HAND, axe.copy()));
                player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                throw error;
            });
        } catch (IllegalStateException expected) {
            if (expected != error) throw expected;
        }
        helper.assertTrue(ItemStack.matches(player.getMainHandItem(), axe) && warehouse.getToolSlotAmount(0) == 0, "Hand rollback failed");
        helper.succeed();
    }

    @GameTest
    public void shiftToolTransfer(GameTestHelper helper) {
        var player = helper.makeMockServerPlayerInLevel();
        var warehouse = WarehouseService.get(player);
        warehouse.setType(PlayerWarehouse.WarehouseType.FULL);
        warehouse.setEnabled(true);
        warehouse.setUpgrade(ToolUpgrade.ID, new ItemStack(Items.IRON_PICKAXE));
        var menu = new com.portablestorage.screen.ToolWarehouseScreenHandler(11, player.getInventory());
        var shovel = new ItemStack(Items.IRON_SHOVEL);
        shovel.setDamageValue(24);
        player.getInventory().setItem(9, shovel.copy());
        helper.assertTrue(ItemStack.matches(menu.quickMoveStack(player, 9), shovel)
                && player.getInventory().getItem(9).isEmpty() && ItemStack.matches(warehouse.getToolSlotStack(0), shovel), "Shift insert failed");
        for (int i = 0; i < 36; i++) player.getInventory().setItem(i, new ItemStack(Items.STONE, 64));
        helper.assertTrue(menu.quickMoveStack(player, 0).isEmpty() && ItemStack.matches(warehouse.getToolSlotStack(0), shovel),
                "Full inventory lost the shovel");
        player.getInventory().setItem(7, ItemStack.EMPTY);
        helper.assertTrue(ItemStack.matches(menu.quickMoveStack(player, 0), shovel)
                && ItemStack.matches(player.getInventory().getItem(7), shovel) && warehouse.getToolSlotAmount(0) == 0, "Shift withdrawal failed");
        helper.succeed();
    }

    @GameTest(maxTicks = 100)
    public void sharedCraftRefill(GameTestHelper helper) {
        var player = helper.makeMockServerPlayerInLevel();
        var warehouse = WarehouseService.get(player);
        warehouse.setType(PlayerWarehouse.WarehouseType.FULL);
        warehouse.setEnabled(true);
        warehouse.setCraftRefill(true);
        var provider = active(helper);
        bind(warehouse, provider);
        var template = new ItemStack(Items.COPPER_INGOT);
        refillWhenReady(helper, player, provider, template);
    }

    private void refillWhenReady(GameTestHelper helper, ServerPlayer player, PlayerWarehouse provider, ItemStack template) {
        if (!provider.prepareItem(template)) {
            helper.runAfterDelay(1, () -> refillWhenReady(helper, player, provider, template));
            return;
        }
        helper.assertTrue(provider.insertItemToUnified(template, 7, false) == 7, "Missing refill input");
        var context = new TestContext(helper.getLevel().getServer(), player);
        var menu = player.containerMenu;
        menu.getSlot(3).set(new ItemStack(Items.DIAMOND));
        ModServerNetworking.handleRefill(new com.portablestorage.network.RefillPayload(List.of(1, 2, 2, 3), template), context);
        helper.succeedWhen(() -> {
            helper.assertTrue(ItemStack.matches(menu.getSlot(1).getItem(), template.copyWithCount(4))
                    && ItemStack.matches(menu.getSlot(2).getItem(), template.copyWithCount(3))
                    && menu.getSlot(3).getItem().is(Items.DIAMOND) && provider.getStoredItemAmount(template) == 0,
                    "Shared refill did not distribute exactly seven items");
        });
    }

    @GameTest(maxTicks = 100)
    public void revokePendingRefill(GameTestHelper helper) {
        var player = helper.makeMockServerPlayerInLevel();
        var warehouse = WarehouseService.get(player);
        warehouse.setType(PlayerWarehouse.WarehouseType.FULL);
        warehouse.setEnabled(true);
        warehouse.setCraftRefill(true);
        var provider = active(helper);
        bind(warehouse, provider);
        var template = new ItemStack(Items.QUARTZ);
        var local = new ItemStack(Items.CLAY_BALL);
        for (var item : List.of(template, local)) {
            CustomData.update(DataComponents.CUSTOM_DATA, item, tag -> tag.putString("test", player.getUUID().toString()));
        }
        helper.assertTrue(warehouse.insertItemToUnified(local, 1, false) == 1
                && provider.insertItemToUnified(template, 7, false) == 7, "Missing cold refill input");
        warehouse.ledger().world().flush(true);
        var context = new TestContext(helper.getLevel().getServer(), player);
        var payload = new com.portablestorage.network.RefillPayload(List.of(1), template);
        var target = player.containerMenu.getSlot(1);
        helper.assertTrue(!warehouse.prepareItem(template), "Expected a cold local balance");
        ModServerNetworking.handleRefill(payload, context);
        provider.setForbidden(player.getUUID(), true);
        provider.setForbidden(player.getUUID(), false);
        helper.runAfterDelay(2, () -> helper.succeedWhen(() -> {
            helper.assertTrue(warehouse.prepareItem(template), "Waiting for the original cold read");
            helper.assertTrue(target.getItem().isEmpty() && provider.getStoredItemAmount(template) == 7,
                    "An old request ran after permissions changed");
            ModServerNetworking.handleRefill(payload, context);
            helper.assertTrue(ItemStack.matches(target.getItem(), template.copyWithCount(7))
                    && provider.getStoredItemAmount(template) == 0, "Fresh request failed after reauthorization");
        }));
    }

    private abstract static class Draw extends net.minecraft.world.item.BowItem {
        private Draw() { super(new net.minecraft.world.item.Item.Properties()); }
        static java.util.List<ItemStack> use(ItemStack weapon, ItemStack ammo, net.minecraft.server.level.ServerPlayer player) {
            return draw(weapon, ammo, player);
        }
    }

    @GameTest
    public void warehouseAmmoDraw(GameTestHelper helper) {
        var player = helper.makeMockServerPlayerInLevel();
        player.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
        var warehouse = WarehouseService.get(player);
        warehouse.setType(PlayerWarehouse.WarehouseType.FULL);
        warehouse.setEnabled(true);
        var arrow = new ItemStack(Items.TIPPED_ARROW);
        arrow.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal(player.getUUID().toString()));
        var rocket = new ItemStack(Items.FIREWORK_ROCKET);
        rocket.set(DataComponents.CUSTOM_NAME, arrow.getHoverName());
        awaitAmmo(helper, player, warehouse, arrow, rocket);
    }

    private void awaitAmmo(GameTestHelper helper, net.minecraft.server.level.ServerPlayer player,
                           PlayerWarehouse warehouse, ItemStack arrow, ItemStack rocket) {
        var normal = new ItemStack(Items.ARROW);
        normal.set(DataComponents.CUSTOM_NAME, arrow.getHoverName());
        if (!warehouse.prepareItem(arrow) || !warehouse.prepareItem(rocket) || !warehouse.prepareItem(normal)) {
            helper.runAfterDelay(1, () -> awaitAmmo(helper,player,warehouse,arrow,rocket));
            return;
        }
        warehouse.insertItemToUnified(arrow,1,false);
        warehouse.insertItemToUnified(rocket,1,false);
        var bow = new ItemStack(Items.BOW);
        var crossbow = new ItemStack(Items.CROSSBOW);
        var enchantments = helper.getLevel().registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT);
        crossbow.enchant(enchantments.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.MULTISHOT),1);
        warehouse.insertItemToUnified(normal,1,false);
        var infinite = new ItemStack(Items.BOW);
        infinite.enchant(enchantments.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.INFINITY),1);
        var free = normal.copy();
        com.portablestorage.logic.WarehouseAmmoBridge.remember(player,free);
        if (Draw.use(infinite, free, player).size()!=1 || warehouse.getStoredItemAmount(normal)!=1) {
            helper.fail("Infinity consumed the last normal arrow"); return;
        }
        var preview = arrow.copy();
        com.portablestorage.logic.WarehouseAmmoBridge.remember(player,preview);
        if (Draw.use(bow, arrow.copy(),player).size()!=1 || warehouse.getStoredItemAmount(arrow)!=1) {
            helper.fail("Inventory ammunition consumed the pending warehouse arrow"); return;
        }
        var drawn = Draw.use(bow,preview,player);
        if (drawn.size()!=1 || !ItemStack.isSameItemSameComponents(arrow,drawn.getFirst()) || warehouse.getStoredItemAmount(arrow)!=0) {
            helper.fail("Tipped arrow components or debit mismatch"); return;
        }
        var first = rocket.copy();
        var stale = rocket.copy();
        com.portablestorage.logic.WarehouseAmmoBridge.remember(player,first);
        com.portablestorage.logic.WarehouseAmmoBridge.remember(player,stale);
        if (Draw.use(crossbow,first,player).size()!=3 || warehouse.getStoredItemAmount(rocket)!=0
                || !Draw.use(crossbow,stale,player).isEmpty()) {
            helper.fail("Multishot did not consume exactly one rocket or stale draw succeeded"); return;
        }
        helper.succeed();
    }

    @GameTest(maxTicks = 120)
    public void autoEatUsesOneAllowedFood(GameTestHelper helper) {
        var warehouse = active(helper);
        var player = helper.makeMockServerPlayerInLevel();
        player.getFoodData().setFoodLevel(10);
        var upgrade = new ItemStack(Items.ENCHANTED_GOLDEN_APPLE);
        CustomData.update(DataComponents.CUSTOM_DATA, upgrade, tag -> tag.putInt("FeedThreshold", 14));
        warehouse.setUpgrade(com.portablestorage.upgrade.EnchantedGoldenAppleUpgrade.ID,upgrade);
        warehouse.setFoodFilters(java.util.List.of("minecraft:bread"),false);
        var bread = new ItemStack(Items.BREAD);
        var steak = new ItemStack(Items.COOKED_BEEF);
        awaitFood(helper, warehouse, player, bread, steak);
    }

    private void awaitFood(GameTestHelper helper, PlayerWarehouse warehouse, net.minecraft.server.level.ServerPlayer player,
                           ItemStack bread, ItemStack steak) {
        if (!warehouse.prepareItem(bread) || !warehouse.prepareItem(steak)) {
            helper.runAfterDelay(1, () -> awaitFood(helper, warehouse, player, bread, steak));
            return;
        }
        warehouse.insertItemToUnified(bread,2,false);
        warehouse.insertItemToUnified(steak,10,false);
        warehouse.ledger().world().flush(true);
        var upgrade = new com.portablestorage.upgrade.EnchantedGoldenAppleUpgrade();
        helper.succeedWhen(() -> {
            if (player.tickCount % 20 == 0) upgrade.serverTick(warehouse,player);
            helper.assertTrue(player.getFoodData().getFoodLevel() == 15, "Waiting for one bread");
            helper.assertTrue(warehouse.getStoredItemAmount(bread) == 1 && warehouse.getStoredItemAmount(steak) == 10,
                    "Food filter or consumption count mismatch");
        });
    }

    @GameTest
    public void experienceAndBottleConservation(GameTestHelper helper) {
        var warehouse = active(helper);
        var player = helper.makeMockServerPlayerInLevel();
        var inventory = player.getInventory();
        warehouse.setUpgrade(com.portablestorage.upgrade.ExperienceUpgrade.ID, new ItemStack(Items.EXPERIENCE_BOTTLE));
        warehouse.setExperience(25);
        warehouse.publishWindow(warehouse.derivedEntries(), 1, 0);
        inventory.setItem(0, new ItemStack(Items.GLASS_BOTTLE, 3));
        WarehouseManager.tryTransferToInventory(warehouse, 0, player);
        if (inventory.countItem(Items.EXPERIENCE_BOTTLE) != 2 || inventory.countItem(Items.GLASS_BOTTLE) != 1
                || warehouse.getExperience() != 3) {
            helper.fail("Expected two filled bottles, one empty bottle and 3 XP"); return;
        }
        WarehouseManager.tryTransferToInventory(warehouse, 0, player);
        if (inventory.countItem(Items.GLASS_BOTTLE) != 1 || warehouse.getExperience() != 3) {
            helper.fail("Insufficient XP consumed the final bottle"); return;
        }
        player.giveExperiencePoints(25);
        com.portablestorage.upgrade.ExperienceUpgrade.syncExperience(player,warehouse,1);
        if (warehouse.getExperience() != 21 || com.portablestorage.upgrade.ExperienceUpgrade.getTotalExperience(player) != 7) {
            helper.fail("Level maintenance failed to deposit excess experience"); return;
        }
        com.portablestorage.upgrade.ExperienceUpgrade.syncExperience(player,warehouse,3);
        if (warehouse.getExperience() != 1 || com.portablestorage.upgrade.ExperienceUpgrade.getTotalExperience(player) != 27) {
            helper.fail("Level maintenance failed to return experience"); return;
        }
        helper.succeed();
    }

    @GameTest
    public void searchCustomNameByPinyin(GameTestHelper helper) {
        var warehouse = active(helper);
        var sample = new ItemStack(Items.STONE);
        sample.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("红石仓库"));
        awaitPinyinSearch(helper, warehouse, sample);
    }

    private void awaitPinyinSearch(GameTestHelper helper, PlayerWarehouse warehouse, ItemStack sample) {
        if (!warehouse.prepareItem(sample)) {
            helper.runAfterDelay(1, () -> awaitPinyinSearch(helper, warehouse, sample));
            return;
        }
        if (warehouse.insertItemToUnified(sample, 7, false) != 7) {
            helper.fail("Could not store renamed item"); return;
        }
        var world = warehouse.ledger().world();
        world.flush(true);
        UUID owner = warehouse.getOwnerUuid();
        var query = new com.portablestorage.engine.WarehouseViews.Query(owner, java.util.List.of(owner),
                java.util.Set.of(), 0, false, "hongshicangku", false, false, 0, 54, java.util.List.of(), java.util.List.of());
        var page = world.engine().query(query, (result, snapshot) -> result).orTimeout(5, java.util.concurrent.TimeUnit.SECONDS).join();
        if (page.total() != 1 || page.lines().getFirst().balance().amount() != 7) {
            helper.fail("Pinyin search did not match the renamed stack"); return;
        }
        helper.succeed();
    }

    @GameTest
    public void persistAndExtract(GameTestHelper helper) {
        var server = helper.getLevel().getServer();
        boolean reopening = WarehouseService.data(server).getWarehouse(OWNER) != null;
        if (System.getProperty("warehouse.test.reopen") != null && reopening != Boolean.getBoolean("warehouse.test.reopen")) {
            helper.fail("Unexpected warehouse presence on packaged server boot"); return;
        }
        var warehouse = WarehouseService.get(server, OWNER);
        var sample = new ItemStack(Items.GOLD_INGOT);
        if (reopening) {
            if (warehouse.ledger().total() != 13 || warehouse.ledger().size() != 1) {
                helper.fail("Unexpected persisted inventory totals"); return;
            }
            if (!WarehouseManager.takeMatching(warehouse, sample, 3, true).isEmpty()) {
                helper.fail("Cold extraction returned items before balance was loaded"); return;
            }
            awaitBalance(helper, warehouse, sample);
            return;
        }
        var stack = sample.copyWithCount(16);
        warehouse.setEnabled(false);
        WarehouseManager.addItem(warehouse, stack);
        if (stack.getCount() != 16) {helper.fail("Disabled warehouse consumed items"); return;}
        warehouse.setType(PlayerWarehouse.WarehouseType.FULL);
        warehouse.setEnabled(true);
        WarehouseManager.addItem(warehouse, stack);
        if (!stack.isEmpty()) {helper.fail("Active warehouse did not consume 16 ingots"); return;}
        var taken = WarehouseManager.takeMatching(warehouse, sample, 3, true);
        if (taken.getCount() != 3) {helper.fail("Incorrect initial extraction"); return;}
        verify(helper, warehouse, sample);
    }

    private void awaitBalance(GameTestHelper helper, PlayerWarehouse warehouse, ItemStack sample) {
        long amount = warehouse.getStoredItemAmount(sample);
        if (amount == 0) {
            helper.runAfterDelay(1, () -> awaitBalance(helper, warehouse, sample));
            return;
        }
        if (amount != 13) {helper.fail("Incorrect reloaded balance: " + amount); return;}
        var taken = WarehouseManager.takeMatching(warehouse, sample, 3, true);
        if (taken.getCount() != 3 || warehouse.getStoredItemAmount(sample) != 10) {
            helper.fail("Incorrect extraction after restart"); return;
        }
        WarehouseManager.addItem(warehouse, taken);
        if (!taken.isEmpty()) {helper.fail("Reinsert failed"); return;}
        PortableStorage.LOGGER.info("GameTest reloaded 13 gold ingots, extracted 3 and returned 3");
        verify(helper, warehouse, sample);
    }

    private void verify(GameTestHelper helper, PlayerWarehouse warehouse, ItemStack sample) {
        if (warehouse.getStoredItemAmount(sample) != 13) {helper.fail("Expected 13 ingots"); return;}
        var world = warehouse.ledger().world();
        world.flush(true);
        var variant = world.codec().encode(new ItemWarehouseKey(sample));
        long amount = world.engine().read(view -> view.balance(new Stock.Key(OWNER, view.resolve(variant))).amount()).join();
        if (amount != 13) {helper.fail("Durable balance differs from game state"); return;}
        helper.succeed();
    }
}
