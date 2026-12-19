package com.portablestorage.engine;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.WarehouseViews.*;

/** Isolated synthetic production-store workload. Never opens an existing path. */
public final class Benchmark {
    private static final com.sun.management.ThreadMXBean MEMORY = java.lang.management.ManagementFactory
            .getPlatformMXBean(com.sun.management.ThreadMXBean.class);
    private static long thread(String name) {
        for (Thread worker : Thread.getAllStackTraces().keySet()) if (worker.getName().equals(name)) return worker.getId();
        return -1;
    }
    private static long allocations(long id) {
        return id > 0 && MEMORY != null && MEMORY.isThreadAllocatedMemoryEnabled() ? MEMORY.getThreadAllocatedBytes(id) : -1;
    }
    private static long liveHeap() {
        System.gc();
        var runtime=Runtime.getRuntime();
        return runtime.totalMemory()-runtime.freeMemory();
    }
    private static final UUID OWNER=new UUID(1,2);
    private static final boolean RANDOM = Boolean.getBoolean("warehouse.bench.random");
    static Variant variant(int i){
        byte[] payload = new byte[128];
        if (RANDOM) new Random(871L * i + 97).nextBytes(payload);
        ByteBuffer.wrap(payload).putInt(i);
        return new Variant(Kind.ITEM,"minecraft:material_"+(i%16),"Material "+i,List.of("test lore"),
                new Bytes(payload),1,i%16==0);
    }
    private static Query query(int offset,String search){
        return new Query(OWNER,List.of(OWNER),Set.of(),0,false,search,false,false,offset,54,List.of(),List.of());
    }
    private static double ms(long since){return (System.nanoTime()-since)*1e-6;}
    private static void report(String label,double[] samples){
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT,"%s n=%d p50=%.3f p95=%.3f p99=%.3f ms%n",label,samples.length,
                samples[samples.length/2],samples[samples.length*95/100],samples[samples.length*99/100]);
    }
    static void space(String phase, MvWarehouseStore store, boolean detail) {
        var s = store.space(detail);
        System.out.printf(Locale.ROOT, "space %s bytes=%d rows=%d variants=%d bytesPerRow=%.1f fileFill=%d chunkFill=%d retentionMs=%d pages=%s%n",
                phase,s.bytes(),s.balances(),s.variants(),s.balances()==0?0d:(double)s.bytes()/s.balances(),
                s.fileFill(),s.chunkFill(),s.retentionMs(),s.pageBytes());
    }
    private static void pack(Path file, String phase) throws IOException {
        Path target = file.resolveSibling("packed.mv");
        long start = System.nanoTime();
        MvWarehouseStore.pack(file,target);
        try (var store=MvWarehouseStore.inspect(target)) {
            System.out.printf("pack %s elapsed=%.1f ms%n",phase,ms(start));
            space(phase,store,true);
        } finally { Files.deleteIfExists(target); }
    }
    private static void churn(Path file, UUID world, int count) throws IOException {
        try (var store = MvWarehouseStore.open(file,world)) {
            var deletes = new ArrayList<Change>();
            try (var view=store.snapshot()) {
                var rows=view.entries(OWNER,0);
                for (int i=0;i<count/4;i++) {
                    var row=rows.next();
                    deletes.add(new Change(row.key(),null,row.balance(),Balance.EMPTY));
                    if (deletes.size()==4096 || i+1==count/4) {
                        store.commit(store.sequence()+1,new Batch(deletes,Map.of(),Set.of()));
                        deletes.clear();
                    }
                }
            }
            space("deleted-quarter",store,false);
            long start=System.nanoTime();
            store.commit(store.sequence()+1,new Batch(List.of(),Map.of(),Set.of(OWNER)));
            System.out.printf("clear elapsed=%.1f ms%n",ms(start));
            space("cleared",store,false);
        }
        System.out.printf("cleared closed bytes=%d%n",Files.size(file));
        pack(file,"packed-clear");
        try (var store=MvWarehouseStore.open(file,world)) {
            space("cleared-reopened",store,true);
            try (var view=store.snapshot()) {
                if (view.entries(OWNER,0).hasNext()) throw new IllegalStateException("Clear did not persist");
            }
            var changes = new ArrayList<Change>();
            for(int i=0;i<Math.min(4096,count);i++) {
                var v=variant(i);
                changes.add(new Change(new Key(OWNER,v.fingerprint()),v,Balance.EMPTY,new Balance(1,i,i+1L)));
            }
            store.commit(store.sequence()+1,new Batch(changes,Map.of(),Set.of()));
            space("refilled",store,false);
        }
    }
    private static void shared(WarehouseEngine engine,int count) {
        UUID peer = new UUID(3,4);
        for (int first=0;first<count;first+=4096) {
            var changes=new ArrayList<Change>();
            for (int i=first;i<Math.min(count,first+4096);i+=2) {
                var v=variant(i);
                changes.add(new Change(new Key(peer,v.fingerprint()),v,Balance.EMPTY,new Balance(count,i,i+1L)));
            }
            engine.submit(new Batch(changes,Map.of(),Set.of())).join();
        }
        for (int mode : new int[]{0,1}) {
            var group=List.of(OWNER,peer);
            for(int offset : new int[]{0,count/2}) {
                var request=new Query(OWNER,group,Set.of(),mode,mode==1,"",false,false,offset,54,List.of(),List.of());
                long start=System.nanoTime();
                var page=engine.query(request,(p,s)->p).join();
                if(page.total()!=count || page.lines().size()!=54) throw new IllegalStateException("Incorrect shared page");
                if(mode==0 && offset==0 && page.lines().get(0).balance().amount()<count*2L-1) throw new IllegalStateException("Expected merged quantity");
                System.out.printf("shared rows=%d peer=%d mode=%d offset=%d elapsed=%.1f ms rankBytes=%d%n",count,(count+1)/2,mode,offset,ms(start),engine.temporaryRankBytes());
            }
        }
    }
    static void run(int count,int iterations)throws IOException {
        if(count<128 || iterations<1)throw new IllegalArgumentException("Expected at least 128 variants and one iteration");
        Path root=Files.createTempDirectory("warehouse-bench-");
        Path file=root.resolve("test.mv");
        UUID world=UUID.randomUUID();
        try {
            long start=System.nanoTime();
            try(var store=MvWarehouseStore.create(file,world)) {
                space("empty",store,false);
                System.out.printf("random=%s rawPayloadBytes=%d%n",RANDOM,128L*count);
                for(int first=0;first<count;first+=4096) {
                    List<Change> changes=new ArrayList<>();
                    for(int i=first;i<Math.min(count,first+4096);i++) {
                        var v=variant(i);
                        changes.add(new Change(new Key(OWNER,v.fingerprint()),v,Balance.EMPTY,new Balance(i+1L,i,i+1L)));
                    }
                    store.commit(store.sequence()+1,new Batch(changes,Map.of(),Set.of()));
                    if(first%131072==0)System.out.printf("rows=%d elapsed=%.0f ms%n",first+changes.size(),ms(start));
                }
                System.out.printf("before maintenance elapsed=%.1f ms bytes=%d%n",ms(start),Files.size(file));
                space("import",store,false);
                if (Boolean.getBoolean("warehouse.bench.compact")) store.compact(20000);
            }
            System.out.printf("import rows=%d elapsed=%.1f ms bytes=%d%n",count,ms(start),Files.size(file));
            long baseline = liveHeap();
            var active = MvWarehouseStore.open(file,world);
            try(var engine=new WarehouseEngine(active,null)) {
                space("reopened",active,false);
                start=System.nanoTime();
                var page=engine.query(query(0,""),(p,s)->p).join();
                if(page.total()!=count || page.lines().get(0).balance().amount()!=count)throw new IllegalStateException("Incorrect first page");
                System.out.printf("cold first page %.1f ms%n",ms(start));
                long beforeScroll = engine.payloadReads();
                var scrolled = engine.query(query(9,""),(p,s)->p).join();
                long readCount = engine.payloadReads()-beforeScroll;
                if (readCount != 9 || !page.lines().subList(9,54).equals(scrolled.lines().subList(0,45)))
                    throw new IllegalStateException("Adjacent window payload reuse mismatch");
                System.out.printf("scroll new payloads=%d%n",readCount);
                var extra = new Variant(Kind.FLUID,"minecraft:water","Water",List.of(),new Bytes(new byte[]{42}),1,false);
                var extras = List.of(extra);
                var amounts = List.of(new Balance(count / 2,0,1));
                var pins = Set.of("minecraft:material_0");
                start=System.nanoTime();
                var derived = new Query(OWNER,List.of(OWNER),Set.of(),0,false,"",false,false,count/2,54,extras,amounts);
                if(engine.query(derived,(p,s)->p.total()).join()!=count+1) throw new IllegalStateException("Missing derived row");
                System.out.printf("derived deep page %.1f ms%n",ms(start));
                start=System.nanoTime();
                var pinned = new Query(OWNER,List.of(OWNER),pins,0,false,"",false,false,0,54,extras,amounts);
                var top = engine.query(pinned,(p,s)->p).join();
                if(top.total()!=count+1 || !top.lines().get(0).pinned()) throw new IllegalStateException("Missing pinned row");
                System.out.printf("cold pinned first page %.1f ms%n",ms(start));
                start=System.nanoTime();
                var deepPinned = new Query(OWNER,List.of(OWNER),pins,0,false,"",false,false,count/2,54,extras,amounts);
                if(engine.query(deepPinned,(p,s)->p.total()).join()!=count+1) throw new IllegalStateException("Missing pinned rows");
                System.out.printf("cold pinned deep page %.1f ms%n",ms(start));
                double[] reads=new double[iterations],writes=reads.clone(),updates=reads.clone(),pinUpdates=reads.clone();
                engine.barrier().join();
                long caller = Thread.currentThread().getId(), reader = thread("warehouse-window"), writer = thread("warehouse-writer");
                long pinReader=thread("warehouse-query");
                long readBytes=0,writeBytes=0,readCaller=0,writeCaller=0,partitionBytes=0;
                Random random=new Random(83);
                for(int i=0;i<iterations;i++) {
                    if (i>0 && i%500==0) space("updates-"+i,active,false);
                    int offset=random.nextInt(count-54);
                    long base=allocations(reader), callerBase=allocations(caller);
                    start=System.nanoTime();
                    var result=engine.query(query(offset,""),(p,s)->p).join();
                    reads[i]=ms(start);
                    readBytes+=allocations(reader)-base;
                    readCaller+=allocations(caller)-callerBase;
                    if(result.lines().size()!=54 || result.total()!=count)throw new IllegalStateException("Invalid page");
                    Set<Key> keys=new LinkedHashSet<>();
                    while(keys.size()<64)keys.add(new Key(OWNER,variant(random.nextInt(count)).fingerprint()));
                    List<Change> changes=engine.read(s->keys.stream().map(key->{
                        var old=s.balance(key);
                        return new Change(key,null,old,new Balance(old.amount()+1,old.touched()+1,old.ordinal()));
                    }).toList()).join();
                    base=allocations(writer);callerBase=allocations(caller);
                    start=System.nanoTime();
                    engine.submit(new Batch(changes,Map.of(),Set.of())).join();writes[i]=ms(start);
                    writeBytes+=allocations(writer)-base;
                    writeCaller+=allocations(caller)-callerBase;
                    start=System.nanoTime();
                    engine.query(query(offset,""),(p,s)->p.total()).thenAccept(total->{if(total!=count)throw new IllegalStateException("Index drift");}).join();
                    updates[i]=ms(start);
                    var selected = new Query(OWNER,List.of(OWNER),pins,0,false,"",false,false,offset,54,extras,amounts);
                    base=allocations(pinReader);
                    start=System.nanoTime();
                    var refreshed = engine.query(selected,(p,s)->p).join();
                    pinUpdates[i]=ms(start);
                    partitionBytes+=allocations(pinReader)-base;
                    int pinCount=(count+15)/16;
                    for(int j=0;j<54;j++) if(refreshed.lines().get(j).pinned()!=(offset+j<pinCount))
                        throw new IllegalStateException("Pinned partition drift");
                }
                if (allocations(reader)>=0 && allocations(writer)>=0) System.out.printf(
                        "meanAllocatedBytes query=%d callerRead=%d writer=%d callerWrite=%d pinRefresh=%d%n",
                        readBytes/iterations,readCaller/iterations,writeBytes/iterations,writeCaller/iterations,partitionBytes/iterations);
                System.out.printf("liveHeapDeltaAfterImportAndGC=%d%n",liveHeap()-baseline);
                report("update64+pinned+derived",pinUpdates);
                report("deep",reads);report("write64+sync",writes);report("update64+page",updates);
                start=System.nanoTime();
                var hit=engine.query(query(0,"!Material "+(count-1)+"!"),(p,s)->p).join();
                if(hit.total()!=1)throw new IllegalStateException("Incorrect search hits");
                System.out.printf("cold exact search %.1f ms%n",ms(start));
                for (String term : List.of("rial " + (count-1),"missing material","!Material " + (count-1),Integer.toString(count-1) + "!")) {
                    start=System.nanoTime();
                    var hits = engine.query(query(0,term),(p,s)->p.total()).join();
                    if (hits != (term.startsWith("missing") ? 0 : 1)) throw new IllegalStateException("Incorrect text hits: " + term);
                    System.out.printf("text '%s' %.1f ms%n",term,ms(start));
                }
                if (Boolean.getBoolean("warehouse.bench.broad")) {
                    var group = List.of(OWNER,new UUID(3,4));
                    for (var request : List.of(query(0,"test lore"),
                            new Query(OWNER,group,Set.of(),0,false,"",false,false,0,54,List.of(),List.of()),
                            new Query(OWNER,List.of(OWNER),Set.of(),1,true,"",false,false,count/2,54,List.of(),List.of()))) {
                        start=System.nanoTime();
                        var result=engine.query(request,(p,s)->p).join();
                        if(result.total()!=count || result.lines().size()!=54) throw new IllegalStateException("Incomplete broad query");
                        System.out.printf("broad mode=%d members=%d search=%s %.1f ms%n",request.mode(),request.members().size(),request.search(),ms(start));
                    }
                }
                if (Boolean.getBoolean("warehouse.bench.shared")) shared(engine,count);
                space("updated",active,Boolean.getBoolean("warehouse.bench.space"));
            }
            System.out.printf("updated closed bytes=%d%n",Files.size(file));
            if (Boolean.getBoolean("warehouse.bench.archive")) {
                Path archive = root.resolve("backup"), copy = root.resolve("restored.mv");
                try {
                    start=System.nanoTime();
                    Archive.export(file,archive);
                    System.out.printf("export elapsed=%.1f ms bytes=%d%n",ms(start),Files.size(archive));
                    start=System.nanoTime();
                    Archive.restore(archive,copy);
                    System.out.printf("restore elapsed=%.1f ms bytes=%d%n",ms(start),Files.size(copy));
                    try (var source=MvWarehouseStore.inspect(file); var restored=MvWarehouseStore.inspect(copy);
                         var original=source.snapshot(); var after=restored.snapshot()) {
                        if (!after.owners().equals(original.owners()) || after.sequence()!=original.sequence()
                                || !source.world().equals(restored.world()) || restored.interrupted()!=source.interrupted())
                            throw new IOException("Restored manifest mismatch");
                        for(UUID owner:original.owners()) {
                            if (!original.metadata(owner).equals(after.metadata(owner))) throw new IOException("Metadata mismatch");
                            for(int mode=0;mode<4;mode++) for(boolean asc:List.of(true,false)) {
                                var expected=original.sorted(owner,mode,asc,0,1);
                                for(int offset:new int[]{0,expected.total()/2,Math.max(0,expected.total()-54)}) {
                                    var page=after.sorted(owner,mode,asc,offset,54);
                                    if (expected.total()!=page.total() || !Arrays.equals(page.ids(),original.sorted(owner,mode,asc,offset,54).ids()))
                                        throw new IOException("Restored index mismatch");
                                }
                            }
                            for(boolean food:List.of(true,false)) if(!original.candidates(owner,null,food,true,0,54)
                                    .equals(after.candidates(owner,null,food,true,0,54))) throw new IOException("Candidate mismatch");
                            var a=original.entries(owner,0);
                            var b=after.entries(owner,0);
                            while (a.hasNext()) {
                                var row=a.next();
                                long id=row.key().id();
                                if(!row.equals(b.next()) || !original.variant(id).equals(after.variant(id)))
                                    throw new IOException("Restored row mismatch");
                            }
                            if (b.hasNext()) throw new IOException("Extra restored row");
                        }
                    }
                } finally { Files.deleteIfExists(archive); Files.deleteIfExists(copy); }
            }
            if (Boolean.getBoolean("warehouse.bench.pack")) pack(file,"packed");
            if (Boolean.getBoolean("warehouse.bench.churn")) churn(file,world,count);
        } finally {Files.deleteIfExists(file);Files.deleteIfExists(root);}
    }
}
