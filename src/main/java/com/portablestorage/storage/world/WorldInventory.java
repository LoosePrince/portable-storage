package com.portablestorage.storage.world;

import com.portablestorage.PortableStorage;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.component.WarehouseEntry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import java.math.BigInteger;
import com.portablestorage.engine.*;
import com.portablestorage.engine.Stock.*;
import com.portablestorage.storage.key.ItemWarehouseKey;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;

/** One game-thread overlay per server. Never interpret a cold balance as an empty slot for writes. */
public final class WorldInventory {
    public record Loaded(Variant variant, Balance balance) {}
    private record Cached(ItemWarehouseKey key, Loaded row, long weight) {}
    private record Ack(long seq,List<Key> keys,Set<UUID> reset) {}
    private static final long HOT_BYTES=12L<<20;
    private static final int MASK=(1<<24)-1;
    private final BitSet present=new BitSet();
    private boolean initialized;
    private final LinkedHashMap<Key,Cached> hot=new LinkedHashMap<>(256,.75f,true);
    private record Identity(UUID owner,ItemWarehouseKey item) {}
    // A dictionary id is shared across owners, but a balance never is.
    private static final class Resident {
        final Variant variant;
        int references;
        Resident(Variant variant) { this.variant = variant; }
    }
    private final Map<Long,Resident> resident = new HashMap<>();
    private final Map<Identity,Key> keys=new HashMap<>();
    private final LinkedHashMap<Key,Long> recent=new LinkedHashMap<>();
    private long floor;
    private final Map<Key,Long> outstanding=new HashMap<>();
    private final Map<UUID,Long> cleared=new HashMap<>();
    private final Map<Key,Change> dirty=new LinkedHashMap<>();
    private final Set<UUID> reset=new LinkedHashSet<>();
    private final Set<PlayerWarehouse> metadata=new LinkedHashSet<>();
    private final Set<Key> loading=new HashSet<>();
    private final ConcurrentLinkedQueue<Ack> acks=new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Runnable> callbacks=new ConcurrentLinkedQueue<>();
    private final Map<UUID,Ledger> ledgers=new HashMap<>();
    private final WarehouseEngine engine;
    private final net.minecraft.core.HolderLookup.Provider registry;
    private final GameCodec codec;
    private long hotBytes,dirtyBytes,submitted;
    private Throwable fault;
    private java.nio.file.Path reportDirectory;
    private UUID reportWorld;
    private CompletableFuture<Void> reporting = CompletableFuture.completedFuture(null);
    public WorldInventory(MinecraftServer server,WarehouseEngine engine,boolean empty) {
        this(server.registryAccess(),engine,empty);
    }
    void enableFailureReports(java.nio.file.Path directory, UUID world) {
        reportDirectory = directory;
        reportWorld = world;
    }
    void awaitFailureReport() { reporting.join(); }
    WorldInventory(net.minecraft.core.HolderLookup.Provider registry,WarehouseEngine engine,boolean empty) {
        this.registry=registry;this.codec=new GameCodec(registry);this.engine=engine;
        submitted=engine.durableSequence(); initialized=empty;
        if(!empty) engine.read(view->{
            BitSet bits=new BitSet();
            var it=view.ids();while(it.hasNext())add(bits,it.next());return bits;
        }).whenComplete((bits,error)->callbacks.add(()->{
            if(error!=null) fail(error);else {present.or(bits);initialized=true;}
        }));
    }
    private static void add(BitSet bits,long id){bits.set((int)id&MASK); bits.set((int)(id>>>32)&MASK);}
    private boolean knownAbsent(long id){return initialized && (!present.get((int)id&MASK) || !present.get((int)(id>>>32)&MASK));}
    public Ledger attach(PlayerWarehouse player,CompoundTag tag) {
        Ledger ledger=new Ledger(player,tag);ledgers.put(player.getOwnerUuid(),ledger);player.bindLedger(ledger);return ledger;
    }
    public WarehouseEngine engine(){return engine;}
    public GameCodec codec(){return codec;}
    public long submitted(){return submitted;}
    public boolean ready(){return fault==null && engine.failure()==null;}
    public boolean hasPendingChanges(){return !ready() || !dirty.isEmpty() || !metadata.isEmpty() || !reset.isEmpty();}
    public void dispatch(Runnable task){callbacks.add(task);}
    public void changed(PlayerWarehouse warehouse){metadata.add(warehouse);}
    public void fail(Throwable error) {
        if (fault != null) return;
        fault=error;
        PortableStorage.LOGGER.error("Warehouse entered read-only mode. Preserve the world for offline inspection. Durable sequence={}, submitted={}, pending bytes={}, unsubmitted keys={}, metadata owners={}, clears={}",
                engine.durableSequence(),submitted,engine.pendingBytes(),dirty.size(),metadata.size(),reset.size(),error);
        if (reportDirectory == null) return;
        var pending = List.copyOf(dirty.values());
        var owners = new LinkedHashSet<UUID>();
        for (var player : metadata) owners.add(player.getOwnerUuid());
        var clears = Set.copyOf(reset);
        long accepted = submitted;
        // Wait for all previously accepted writes, including failures after the first one.
        // Only immutable engine values and copied owner IDs cross the thread boundary.
        reporting = engine.barrier().handleAsync((ignored, failure) -> {
            try {
                var file = WarehouseFailureReport.write(reportDirectory,reportWorld,engine.durableSequence(),accepted,
                        engine.failedCommits(),pending,owners,clears);
                PortableStorage.LOGGER.error("Inspect unconfirmed warehouse changes in {}. Do not replay automatically.",file);
            } catch (java.io.IOException | RuntimeException unavailable) {
                PortableStorage.LOGGER.error("Could not write warehouse diagnostics. Preserve the full world and server logs.",unavailable);
            }
            return null;
        });
    }
    private record Pending(long deadline, BooleanSupplier valid, BooleanSupplier prepared, Runnable action) {}
    private final LinkedHashMap<UUID,Pending> interactions = new LinkedHashMap<>();
    public void cancelInteraction(UUID viewer) { interactions.remove(viewer); }
    public void whenPrepared(UUID viewer, BooleanSupplier valid, BooleanSupplier prepared, Runnable action) {
        interactions.remove(viewer);
        if (!ready() || !valid.getAsBoolean()) return;
        if (prepared.getAsBoolean()) action.run();
        else interactions.put(viewer,new Pending(System.nanoTime()+2_000_000_000L,valid,prepared,action));
    }
    private void retryInteractions(long deadline) {
        int count = interactions.size();
        while (count-- > 0 && !interactions.isEmpty() && System.nanoTime() < deadline) {
            var entry = interactions.pollFirstEntry();
            var task = entry.getValue();
            if (!ready() || System.nanoTime() - task.deadline >= 0 || !task.valid.getAsBoolean()) continue;
            if (task.prepared.getAsBoolean()) task.action.run();
            else interactions.put(entry.getKey(),task);
        }
    }
    public void tick() {
        drain();
        long deadline=System.nanoTime()+750_000;
        while(System.nanoTime()<deadline) {Runnable r=callbacks.poll(); if(r==null)break;r.run();}
        if(engine.failure()!=null)fail(engine.failure());
        retryInteractions(deadline);
        flush(false);
    }
    private void drain() {
        Ack ack;
        while((ack=acks.poll())!=null){
            for(Key key:ack.keys)outstanding.remove(key,ack.seq);
            for(UUID id:ack.reset)cleared.remove(id,ack.seq);
        }
        if(hotBytes>HOT_BYTES){
            var i=hot.entrySet().iterator();
            while(hotBytes>HOT_BYTES && i.hasNext()) {
                var e=i.next();
                if(dirty.containsKey(e.getKey()) || outstanding.containsKey(e.getKey()))continue;
                release(e.getKey(),e.getValue());
                hotBytes-=e.getValue().weight;i.remove();
            }
        }
    }
    private void release(Key key, Cached cached) {
        keys.remove(new Identity(key.owner(),cached.key));
        if (--resident.get(key.id()).references == 0) resident.remove(key.id());
    }
    private void cache(Key key,ItemWarehouseKey item,Loaded row){
        long weight=192L+row.variant.weight()*3L;
        Cached prior=hot.put(key,new Cached(item,row,weight));
        if(prior!=null)release(key,prior);
        resident.computeIfAbsent(key.id(), ignored -> new Resident(row.variant)).references++;
        keys.put(new Identity(key.owner(),item),key);
        hotBytes+=weight-(prior==null?0:prior.weight);
    }
    public void warm(Key key,ItemWarehouseKey item,Loaded row,long sequence){
        if(sequence<floor || sequence<recent.getOrDefault(key,0L) || sequence<ledgers.get(key.owner()).clearSequence
                || reset.contains(key.owner()) || dirty.containsKey(key) || outstanding.containsKey(key))return;
        var shared = resident.get(key.id());
        if(shared != null && !shared.variant.sameKey(row.variant))return;
        var old=hot.get(key);
        if(old!=null && !old.key.equals(item) && old.row.balance.amount()>0)return;
        cache(key,item,row);
    }
    public void flush(boolean barrier) {
        try { flushPending(barrier); }
        catch (RuntimeException failure) {
            if (engine.failure()!=null) fail(engine.failure());
            throw failure;
        }
    }
    private void flushPending(boolean barrier) {
        if (engine.failure()!=null) fail(engine.failure());
        if(!ready()) {if(barrier)throw new IllegalStateException("World storage unavailable",fault);return;}
        if(hasPendingChanges()) {
            for(PlayerWarehouse warehouse:metadata) {
                if(warehouse.ledger().deferred()) {
                    if(barrier)throw new IllegalStateException("Save during open transfer");
                    return;
                }
            }
            Map<UUID,Bytes> tags=new LinkedHashMap<>();
            for(PlayerWarehouse warehouse:metadata){
                CompoundTag tag=new CompoundTag();warehouse.writeNbt(tag,registry);
                ledgers.get(warehouse.getOwnerUuid()).save(tag);
                tags.put(warehouse.getOwnerUuid(),GameCodec.bytes(tag));
            }
            Batch batch=new Batch(new ArrayList<>(dirty.values()),tags,reset);
            try {
                if (!engine.canSubmit(batch)) {
                    if (!barrier) return;
                    engine.barrier().join();
                    if (!engine.canSubmit(batch)) throw new IllegalStateException("Warehouse queue did not drain");
                }
            } catch (IllegalArgumentException tooLarge) {
                fail(tooLarge);
                if (barrier) throw tooLarge;
                return;
            }
            CompletableFuture<Long> result;
            try { result=engine.submit(batch); }
            catch (RejectedExecutionException failure) {
                // The preceding async write can fail between admission and submit.
                if (engine.failure()!=null) fail(engine.failure());
                if (barrier) throw failure;
                return;
            }
            long seq=++submitted;
            for (UUID id:tags.keySet()) {
                var ledger=ledgers.get(id);
                if (ledger.submittedRevision!=ledger.revision) {
                    ledger.submittedRevision=ledger.revision;
                    ledger.candidateSequence=seq;
                }
            }
            var ack=new Ack(seq,List.copyOf(dirty.keySet()),Set.copyOf(reset));
            for(Key key:ack.keys){
                outstanding.put(key,seq);
                recent.remove(key);recent.put(key,seq);
                if(recent.size()>8192)floor=recent.pollFirstEntry().getValue();
            }
            for(UUID id:ack.reset){cleared.put(id,seq);ledgers.get(id).clearSequence=seq;}
            result.thenAccept(ignored->acks.add(ack));
            dirty.clear();metadata.clear();reset.clear();dirtyBytes=0;
        }
        if(barrier){engine.barrier().join();drain();}
    }
    public void close(){
        try {flush(true);engine.close();}
        catch(RuntimeException error){engine.abort();throw error;}
    }

