package com.portablestorage.logic;

import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.WarehouseStore;
import com.portablestorage.storage.key.ItemWarehouseKey;
import com.portablestorage.storage.world.WorldInventory;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;

/** One menu request. The lookup never holds a transaction or accesses a game registry off thread. */
public final class RecipeStock {
    private record Row(Key key, Variant variant, Balance balance, long sequence) {}
    private final List<PlayerWarehouse> members;
    private final WorldInventory world;
    private final List<ItemWarehouseKey> returned;
    private final List<List<String>> choices;
    private final Map<UUID,List<ItemWarehouseKey>> selected = new LinkedHashMap<>();
    private CompletableFuture<List<Row>> loading;
    private boolean loaded;

    // Candidate enumeration must include custom ingredient item types; display() is not
    // an exhaustive matching API. Keep this compatibility call until an equivalent exists.
    @SuppressWarnings("deprecation")
    public RecipeStock(PlayerWarehouse warehouse, List<Ingredient> ingredients, Collection<ItemStack> grid) {
        members = warehouse.getSharedGroupWarehouses();
        world = warehouse.ledger().world();
        returned = grid.stream().filter(stack -> !stack.isEmpty()).map(ItemWarehouseKey::new).toList();
        choices = ingredients.stream().filter(Objects::nonNull).distinct().map(ingredient -> ingredient.items()
                .map(holder -> BuiltInRegistries.ITEM.getKey(holder.value()).toString()).distinct().toList()).toList();
    }

    private static List<Row> lookup(WarehouseStore.Snapshot view, List<UUID> owners, List<List<String>> choices) {
        var result = new LinkedHashMap<Key,Row>();
        for (UUID owner : owners) {
            for (var types : choices) {
                // The grid can consume at most nine distinct stacks for any one ingredient.
                var matches = new PriorityQueue<WarehouseStore.Entry>(Comparator.comparingLong(e -> e.balance().ordinal()));
                for (String type : types) {
                    for (var e : view.candidates(owner,type,false,true,0,9)) {
                        matches.offer(e);
                        if (matches.size() > 9) matches.remove();
                    }
                }
                var ordered = new ArrayList<>(matches);
                ordered.sort(Comparator.comparingLong((WarehouseStore.Entry e) -> e.balance().ordinal()).reversed());
                for (var entry : ordered) result.computeIfAbsent(entry.key(), k ->
                        new Row(k,view.variant(k.id()),entry.balance(),view.sequence()));
            }
        }
        return List.copyOf(result.values());
    }

    public boolean prepare() {
        boolean ready = true;
        for (var member : members) for (var key : returned) ready &= member.ledger().prepare(key);
        if (loaded) return ready;
        if (loading == null) {
            var ids = members.stream().map(PlayerWarehouse::getOwnerUuid).toList();
            var types = choices;
            try { loading = world.engine().read(view -> lookup(view,ids,types)); }
            catch (RejectedExecutionException busy) { return false; }
        }
        if (!loading.isDone()) return false;
        try {
            for (var row : loading.getNow(List.of())) {
                var key = world.codec().decode(row.variant);
                world.warm(row.key,key,new WorldInventory.Loaded(row.variant,row.balance),row.sequence);
                selected.computeIfAbsent(row.key.owner(),ignored -> new ArrayList<>()).add(key);
            }
        } catch (RuntimeException invalid) {
            world.fail(invalid);
            return false;
        }
        loading = null;
        loaded = true;
        return ready;
    }

    public ItemStack take(Ingredient ingredient) {
        for (var member : members) {
            for (var key : returned) {
                var stack = key.toStack();
                if (ingredient.test(stack) && member.extractItemFromUnified(stack,1,false) == 1) return stack;
            }
            for (var key : selected.getOrDefault(member.getOwnerUuid(),List.of())) {
                var stack = key.toStack();
                if (ingredient.test(stack) && member.extractItemFromUnified(stack,1,false) == 1) return stack;
            }
        }
        return ItemStack.EMPTY;
    }
}
