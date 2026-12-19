package com.portablestorage.engine;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.*;
import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.WarehouseStore.Snapshot;

/** Host operations never wait for disk. Queue admission happens before publishing game changes. */
public final class WarehouseEngine implements AutoCloseable {
    public static final long DEFAULT_BUDGET = 8L << 20;
    private final WarehouseStore store;
    private final WarehouseViews views;
    // A cold shared sort or full-text scan can take seconds. Keep single-owner
    // persistent windows on an independent worker with no mutable ranking state.
    private final WarehouseViews windows=new WarehouseViews(null);
    private final ExecutorService pages=pool("warehouse-window",128);
    private final ExecutorService writer=Executors.newSingleThreadExecutor(factory("warehouse-writer"));
    private final ExecutorService lookup=pool("warehouse-prefetch",256);
    private final ExecutorService queries=pool("warehouse-query",128);
    private final AtomicLong pending=new AtomicLong();
    private final long budget;
    private final ArrayDeque<Delta> history=new ArrayDeque<>();
    // Until shutdown retain the exact unacknowledged transactions within the admission
    // budget. A failed sync may have reached disk, so replay must never be automatic.
    private final ConcurrentLinkedQueue<Delta> unacknowledged=new ConcurrentLinkedQueue<>();
    private long historyWeight;
    private volatile Throwable failure;
    private volatile boolean closed;
    private final AtomicLong indexed=new AtomicLong();
    private long accepted;
    private record Delta(long seq,Batch batch,long weight) {}
    private static ThreadFactory factory(String role) {
        return r->{Thread t=new Thread(r,role);t.setDaemon(true);return t;};
    }
    private static ExecutorService pool(String name,int limit) {
        return new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(limit),factory(name));
    }
    public WarehouseEngine(WarehouseStore store,IntFunction<String[]> readings) { this(store,readings,DEFAULT_BUDGET); }
    public WarehouseEngine(WarehouseStore store,IntFunction<String[]> readings,long budget) {
        if (budget<=0) throw new IllegalArgumentException("Invalid queue budget");
        this.store=Objects.requireNonNull(store);this.views=new WarehouseViews(readings);this.budget=budget;
        accepted=store.sequence();
        indexed.set(accepted);
    }
    public long payloadReads() { return views.payloadReads()+windows.payloadReads(); }
    public long temporaryRankBytes() { return views.rankBytes(); }
    public long pendingBytes(){ return pending.get(); }
    public record FailedCommit(long sequence, Batch batch) {}
    public List<FailedCommit> failedCommits() {
        return unacknowledged.stream().map(d->new FailedCommit(d.seq,d.batch)).toList();
    }
    public long durableSequence(){return store.sequence();}
    public long indexedSequence(){return indexed.get();}
    public Throwable failure(){return failure;}
    public boolean available(long bytes){return bytes>=0 && bytes<=budget-pending.get() && failure==null && !closed;}
    // A single host transaction may have to save several owners' tools and settings.
    // Never split it across versions. Only metadata may exceed the ordinary queue limit,
    // and the exceptional batch must own the entire writer queue until it is durable.
    private static final long EXTRA_METADATA = 64L << 20;
    public boolean canSubmit(Batch batch) {
        long weight = batch.weight();
        if (weight <= budget) return available(weight);
        long extra = weight-budget;
        for (var bytes : batch.metadata().values()) extra -= bytes.length();
        if (extra > 0 || weight-budget > EXTRA_METADATA)
            throw new IllegalArgumentException("Atomic warehouse batch exceeds the configured limit: " + weight);
        return pending.get()==0 && failure==null && !closed;
    }
    public synchronized CompletableFuture<Long> submit(Batch batch) {
        if(batch.empty())return barrier();
        if(!canSubmit(batch))throw new RejectedExecutionException("Warehouse write queue unavailable",failure);
        long weight=batch.weight();
        long seq=Math.incrementExact(accepted);
        accepted=seq; pending.addAndGet(weight);
        var done=new CompletableFuture<Long>();
        writer.execute(()->{
            try {
                if(failure!=null)throw new IllegalStateException("Previous commit failed",failure);
                synchronized(history) {
                    store.commit(seq,batch);
                    Batch delta = batch.metadata().isEmpty() ? batch : new Batch(batch.changes(),Map.of(),batch.clear());
                    long deltaWeight = delta == batch ? weight : delta.weight();
                    history.addLast(new Delta(seq,delta,deltaWeight)); historyWeight+=deltaWeight;
                    while(historyWeight>budget/2) historyWeight-=history.removeFirst().weight;
                }
                pending.addAndGet(-weight);
                done.complete(seq);
            } catch(Throwable e) {
                unacknowledged.add(new Delta(seq,batch,weight));
                if(failure==null)failure=e;
                done.completeExceptionally(e);
            }
        });
        return done;
    }
    /** Only explicitly requested saves and close may wait on a barrier. */
    public synchronized CompletableFuture<Long> barrier() {
        if(closed)throw new IllegalStateException("Closed");
        return CompletableFuture.supplyAsync(()->{
            if(failure!=null)throw new IllegalStateException("Warehouse persistence failed",failure);
            return store.sequence();
        },writer);
    }
    public <T> CompletableFuture<T> read(Function<Snapshot,T> operation) {
        return CompletableFuture.supplyAsync(()->{
            try(var snapshot=store.snapshot()){return operation.apply(snapshot);}
        },lookup);
    }
    private final Set<UUID> disconnected = ConcurrentHashMap.newKeySet();
    private void releaseDisconnected() {
        for (UUID viewer : disconnected) if (disconnected.remove(viewer)) views.disconnect(viewer);
    }
    public <T> CompletableFuture<T> query(WarehouseViews.Query query,BiFunction<WarehouseViews.Page,Snapshot,T> hydrate) {
        var result = new CompletableFuture<T>();
        if (query.members().size()==1 && query.search().isEmpty() && query.pinned().isEmpty()
                && !query.collapse() && !query.frozen()) {
            disconnect(query.viewer());
            pages.execute(()->{
                if (result.isCancelled()) return;
                try (var snapshot=store.snapshot()) {
                    var page=windows.indexedPage(snapshot,query);
                    if (page==null) {
                        // Older databases can lack secondary order trees.
                        enqueueQuery(query,hydrate,result);
                    } else {
                        indexed.accumulateAndGet(snapshot.sequence(),Math::max);
                        if (!result.isCancelled()) result.complete(hydrate.apply(page,snapshot));
                    }
                } catch (Throwable error) {result.completeExceptionally(error);}
            });
        } else enqueueQuery(query,hydrate,result);
        return result;
    }
    private <T> void enqueueQuery(WarehouseViews.Query query,BiFunction<WarehouseViews.Page,Snapshot,T> hydrate,
                                  CompletableFuture<T> result) {
        queries.execute(()->{
            releaseDisconnected();
            if (result.isCancelled()) return;
            try(var snapshot=store.snapshot()) {
                List<Delta> changes=new ArrayList<>();
                synchronized(history){
                    while(!history.isEmpty() && history.peekFirst().seq<=snapshot.sequence()) {
                        Delta d=history.removeFirst();historyWeight-=d.weight;changes.add(d);
                    }
                }
                for(Delta d:changes)views.changed(d.seq,d.batch);
                var page=views.query(snapshot,query,()->closed || result.isCancelled());
                indexed.accumulateAndGet(snapshot.sequence(),Math::max);
                if (!result.isCancelled()) result.complete(hydrate.apply(page,snapshot));
            } catch (Throwable error) { result.completeExceptionally(error); }
        });
    }
    public void disconnect(UUID viewer) {
        if (closed || !disconnected.add(viewer)) return;
        try { queries.execute(this::releaseDisconnected); }
        catch (RejectedExecutionException busy) { /* The next queued query drains the set. */ }
    }
    @Override public void close() { finish(true); }
    public void abort() { finish(false); }
    private void finish(boolean clean) {
        synchronized(this){ if(closed)return;closed=true;writer.shutdown();lookup.shutdown();pages.shutdown();queries.shutdown(); }
        boolean complete=false;
        try {
            for(var executor:List.of(writer,lookup,pages,queries)) {
                if(!executor.awaitTermination(60,TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                    if(!executor.awaitTermination(10,TimeUnit.SECONDS)) throw new IllegalStateException("Storage worker did not stop");
                }
            }
            windows.close();
            views.close();
            if(failure!=null) throw new IllegalStateException("Warehouse failed to flush",failure);
            if(clean){store.close();complete=true;}
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();throw new IllegalStateException("Interrupted while closing warehouse",e);
        } finally {
            if(!complete)store.abort();
        }
    }
}