    public final class Ledger {
        private final PlayerWarehouse player;
        private final UUID owner;
        private int size;
        private long nextOrdinal,revision,clearSequence,submittedRevision,candidateSequence;
        private BigInteger total;
        private final ArrayDeque<Undo> stack=new ArrayDeque<>();
        private record Old(Cached cached,Change dirty) {}
        private final class Undo {
            final int count=size;
            final BigInteger amount=total;
            final long next=nextOrdinal,rev=revision;
            final Map<Key,Old> old=new LinkedHashMap<>();
        }
        private Ledger(PlayerWarehouse player,CompoundTag tag) {
            this.player=player;owner=player.getOwnerUuid();
            size=tag.getInt("v3_types").orElse(0);total=new BigInteger(tag.getString("v3_sum").orElseGet(()->Long.toString(tag.getLong("v3_total").orElse(0L))));nextOrdinal=tag.getLong("v3_next").orElse(1L);
        }
        public void save(CompoundTag tag){tag.putInt("v3_types",size);tag.putString("v3_sum",total.toString());tag.putLong("v3_next",nextOrdinal);}
        public int size(){return size;}
        public long total(){return total.bitLength()>63?Long.MAX_VALUE:total.longValueExact();}
        public long revision(){return revision;}
        public WorldInventory world(){return WorldInventory.this;}
        public void begin(){stack.push(new Undo());}
        public void end(boolean rollback) {
            Undo frame=stack.pop();
            if(rollback){
                frame.old.forEach((key,old)->{
                    Change current=dirty.remove(key);dirtyBytes-=weight(current);
                    if(old.dirty!=null){dirty.put(key,old.dirty);dirtyBytes+=weight(old.dirty);}
                    cache(key,old.cached.key,old.cached.row);
                });
                size=frame.count;total=frame.amount;nextOrdinal=frame.next;revision=frame.rev;
            } else if(!stack.isEmpty())frame.old.forEach(stack.peek().old::putIfAbsent);
        }
        public void clear(){
            if(!stack.isEmpty() || !ready())throw new IllegalStateException("Cannot clear warehouse during transaction");
            reset.add(owner);metadata.add(player);
            dirty.entrySet().removeIf(e->{if(!e.getKey().owner().equals(owner))return false;dirtyBytes-=weight(e.getValue());return true;});
            // Clearing balances leaves dictionary identities intact. Keep warm keys at
            // zero so a same-tick insert can join this clear in the very same batch.
            hot.replaceAll((key,cached) -> key.owner().equals(owner) && cached.row.balance.amount()!=0
                    ? new Cached(cached.key,new Loaded(cached.row.variant,Balance.EMPTY),cached.weight) : cached);
            size=0;total=BigInteger.ZERO;revision++;candidates.clear();
        }
        private Key find(ItemWarehouseKey item) {
            Key hit=keys.get(new Identity(owner,item));
            if(hit!=null)return hit;
            Variant value=codec.encode(item);long id=value.fingerprint();
            for(;;id=id==Long.MAX_VALUE?1:id+1) {
                Key k=new Key(owner,id);Cached c=hot.get(k);
                if(c!=null && c.key.equals(item))return k;
                var shared = resident.get(id);
                if(shared != null && !shared.variant.sameKey(value))continue;
                if(knownAbsent(id) || (size == 0 && shared != null)){
                    cache(k,item,new Loaded(value,Balance.EMPTY));return k;
                }
                if(loading.size()<128 && loading.add(k)) {

                    try {
                        engine.read(view->{
                            long target=view.resolve(value);Key found=new Key(owner,target);
                            return new Fetched(found,new Loaded(value,view.balance(found)),view.sequence());
                        }).whenComplete((loaded,error)->callbacks.add(()->{
                            loading.remove(k);
                            if(error!=null){fail(error);return;}
                            warm(loaded.key,item,loaded.row,loaded.seq);
                        }));
                    } catch(RejectedExecutionException busy){loading.remove(k);}
                }
                return null;
            }
        }
        public boolean prepare(ItemWarehouseKey item) { return ready() && find(item) != null; }
        public long amount(ItemWarehouseKey item) {
            Key k=find(item);return k==null?0:hot.get(k).row.balance.amount();
        }
        private long weight(Change change){return change==null?0:256L+(change.variant()==null?0:change.variant().weight());}
        public long change(ItemWarehouseKey item,long requested,boolean insert,boolean simulate) {
            if(requested<=0 || !ready())return 0;
            Key k=find(item); if(k==null)return 0;
            Cached c=hot.get(k);Balance old=c.row.balance;
            long delta=insert?old.acceptable(requested,-1):Math.min(old.amount(),requested);
            if(delta==0)return 0;
            Change previous=dirty.get(k);
            Balance start=previous==null?old:previous.before();
            long amount=insert?old.amount()+delta:old.amount()-delta;
            long ordinal=old.amount()==0?nextOrdinal:old.ordinal();
            Balance updated=amount==0?Balance.EMPTY:new Balance(amount,System.currentTimeMillis(),ordinal);
            Change mutation=new Change(k,start.amount()==0?c.row.variant:null,start,updated);
            long bytes=dirtyBytes-weight(previous)+weight(mutation);
            if(!engine.available(bytes+65536))return 0;
            if(simulate)return delta;
            if(!stack.isEmpty())stack.peek().old.putIfAbsent(k,new Old(c,previous));
            if(old.amount()==0){size++;nextOrdinal++;}
            if(amount==0)size--;
            total=total.add(BigInteger.valueOf(insert?delta:-delta));
            add(present,k.id());dirty.put(k,mutation);dirtyBytes=bytes;metadata.add(player);
            cache(k,item,new Loaded(c.row.variant,updated));revision++;
            return delta;
        }
        private record Fetched(Key key,Loaded row,long seq) {}
        // Predicate equality identifies a scan across ticks. Capturing lambdas must be
        // reused or replaced with immutable value predicates to resume the same page.
        private record Filter(String item,boolean newest,boolean food,Predicate<ItemStack> predicate) {}
        private static final int PAGE=16;
        private static final class Cursor {
            int offset;
            boolean pending;
            List<Key> page=List.of();
            long until,version;
        }
        private final LinkedHashMap<Filter,Cursor> candidates=new LinkedHashMap<>(16,.75f,true);

