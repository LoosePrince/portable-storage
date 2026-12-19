package com.portablestorage.storage.sync;

import com.portablestorage.PortableStorage;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.component.WarehouseEntry;
import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.WarehouseStore;
import com.portablestorage.engine.WarehouseViews.*;
import com.portablestorage.storage.key.ItemWarehouseKey;
import com.portablestorage.storage.world.WorldInventory;
import com.portablestorage.util.WarehouseConstants;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;

/** Query on immutable engine values. All interaction with registries and menus stays on the server thread. */
final class WindowQuery {
    private static final Map<UUID,WindowQuery> active = new HashMap<>();
    private final ServerPlayer player;
    private final PlayerWarehouse warehouse;
    private final WorldInventory world;
    private final Object menu;
    private final Query query;
    private final long minimum;
    private boolean force,refresh;
    private record Result(Page page, Map<Key,Balance> balances) {}

    private java.util.concurrent.CompletableFuture<Result> running;
    static void forget(UUID viewer) {
        var task = active.remove(viewer);
        if (task != null && task.running != null) task.running.cancel(false);
    }
    static void reset() { List.copyOf(active.keySet()).forEach(WindowQuery::forget); }
    static void request(ServerPlayer player, PlayerWarehouse warehouse, boolean force) {
        var previous = active.get(player.getUUID());
        if (previous != null) {
            if (previous.player == player && previous.warehouse == warehouse && previous.matches()) {
                previous.force |= force;
                previous.refresh |= !force || previous.minimum < previous.world.submitted();
                return;
            }
            forget(player.getUUID());
        }
        var task = new WindowQuery(player,warehouse,force);
        active.put(player.getUUID(),task);
        task.start();
    }
    private WindowQuery(ServerPlayer player,PlayerWarehouse warehouse,boolean force) {
        this.player=player;
        this.warehouse=warehouse;
        this.force=force;
        this.menu=player.containerMenu;
        world=warehouse.ledger().world();
        minimum=world.submitted();
        var extras=new ArrayList<Variant>();
        var amounts=new ArrayList<Balance>();
        for(var entry:warehouse.derivedEntries()) {
            var item=world.codec().encode((ItemWarehouseKey)entry.getWarehouseKey());
            extras.add(new Variant(Kind.FLUID,item.item(),item.name(),item.lore(),item.payload(),item.dataVersion(),false));
            amounts.add(new Balance(entry.getCount(),entry.getLastUpdated(),Integer.toUnsignedLong(entry.getSortOrdinal())));
        }
        query=new Query(player.getUUID(),members(),pins(),warehouse.getSortMode(),warehouse.isAscending(),
                warehouse.getSearchText(),warehouse.isSmartCollapse(),warehouse.isFrozen(),warehouse.visibleWindowStart(),
                warehouse.visibleWindowSize(),List.copyOf(extras),List.copyOf(amounts));
    }
    private List<UUID> members() {
        return warehouse.getSharedGroupWarehouses().stream().map(PlayerWarehouse::getOwnerUuid).sorted().toList();
    }
    private Set<String> pins() {
        Set<String> ids=new HashSet<>();
        for(var member:warehouse.getSharedGroupWarehouses()) for(var id:member.getPinnedItemIds()) ids.add(id.toString());
        return Set.copyOf(ids);
    }
    private boolean matches() {
        return menu==player.containerMenu && query.mode()==warehouse.getSortMode() && query.ascending()==warehouse.isAscending()
                && query.search().equals(warehouse.getSearchText()) && query.collapse()==warehouse.isSmartCollapse()
                && query.frozen()==warehouse.isFrozen() && query.offset()==warehouse.visibleWindowStart()
                && query.limit()==warehouse.visibleWindowSize() && query.members().equals(members()) && query.pinned().equals(pins());
    }
    private void start() {
        try {
            running = world.engine().query(query,(page,view)->hydrate(query,page,view));
            running.whenComplete((result,failure)->world.dispatch(()->finish(result,failure)));
        } catch (RejectedExecutionException busy) {
            active.remove(query.viewer(),this);
            WarehouseWindowService.requestWindow(query.viewer());
        }
    }
    private static Result hydrate(Query request, Page page, WarehouseStore.Snapshot view) {
        var amounts=new HashMap<Key,Balance>();
        for(var line:page.lines()) {
            if(line.collapsed() || line.variant().kind()!=Kind.ITEM)continue;
            for(UUID owner:request.members()) {
                var key=new Key(owner,line.id());
                amounts.put(key,view.balance(key));
            }
        }
        return new Result(page,amounts);
    }
    private void finish(Result result,Throwable failure) {
        if(!active.remove(query.viewer(),this) || player.hasDisconnected())return;
        try {
            if(failure!=null) {
                WarehouseSyncStats.recordError();
                PortableStorage.LOGGER.error("Failed warehouse query for {}",query.viewer(),failure);
                return;
            }
            Page page=result.page;
            if(page.sequence()<minimum || !matches()) { refresh=true;return; }
            int last=Math.max(0,(int)(((long)page.total()+8)/9)*9-query.limit());
            if(query.offset()>last) {
                warehouse.publishWindow(List.of(),page.total(),last);
                refresh=true;
                return;
            }
            List<WarehouseEntry> entries=new ArrayList<>(page.lines().size());
            for(Line line:page.lines()) {
                var item=world.codec().decode(line.variant());
                if(line.collapsed()) {
                    var stack=new ItemStack(item.item());
                    stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE,true);
                    var tag=new CompoundTag();
                    tag.putBoolean(WarehouseConstants.SMART_COLLAPSE_TAG,true);
                    stack.set(DataComponents.CUSTOM_DATA,CustomData.of(tag));
                    item=new ItemWarehouseKey(stack);
                } else if(line.variant().kind()==Kind.ITEM) {
                    for(UUID owner:query.members()) {
                        var key=new Key(owner,line.id());
                        world.warm(key,item,new WorldInventory.Loaded(line.variant(),result.balances.get(key)),page.sequence());
                    }
                }
                var entry=new WarehouseEntry(item,line.balance().amount());
                entry.setLastUpdated(line.balance().touched());
                entry.setSortOrdinal((int)line.balance().ordinal());
                entry.setPinned(line.pinned());
                entries.add(entry);
            }
            WarehouseWindowService.publish(player,warehouse,entries,page.total(),query.offset(),force);
        } catch(RuntimeException error) {
            WarehouseSyncStats.recordError();
            PortableStorage.LOGGER.error("Cannot publish warehouse window for {}",query.viewer(),error);
        } finally {
            if(refresh) WarehouseWindowService.requestWindow(query.viewer());
        }
    }
}
