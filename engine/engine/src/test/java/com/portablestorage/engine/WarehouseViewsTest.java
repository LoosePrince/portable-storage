package com.portablestorage.engine;

import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.WarehouseViews.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WarehouseViewsTest {
    @TempDir Path temp;
    final UUID a=UUID.randomUUID(), b=UUID.randomUUID();
    WarehouseEngine engine;
    @BeforeEach void open() {
        engine=new WarehouseEngine(MvWarehouseStore.create(temp.resolve("warehouse.mv"),UUID.randomUUID()),
                c->switch(c){case '重'->new String[]{"zhong","chong"};case '庆'->new String[]{"qing"};default->null;});
    }
    @AfterEach void close(){engine.close();}
    Variant variant(int i){return new Variant(Kind.ITEM,"minecraft:"+(i%7),"Item "+i,List.of("重庆"),
            new Bytes(Integer.toString(i).getBytes(java.nio.charset.StandardCharsets.UTF_8)),1,false);}
    Page page(int mode,boolean asc,boolean collapse,boolean frozen,String search,int offset) {
        Query q=new Query(a,List.of(a,b),Set.of("minecraft:4"),mode,asc,search,collapse,frozen,offset,54,List.of(),List.of());
        return engine.query(q,(page,snapshot)->page).join();
    }
    void commit(List<Change> changes){engine.submit(new Batch(changes,Map.of(),Set.of())).join();}
    @Test void collapsedDeltaAndRescanRespectCollidingRegistryIds() {
        String first="game:an",second="game:c0";
        assertEquals(first.hashCode(),second.hashCode());
        var changes=new ArrayList<Change>();
        for(int i=0;i<1200;i++) {
            var v=new Variant(Kind.ITEM,i%2==0?first:second,"test",List.of(),variant(i).payload(),1,false);
            changes.add(new Change(new Key(a,v.fingerprint()),v,Balance.EMPTY,new Balance(1,i,i+1)));
        }
        commit(changes);
        assertEquals(2,page(0,false,true,false,"",0).total());
        var row=changes.get(0);
        var up=new Balance(42,2000,1);
        long reads=engine.payloadReads();
        commit(List.of(new Change(row.key(),null,row.after(),up)));
        var adjusted=page(0,false,true,false,"",0);
        assertEquals(641,adjusted.lines().get(0).balance().amount());
        assertEquals(2000,adjusted.lines().get(0).balance().touched());
        assertTrue(engine.payloadReads()-reads<10);
        commit(List.of(new Change(row.key(),null,up,Balance.EMPTY)));
        var rebuilt=page(0,false,true,false,"",0);
        assertEquals(600,rebuilt.lines().get(0).balance().amount());
        assertEquals(599,rebuilt.lines().get(1).balance().amount());
        assertEquals(1198,rebuilt.lines().get(1).balance().touched());
        assertEquals(first,rebuilt.lines().get(1).variant().item());
        engine.read(view->{
            for(boolean desc:List.of(true,false)) {
                var expected=view.candidates(a,first,false,desc,0,1024);
                assertEquals(expected.subList(257,354),view.candidates(a,first,false,desc,257,97));
                assertEquals(expected.subList(354,451),view.candidates(a,first,false,desc,354,97));
            }
            return null;
        }).join();
    }

    @Test void tenActiveViewersShareBalancesThenLoseAccess() {
        List<UUID> owners=new ArrayList<>();
        List<Change> stock=new ArrayList<>();
        for(int i=0;i<10;i++) {
            UUID member=new UUID(-i,i);
            owners.add(member);
            for(int j=0;j<300;j++) {
                var v=variant(j);
                stock.add(new Change(new Key(member,v.fingerprint()),v,Balance.EMPTY,new Balance(i+1,j,j+1)));
            }
        }
        commit(stock);
        var tasks=new ArrayList<java.util.concurrent.CompletableFuture<Page>>();
        for(UUID viewer:owners) {
            var request=new Query(viewer,owners,Set.of(),0,false,"",false,false,108,54,List.of(),List.of());
            tasks.add(engine.query(request,(p,s)->p));
        }
        for(var task:tasks) {
            var page=task.join();
            assertEquals(300,page.total());
            assertTrue(page.lines().stream().allMatch(line->line.balance().amount()==55));
        }
        var edited=stock.get(0);
        commit(List.of(new Change(edited.key(),null,edited.after(),new Balance(31,301,1))));
        var shared=new Query(a,owners,Set.of(),0,false,"",false,false,0,54,List.of(),List.of());
        assertEquals(85,engine.query(shared,(p,s)->p.lines().get(0).balance().amount()).join());
        var frozen=new Query(a,owners,Set.of(),0,false,"",false,true,0,54,List.of(),List.of());
        assertEquals(85,engine.query(frozen,(p,s)->p.lines().get(0).balance().amount()).join());
        var reduced=new Query(a,owners.subList(1,10),Set.of(),0,false,"",false,true,0,54,List.of(),List.of());
        assertTrue(engine.query(reduced,(p,s)->p).join().lines().stream().allMatch(line->line.balance().amount()==54));
        engine.disconnect(a);
        engine.submit(new Batch(List.of(),Map.of(),Set.of(owners.get(9)))).join();
        var revoked=new Query(a,owners.subList(1,10),Set.of(),0,false,"",false,false,0,54,List.of(),List.of());
        assertTrue(engine.query(revoked,(p,s)->p).join().lines().stream().allMatch(line->line.balance().amount()==44));
        for(int i=0;i<10;i++) {
            var owner=owners.get(i);
            var alone=new Query(owner,List.of(owner),Set.of(),0,false,"",false,false,0,54,List.of(),List.of());
            var page=engine.query(alone,(p,s)->p).join();
            assertEquals(i==9?0:300,page.total());
            if (i!=9) assertEquals(i==0?31:i+1,page.lines().get(0).balance().amount());
        }
    }

    @Test void sharingSearchAndFreeze() {
        Variant v=variant(1), other=variant(8);
        var k=new Key(a,v.fingerprint());var shared=new Key(b,k.id());var alt=new Key(b,other.fingerprint());
        var one=new Balance(7,4,1);var two=new Balance(15,5,2);
        commit(List.of(new Change(k,v,Balance.EMPTY,one),new Change(shared,v,Balance.EMPTY,two),new Change(alt,other,Balance.EMPTY,one)));
        assertEquals(22,page(0,false,false,false,"cq",0).lines().get(0).balance().amount());
        assertEquals(2,page(0,false,false,false,"zhq",0).total());
        assertEquals(1,page(0,false,false,false,"!item 1!",0).total());
        var grouped=page(0,false,true,false,"",0);
        assertEquals(1,grouped.total());assertTrue(grouped.lines().get(0).collapsed());
        assertEquals(29,grouped.lines().get(0).balance().amount());
        assertEquals(2,page(0,false,false,true,"",0).total());
        commit(List.of(new Change(k,null,one,Balance.EMPTY),new Change(shared,null,two,Balance.EMPTY)));
        var frozen=page(0,false,false,true,"",0);
        assertEquals(2,frozen.total());assertEquals(0,frozen.lines().get(0).balance().amount());
        assertEquals(1,page(0,false,false,false,"cq",0).total());
        assertFalse(page(0,false,true,false,"",0).lines().get(0).collapsed());
    }
    @Test void asciiMasksPreserveMixedCaseAndUnicodePinyin() {
        var v = new Variant(Kind.ITEM,"test:item","MaTeRiAl 12345",List.of("Lore Line"),new Bytes(new byte[]{42}),1,false);
        var other = variant(37);
        var amount = new Balance(4,1,1);
        commit(List.of(new Change(new Key(a,v.fingerprint()),v,Balance.EMPTY,amount)));
        commit(List.of(new Change(new Key(a,other.fingerprint()),other,Balance.EMPTY,amount)));
        for (String term : List.of("!material 12", "12345!", "rial 123", "RE LI", "zhongqing", "chongq")) {
            assertEquals(1,page(0,false,false,false,term,0).total(),term);
        }
        assertEquals(0,page(0,false,false,false,"absent",0).total());
    }

    @Test void candidateBlocksRespectMembershipDeletionAndReopen() {
        var changes = new ArrayList<Change>();
        var other = UUID.randomUUID();
        var balance = new Balance(2,5,9);
        for (int i=0; i<1200; i++) {
            var v = variant(i);
            changes.add(new Change(new Key(i==1110?other:a,v.fingerprint()),v,Balance.EMPTY,balance));
        }
        commit(changes);
        var shared = variant(1111);
        commit(List.of(new Change(new Key(b,shared.fingerprint()),shared,Balance.EMPTY,balance)));
        assertEquals(10,page(1,false,false,false,"!item 111",0).total());
        assertEquals(4,page(0,false,true,false,"!item 1111!",0).lines().get(0).balance().amount());
        assertEquals(1199,page(0,false,false,false,"cq",0).total());
        engine.submit(new Batch(List.of(),Map.of(),Set.of(a))).join();
        assertEquals(1,page(0,false,false,false,"em 111",0).total());
        var path = temp.resolve("warehouse.mv");
        engine.close();
        UUID world;
        try (var store = MvWarehouseStore.inspect(path)) { world = store.world(); }
        engine = new WarehouseEngine(MvWarehouseStore.open(path,world),null);
        var after = page(0,false,false,false,"111!",0);
        assertEquals(1,after.total());
        assertEquals(2,after.lines().get(0).balance().amount());
        assertEquals(0,page(0,false,false,false,"1110",0).total());
    }

    @Test void hostRowsMatchFullOrderAtEveryOffset() {
        var changes = new ArrayList<Change>();
        for (int i = 0; i < 80; i++) {
            Variant v = variant(i);
            changes.add(new Change(new Key(a, v.fingerprint()), v, Balance.EMPTY, new Balance(i / 4 + 1, i, i)));
        }
        commit(changes);
        var extras = List.of(variant(6), variant(0), variant(21), variant(42), variant(43));
        var amounts = List.of(new Balance(1,0,0), new Balance(21,0,0), new Balance(7,0,2),
                new Balance(7,0,2), new Balance(0,0,1));
        for (var pins : List.of(Set.<String>of(), Set.of("minecraft:0", "minecraft:6"))) {
            var all = new Query(a,List.of(a,b),pins,0,false,"",false,false,0,100,extras,amounts);
            var expected = engine.query(all,(p,s)->p.lines()).join();
            assertEquals(85, expected.size());
            for(int offset = 0; offset <= 86; offset++) {
                var q = new Query(a,List.of(a),pins,0,false,"",false,false,offset,9,extras,amounts);
                var page = engine.query(q,(p,s)->p).join();
                assertEquals(expected.size(),page.total());
                assertEquals(expected.stream().skip(offset).limit(9).toList(), page.lines(), "offset=" + offset);
            }
        }
    }

    @Test void cancelWhileBuildingDoesNotPublishOrReusePartialIndex() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var hydrated = new java.util.concurrent.atomic.AtomicBoolean();
        engine.close();
        engine = new WarehouseEngine(MvWarehouseStore.create(temp.resolve("cancel.mv"),UUID.randomUUID()),cp -> {
            entered.countDown();
            try { resume.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { throw new AssertionError(e); }
            return new String[]{"x"};
        });
        var changes = new ArrayList<Change>();
        for(int i=0;i<120;i++) {
            var v = variant(i);
            changes.add(new Change(new Key(a,v.fingerprint()),v,Balance.EMPTY,new Balance(1,1,i)));
        }
        commit(changes);
        var q = new Query(a,List.of(a),Set.of(),1,false,"xx",false,false,0,54,List.of(),List.of());
        var pending = engine.query(q,(p,s) -> hydrated.getAndSet(true));
        try {
            assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
            var window=new Query(b,List.of(a),Set.of(),0,false,"",false,false,54,54,List.of(),List.of());
            var page=engine.query(window,(p,s)->p).get(2,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(120,page.total());
            assertEquals(54,page.lines().size());
            assertFalse(pending.isDone());
            assertTrue(pending.cancel(false));
        } finally { resume.countDown(); }
        assertEquals(120,engine.query(q,(p,s) -> p.total()).get(5,java.util.concurrent.TimeUnit.SECONDS));
        assertFalse(hydrated.get());
    }

    @Test void pinnedOrderSurvivesInsertsDeletesAndMoves() {
        var random = new Random(431);
        var model = new HashMap<Integer,Balance>();
        var pins = Set.of("minecraft:2", "minecraft:6");
        for (int round = 0; round < 16; round++) {
            var changes = new ArrayList<Change>();
            var ids = random.ints(0, 1300).distinct().limit(round == 0 ? 930 : 96).toArray();
            for (int i : ids) {
                var v = variant(i);
                var old = model.getOrDefault(i, Balance.EMPTY);
                var now = random.nextInt(4) == 0 ? Balance.EMPTY : new Balance(random.nextInt(30)+1,round,i);
                changes.add(new Change(new Key(a,v.fingerprint()),v,old,now));
                if (now.amount() == 0) model.remove(i); else model.put(i,now);
            }
            commit(changes);
            var expected = model.entrySet().stream().sorted(Comparator
                    .comparing((Map.Entry<Integer,Balance> e) -> !pins.contains("minecraft:" + e.getKey()%7))
                    .thenComparingLong(e -> -e.getValue().amount()).thenComparingInt(e -> e.getKey()%7)
                    .thenComparingInt(Map.Entry::getKey)).map(e -> variant(e.getKey()).fingerprint()).toList();
            var q = new Query(a,List.of(a),pins,0,false,"",false,false,0,1024,List.of(),List.of());
            var page = engine.query(q,(p,s)->p).join();
            assertEquals(expected,page.lines().stream().map(Line::id).toList(),"round=" + round);
        }
    }

    @Test void sparseSharedWindowsMatchFullMergeForAllOrders() {
        UUID third = UUID.randomUUID();
        var changes = new ArrayList<Change>();
        for (int i=0;i<212;i++) {
            var v = variant(i);
            long id = v.fingerprint();
            if (i<190) changes.add(new Change(new Key(a,id),v,Balance.EMPTY,new Balance(i%7+1,i%9,i+1)));
            if (i%4==0) changes.add(new Change(new Key(b,id),v,Balance.EMPTY,new Balance(i%8+1,i%10,i+2)));
            if (i%6==0) changes.add(new Change(new Key(third,id),v,Balance.EMPTY,new Balance(Long.MAX_VALUE,i%5,i+3)));
        }
        commit(changes);
        var extras = List.of(variant(40),variant(115),variant(9));
        var amounts = List.of(new Balance(3,4,1),new Balance(0,0,0),new Balance(Long.MAX_VALUE,3,4));
        for (int mode=0;mode<4;mode++) for (boolean asc : new boolean[]{true,false}) {
            for (var pins : List.of(Set.<String>of(),Set.of("minecraft:4"))) {
                var reference = new Query(a,List.of(a,b,third),pins,mode,asc,"",false,true,0,512,extras,amounts);
                var expected = engine.query(reference,(p,s)->p.lines()).join();
                assertTrue(expected.size()>190);
                for (int offset=0;offset<expected.size()+9;offset+=9) {
                    var q = new Query(a,List.of(a,b,third),pins,mode,asc,"",false,false,offset,9,extras,amounts);
                    var page = engine.query(q,(p,s)->p).join();
                    assertEquals(expected.size(),page.total());
                    assertEquals(expected.stream().skip(offset).limit(9).toList(),page.lines(),"mode="+mode+", asc="+asc+", offset="+offset);
                }
            }
        }
    }

    @Test void persistentOrdersMatchTiesAcrossPagesReopenAndClear() {
        String[] names = {"A", "a", "AĀ", "重庆", "重", "", "a\0b", "😀"};
        var model = new HashMap<Long,Line>();
        var changes = new ArrayList<Change>();
        for (int i=0; i<357; i++) {
            var v = new Variant(Kind.ITEM,"minecraft:" + (i%5),names[i%names.length],List.of(),variant(i).payload(),1,false);
            var balance = new Balance(i%3+1, i%4 == 0 ? Long.MAX_VALUE : i%4-2, i+1);
            long id=v.fingerprint();
            changes.add(new Change(new Key(a,id),v,Balance.EMPTY,balance));
            model.put(id,new Line(id,v,balance,false,false));
        }
        commit(changes);
        for (int round=0; round<2; round++) {
            for (int mode=0; mode<4; mode++) for (boolean asc : new boolean[]{true,false}) {
                Comparator<Line> primary = switch(mode) {
                    case 0 -> Comparator.comparingLong(row -> row.balance().amount());
                    case 1 -> Comparator.comparing(row -> row.variant().name().toLowerCase(Locale.ROOT));
                    case 2 -> Comparator.comparing(row -> row.variant().item());
                    default -> Comparator.comparingLong(row -> row.balance().touched());
                };
                var order = (asc ? primary : primary.reversed()).thenComparing(row -> row.variant().item())
                        .thenComparingLong(row -> row.balance().ordinal());
                var expected = model.values().stream().sorted(order).toList();
                for (int offset=0; offset<=expected.size()+17; offset+=17) {
                    var request = new Query(a,List.of(a),Set.of(),mode,asc,"",false,false,offset,17,List.of(),List.of());
                    var page = engine.query(request,(p,s)->p).join();
                    assertEquals(expected.size(),page.total());
                    assertEquals(expected.stream().skip(offset).limit(17).toList(),page.lines(),"mode="+mode+", asc="+asc+", offset="+offset);
                }
            }
            if (round == 0) {
                changes.clear();
                for (int i=0;i<60;i++) {
                    long id=variant(i).fingerprint();
                    var old=model.remove(id);
                    var next=i%3==0 ? Balance.EMPTY : new Balance(old.balance().amount(),Long.MIN_VALUE,old.balance().ordinal());
                    changes.add(new Change(new Key(a,id),null,old.balance(),next));
                    if (next.amount()>0) model.put(id,new Line(id,old.variant(),next,false,false));
                }
                commit(changes);
                engine.close();
                var path = temp.resolve("warehouse.mv");
                UUID world;
                try (var db=MvWarehouseStore.inspect(path)) {world=db.world();}
                engine=new WarehouseEngine(MvWarehouseStore.open(path,world),null);
            }
        }
        engine.submit(new Batch(List.of(),Map.of(),Set.of(a))).join();
        for (int mode=0;mode<4;mode++) {
            var q = new Query(a,List.of(a),Set.of(),mode,false,"",false,false,0,54,List.of(),List.of());
            assertEquals(0,engine.query(q,(p,s)->p.total()).join());
        }
    }

    @Test void deepPagesMatchReferenceThroughUpdates() {
        var random=new Random(31);
        var changes=new ArrayList<Change>();
        var model=new HashMap<Long,Line>();
        for(int i=0;i<4000;i++) {
            var v=variant(i);long id=v.fingerprint();var amount=new Balance(random.nextInt(80)+1,random.nextInt(1000),i);
            changes.add(new Change(new Key(a,id),v,Balance.EMPTY,amount));
            model.put(id,new Line(id,v,amount,false,i%7==4));
        }
        commit(changes);
        for(int round=0;round<3;round++) {
            for(int mode=0;mode<4;mode++)for(boolean asc:new boolean[]{false,true}) {
                Comparator<Line> primary=switch(mode) {
                    case 0->Comparator.comparingLong(x->x.balance().amount());
                    case 1->Comparator.comparing(x->x.variant().name());
                    case 2->Comparator.comparing(x->x.variant().item());
                    default->Comparator.comparingLong(x->x.balance().touched());
                };
                var order=Comparator.comparing(Line::pinned).reversed().thenComparing(asc?primary:primary.reversed())
                        .thenComparing(x->x.variant().item()).thenComparingLong(x->x.balance().ordinal());
                int offset=random.nextInt(3950);
                var expected=model.values().stream().sorted(order).skip(offset).limit(54).toList();
                var actual=page(mode,asc,false,false,"",offset);
                assertEquals(model.size(),actual.total());assertEquals(expected,actual.lines());
            }
            changes.clear();
            for(int j=0;j<64;j++) {
                var v=variant(j+round*64);long id=v.fingerprint();var old=model.get(id);
                var update=new Balance(random.nextInt(80)+1,3000,old.balance().ordinal());
                changes.add(new Change(new Key(a,id),null,old.balance(),update));
                model.put(id,new Line(id,v,update,false,old.pinned()));
            }
            commit(changes);
        }
    }
}