        /** Only run host predicates on the game thread. Each call checks at most one small page. */
        public WarehouseEntry candidate(Item item,Predicate<ItemStack> predicate,boolean newest,boolean food) {
            if(size==0 || !ready() || submittedRevision!=revision || engine.durableSequence()<candidateSequence)return null;
            String name=item==null?null:BuiltInRegistries.ITEM.getKey(item).toString();
            Filter filter=new Filter(name,newest,food,predicate);
            Cursor cursor=candidates.computeIfAbsent(filter,f->new Cursor());
            if(candidates.size()>32)candidates.pollFirstEntry();
            if(cursor.pending)return null;
            if(cursor.version!=revision){cursor.page=List.of();cursor.offset=0;cursor.until=0;cursor.version=revision;}
            boolean evicted=false;
            for(Key k:cursor.page){
                Cached cached=hot.get(k);
                if(cached==null){evicted=true;break;}
                if(cached.row.balance.amount()==0 || !predicate.test(cached.key.toStack()))continue;
                WarehouseEntry entry=new WarehouseEntry(cached.key,cached.row.balance.amount());
                entry.setLastUpdated(cached.row.balance.touched());
                return entry;
            }
            if(System.nanoTime()<cursor.until)return null;
            if(!evicted && !cursor.page.isEmpty()) {
                if(cursor.page.size()<PAGE){cursor.offset=0;cursor.page=List.of();cursor.until=System.nanoTime()+250_000_000L;return null;}
                cursor.offset+=PAGE;
            }
            int offset=cursor.offset;
            cursor.pending=true;
            try {
                engine.read(view->{
                    var list=new ArrayList<Fetched>();
                    for(var e:view.candidates(owner,name,food,newest || food,offset,PAGE)){
                        list.add(new Fetched(e.key(),new Loaded(view.variant(e.key().id()),e.balance()),view.sequence()));
                    }
                    return list;
                }).whenComplete((rows,error)->dispatch(()->{
                    cursor.pending=false;
                    if(error!=null){fail(error);return;}
                    if(candidates.get(filter)!=cursor || cursor.version!=revision)return;
                    if(rows.isEmpty()){cursor.offset=0;cursor.until=System.nanoTime()+250_000_000L;}
                    for(var row:rows)if(!hot.containsKey(row.key))warm(row.key,codec.decode(row.row.variant),row.row,row.seq);
                    cursor.page=rows.stream().map(Fetched::key).toList();
                    cursor.version=revision;
                }));
            } catch(RejectedExecutionException busy){cursor.pending=false;}
            return null;
        }
        public boolean writable(){return ready() && engine.available(dirtyBytes+65536);}
        public boolean deferred(){return !stack.isEmpty();}
    }
}
