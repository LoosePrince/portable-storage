package com.portablestorage.engine;

import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.WarehouseStore.Snapshot;
import com.portablestorage.engine.query.SortKey;
import com.portablestorage.engine.query.TextSearch;
import java.math.BigInteger;
import java.util.*;
import java.util.function.IntFunction;

/** Single query worker. Shared indexes never contain host objects. */
public final class WarehouseViews implements AutoCloseable {
    public record Query(UUID viewer,List<UUID> members,Set<String> pinned,int mode,boolean ascending,
                        String search,boolean collapse,boolean frozen,int offset,int limit,
                        List<Variant> extras,List<Balance> extraBalances) {
        public Query {
            Objects.requireNonNull(viewer);
            members=members.stream().distinct().sorted().toList();
            pinned=Set.copyOf(pinned);
            extras=List.copyOf(extras);extraBalances=List.copyOf(extraBalances);
            search=search.strip();
            if(mode<0 || mode>3 || offset<0 || limit<1 || limit>1024 || extras.size()!=extraBalances.size())
                throw new IllegalArgumentException("Invalid warehouse query");
        }
    }
    public record Line(long id,Variant variant,Balance balance,boolean collapsed,boolean pinned) {}
    public record Page(List<Line> lines,int total,int offset,long sequence) {}
    private record Scope(List<UUID> members,Set<String> pins,int mode,boolean ascending,String search,boolean collapse) {
        Scope(Query q){this(q.members,q.pinned,q.mode,q.ascending,q.search,q.collapse);}
    }
    private static final BigInteger MAX=BigInteger.valueOf(Long.MAX_VALUE);
    private static final class Total {
        BigInteger amount=BigInteger.ZERO;
        long touched=Long.MIN_VALUE,ordinal=Long.MAX_VALUE,id;
        int variants;
        void add(Balance b) {
            if(b.amount()==0)return;
            amount=amount.add(BigInteger.valueOf(b.amount()));
            touched=Math.max(touched,b.touched());ordinal=Math.min(ordinal,b.ordinal());
        }
        void merge(long key,Total value) {
            if(value.amount.signum()==0)return;
            if(variants++==0 || value.ordinal<ordinal)id=key;
            amount=amount.add(value.amount); touched=Math.max(touched,value.touched); ordinal=Math.min(ordinal,value.ordinal);
        }
        Balance balance(){return amount.signum()==0?Balance.EMPTY:new Balance(amount.min(MAX).longValue(),touched,ordinal);}
    }
    private final IntFunction<String[]> readings;
    private RankStore ranks;
    private final LinkedHashMap<Scope,View> live=new LinkedHashMap<>(16,.75f,true);
    private final Map<UUID,View> frozen=new HashMap<>();
    private final LinkedHashMap<Long,Variant> payloads=new LinkedHashMap<>(256,.75f,true);
    private long weight;
    private volatile long payloadReads;
    long payloadReads() { return payloadReads; }
    long rankBytes() { return ranks==null?0:ranks.bytes(); }
    private final LinkedHashMap<UUID,AmountPins> partitions = new LinkedHashMap<>(16,.75f,true);
    private java.util.function.BooleanSupplier cancelled = () -> false;
    private void checkpoint() {
        if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
    }
    public WarehouseViews(IntFunction<String[]> readings){this.readings=readings;}
    private Variant variant(Snapshot snapshot,long id) {
        Variant value=payloads.get(id);
        if(value!=null)return value;
        payloadReads++;
        value=Objects.requireNonNull(snapshot.variant(id),"Missing variant "+id);
        weight+=value.weight()+64;
        payloads.put(id,value);
        var iter=payloads.values().iterator();
        while(weight>4L<<20 && iter.hasNext()){weight-=iter.next().weight()+64;iter.remove();}
        return value;
    }
    public void changed(long sequence,Batch batch) {
        partitions.values().removeIf(p -> !p.changed(sequence,batch));
        for(var view:live.values())view.changed(sequence,batch);
        for(var view:frozen.values())view.changed(sequence,batch);
    }
    private final class View implements AutoCloseable {
        final Scope scope;
        final TextSearch filter;
        final RankStore.Index index;
        final Map<Key,Balance> before=new HashMap<>();
        final Map<String,Total> groups=new HashMap<>();
        final Map<Long,String> representatives=new HashMap<>();
        final Map<Long,Variant> extras=new LinkedHashMap<>();
        final Map<Long,Balance> extraAmounts=new HashMap<>();
        final boolean locked;
        long sequence;
        boolean stale;
        View(Query q,Snapshot snapshot) {
            scope=new Scope(q);locked=q.frozen;
            filter=new TextSearch(scope.search,readings);
            sequence=snapshot.sequence();index=ranks.create();
            try {build(snapshot); replaceExtras(q);}
            catch(RuntimeException | Error failure){close();throw failure;}
        }
        void changed(long seq,Batch batch) {
            if(seq<=sequence || stale)return;
            if(seq!=sequence+1 || !Collections.disjoint(batch.clear(),scope.members)){stale=true;return;}
            sequence=seq;
            if(locked && !scope.collapse)return;
            for(Change change:batch.changes())if(scope.members.contains(change.key().owner())) {
                before.putIfAbsent(change.key(),change.before());
                if(before.size()>8192){stale=true;before.clear();break;}
            }
        }
        byte[] key(long id,Variant v,Total row) {
            return key(id,v.item(),v.name(),row);
        }
        byte[] key(long id,String item,String name,Total row) {
            return SortKey.encode(scope.mode,scope.ascending,scope.pins.contains(item),row.amount,
                    row.touched,item,name,row.ordinal,id);
        }
        boolean matches(Variant v){return filter.matches(v.item(),v.name(),v.lore());}
        Total total(Snapshot snapshot,long id,boolean old) {
            Total total=new Total();
            for(UUID owner:scope.members) {
                Key k=new Key(owner,id);
                Balance b=old?before.get(k):null;
                total.add(b==null?snapshot.balance(k):b);
            }
            return total;
        }
        void collect(long id, Snapshot.Fields fields, Total aggregate) {
            if (!filter.matches(fields.item(),fields.name(),fields.lore())) return;
            if (scope.collapse) groups.computeIfAbsent(fields.item(), ignored -> new Total()).merge(id,aggregate);
            else index.collect(key(id,fields.item(),fields.name(),aggregate));
        }
        boolean exact(Snapshot snapshot, String term) {
            var candidates = new ArrayList<Iterator<Long>>(scope.members.size());
            for (UUID member : scope.members) {
                var iterator = snapshot.exact(member,term);
                if (iterator == null) return false;
                candidates.add(iterator);
            }
            for (int i=0; i<candidates.size(); i++) {
                var ids = candidates.get(i);
                while (ids.hasNext()) {
                    checkpoint();
                    long id = ids.next();
                    // The text belongs to the shared variant. Its first owner contributes the whole group once.
                    boolean seen = false;
                    for (int j=0; j<i; j++) {
                        if (snapshot.balance(new Key(scope.members.get(j),id)).amount() > 0) { seen = true; break; }
                    }
                    if (!seen) collect(id,snapshot.fields(id),total(snapshot,id,false));
                }
            }
            return true;
        }
        void build(Snapshot snapshot) {
            String search=scope.search;
            boolean indexedExact = search.length() > 2 && search.startsWith("!") && search.endsWith("!")
                    && exact(snapshot,search.substring(1,search.length()-1));
            if (!indexedExact) {
                long[] ids = search.isEmpty() ? null : snapshot.textCandidates(filter.literal(),filter::field,8192,cancelled);
                if (ids == null) scan(snapshot);
                else for (long id : ids) {
                    checkpoint();
                    Total amount = total(snapshot,id,false);
                    if (amount.amount.signum() > 0) collect(id,snapshot.fields(id),amount);
                }
            }
            index.finish(WarehouseViews.this::checkpoint);
            for(var entry:groups.entrySet())addGroup(snapshot,entry.getKey(),entry.getValue());
        }
        void scan(Snapshot snapshot) {
            // K-way merge in variant id order. Only one current row per member is retained.
            record Source(Iterator<WarehouseStore.Entry> it,WarehouseStore.Entry row) {}
            var queue=new PriorityQueue<Source>(Comparator.comparingLong(s->s.row.key().id()));
            for(UUID member:scope.members){var it=snapshot.entries(member,0);if(it.hasNext())queue.add(new Source(it,it.next()));}
            while(!queue.isEmpty()) {
                checkpoint();
                long id=queue.peek().row.key().id();
                var aggregate=new Total();
                do {
                    var source=queue.remove();aggregate.add(source.row.balance());
                    if(source.it.hasNext())queue.add(new Source(source.it,source.it.next()));
                } while(!queue.isEmpty() && queue.peek().row.key().id()==id);
                collect(id,snapshot.fields(id),aggregate);
            }
        }
        void addGroup(Snapshot snapshot,String item,Total group) {
            representatives.put(group.id,item);
            index.add(key(group.id,variant(snapshot,group.id),group),group.id);
        }
        void update(Snapshot snapshot) {
            if(before.isEmpty())return;
            Set<Long> ids=new HashSet<>();
            Set<String> regroup=new HashSet<>();
            Map<String,Total> adjusted=new HashMap<>();
            for(Key k:before.keySet()) {
                checkpoint();
                if(!ids.add(k.id()))continue;
                long id=k.id();
                if(snapshot.variant(id)==null)continue; // insertion followed by removal before the first commit
                var v=variant(snapshot,id);
                if(!matches(v))continue;
                var previous=total(snapshot,id,true);
                var current=total(snapshot,id,false);
                if(scope.collapse){
                    String item=v.item();
                    if (regroup.contains(item)) continue;
                    var old=groups.get(item);
                    // Membership, representative and earliest ordinal are unchanged. A
                    // decreasing maximum timestamp requires a fresh scan of the group.
                    if (old==null || previous.amount.signum()==0 || current.amount.signum()==0
                            || previous.ordinal!=current.ordinal || current.touched<previous.touched) {
                        adjusted.remove(item);
                        regroup.add(item);
                    } else {
                        var next=adjusted.computeIfAbsent(item,ignored->{
                            var copy=new Total();
                            copy.amount=old.amount; copy.touched=old.touched; copy.ordinal=old.ordinal;
                            copy.id=old.id; copy.variants=old.variants;
                            return copy;
                        });
                        next.amount=next.amount.subtract(previous.amount).add(current.amount);
                        next.touched=Math.max(next.touched,current.touched);
                    }
                    continue;
                }
                if(previous.amount.signum()!=0)index.remove(key(id,v,previous));
                if(current.amount.signum()!=0)index.add(key(id,v,current),id);
            }
            for(var change:adjusted.entrySet()) {
                String item=change.getKey();
                var next=change.getValue();
                var old=groups.put(item,next);
                if(!locked) {
                    index.remove(key(old.id,variant(snapshot,old.id),old));
                    addGroup(snapshot,item,next);
                }
            }
            for(String item:regroup) {
                var old=groups.get(item);
                if(locked && old==null)continue;
                Total group=new Total();
                for(int i=0;i<scope.members.size();i++) {
                    UUID member=scope.members.get(i);
                    for(int offset=0;;offset+=256) {
                        checkpoint();
                        var rows=snapshot.candidates(member,item,false,false,offset,256);
                        for(var e:rows) {
                            long id=e.key().id();
                            boolean seen=false;
                            for(int j=0;j<i;j++)if(snapshot.balance(new Key(scope.members.get(j),id)).amount()>0){seen=true;break;}
                            if(!seen && matches(variant(snapshot,id)))group.merge(id,total(snapshot,id,false));
                        }
                        if(rows.size()<256)break;
                    }
                }
                if(locked){group.id=old.id;group.variants=old.variants;groups.put(item,group);continue;}
                if(old!=null){index.remove(key(old.id,variant(snapshot,old.id),old));representatives.remove(old.id);groups.remove(item);}
                if(group.variants>0){groups.put(item,group);addGroup(snapshot,item,group);}
            }
            before.clear();
        }
        Total extra(Balance balance){var row=new Total();row.add(balance);row.ordinal=balance.ordinal();row.touched=balance.touched();return row;}
        void replaceExtras(Query q) {
            if(!locked || extras.isEmpty()) {
                for(var e:extras.entrySet())index.remove(key(e.getKey(),e.getValue(),extra(extraAmounts.get(e.getKey()))));
                extras.clear();extraAmounts.clear();
                for(int i=0;i<q.extras.size();i++) {
                    Variant v=q.extras.get(i);if(!matches(v))continue;
                    long id=-1L-i;
                    Balance b=q.extraBalances.get(i);extras.put(id,v);extraAmounts.put(id,b);
                    index.add(key(id,v,extra(b)),id);
                }
            } else {
                for(var e:extras.entrySet()) {
                    int pos=q.extras.indexOf(e.getValue());
                    extraAmounts.put(e.getKey(),pos<0?Balance.EMPTY:q.extraBalances.get(pos));
                }
            }
        }
        Page page(Query q,Snapshot snapshot) {
            update(snapshot);
            replaceExtras(q);
            List<Line> rows=new ArrayList<>();
            for(long id:index.window(q.offset,q.limit)) {
                Variant v=id<0?extras.get(id):variant(snapshot,id);
                Total group=groups.get(representatives.get(id));
                Balance balance=id<0?extraAmounts.get(id):group!=null?group.balance():total(snapshot,id,false).balance();
                rows.add(new Line(id,v,balance,group!=null && group.variants>1,scope.pins.contains(v.item())));
            }
            return new Page(List.copyOf(rows),index.size(),q.offset,snapshot.sequence());
        }
        public void close(){index.close();}
    }
    private record Insert(int position, byte[] sort, Line line) {}

    /** Overlay a small number of other-member rows and derived rows onto the largest persistent order. */
    Page indexedPage(Snapshot snapshot, Query q) {
        if (q.members.isEmpty()) return null;
        UUID owner = q.members.get(0);
        int secondaryRows = 0;
        if (q.members.size() > 1) {
            int largest = 0;
            for (UUID member : q.members) {
                var probe = snapshot.byAmount(member,0,1);
                if (probe == null) return null;
                if (probe.total() > largest) {
                    secondaryRows += largest;
                    largest = probe.total();
                    owner = member;
                } else secondaryRows += probe.total();
                if (secondaryRows > 128) return null;
            }
        }
        TextSearch search = null;
        if (!q.search.isEmpty()) {
            search = new TextSearch(q.search,readings);
            if (snapshot.commonFields().stream().noneMatch(search::field)) return null;
        }
        if (!q.pinned.isEmpty() && (q.mode != 0 || q.ascending)) return null;
        AmountPins partition = null;
        int size = 0;
        if (!q.pinned.isEmpty()) {
            var first = snapshot.byAmount(owner,0,1);
            if (first == null) return null;
            size = first.total();
            partition = partitions.get(owner);
            if (partition == null || !partition.pins.equals(q.pinned) || partition.sequence != snapshot.sequence()
                    || !partition.update(snapshot,size)) {
                if (secondaryRows == 0 && q.offset == 0 && search == null && q.extras.stream().noneMatch(v -> q.pinned.contains(v.item()))) {
                    long[] top = snapshot.firstPinned(owner, q.pinned, q.limit);
                    if (top != null) {
                        var lines = new ArrayList<Line>(top.length);
                        for (long id : top) lines.add(new Line(id, variant(snapshot,id),
                                snapshot.balance(new Key(owner,id)),false,true));
                        return new Page(List.copyOf(lines), Math.addExact(size,q.extras.size()),0,snapshot.sequence());
                    }
                }
                BitSet bits = snapshot.amountPins(owner,q.pinned,cancelled);
                if (bits == null) return null;
                partition = new AmountPins(owner,q.pinned,snapshot.sequence(),size,bits);
                partitions.put(owner,partition);
                if (partitions.size() > 8) partitions.remove(partitions.keySet().iterator().next());
            }
        }
        var inserts = new ArrayList<Insert>(q.extras.size()+secondaryRows);
        int[] removed = new int[secondaryRows];
        int removals = 0;
        if (secondaryRows != 0) {
            var totals = new HashMap<Long,Total>();
            for (UUID member : q.members) {
                if (member.equals(owner)) continue;
                var entries = snapshot.entries(member,0);
                while (entries.hasNext()) {
                    var row = entries.next();
                    totals.computeIfAbsent(row.key().id(),ignored -> new Total()).add(row.balance());
                    if (totals.size() > secondaryRows) return null;
                }
            }
            for (var entry : totals.entrySet()) {
                checkpoint();
                long id = entry.getKey();
                Variant v = variant(snapshot,id);
                boolean pin = q.pinned.contains(v.item());
                Balance old = snapshot.balance(new Key(owner,id));
                if (old.amount() > 0) {
                    int pos = snapshot.sortedPosition(owner,q.mode,q.ascending,id,v,old,BigInteger.valueOf(old.amount()));
                    if (pos < 0) return null;
                    removed[removals++] = partition == null ? pos : partition.position(pos,pin);
                }
                Total total = entry.getValue();
                total.add(old);
                Balance b = total.balance();
                int pos = snapshot.sortedPosition(owner,q.mode,q.ascending,id,v,b,total.amount);
                if (pos < 0) return null;
                if (partition != null) pos = partition.position(pos,pin);
                var sort = SortKey.encode(q.mode,q.ascending,pin,total.amount,b.touched(),v.item(),v.name(),b.ordinal(),id);
                inserts.add(new Insert(pos, sort, new Line(id,v,b,false,pin)));
            }
            Arrays.sort(removed,0,removals);
        }
        for (int i = 0; i < q.extras.size(); i++) {
            Variant v = q.extras.get(i);
            if (search != null && !search.matches(v.item(),v.name(),v.lore())) continue;
            Balance b = q.extraBalances.get(i);
            long id = -1L - i;
            int position = snapshot.sortedPosition(owner,q.mode,q.ascending,id,v,b,BigInteger.valueOf(b.amount()));
            if (position < 0) return null;
            boolean pin = q.pinned.contains(v.item());
            if (partition != null) position = partition.position(position,pin);
            var sort = SortKey.encode(q.mode, q.ascending, pin, BigInteger.valueOf(b.amount()), b.touched(),
                    v.item(), v.name(), b.ordinal(), id);
            inserts.add(new Insert(position, sort, new Line(id, v, b, false, pin)));
        }
        if (inserts.size() > 1) inserts.sort((a,b) -> Arrays.compareUnsigned(a.sort, b.sort));
        // Express insertion points in the retained stream. Rows being replaced do not count twice.
        for (int i = 0, deleted = 0; i < inserts.size() && removals > 0; i++) {
            Insert insert = inserts.get(i);
            while (deleted < removals && removed[deleted] < insert.position) deleted++;
            inserts.set(i,new Insert(insert.position-deleted,insert.sort,insert.line));
        }
        int skipped = 0;
        while (skipped < inserts.size() && inserts.get(skipped).position + skipped < q.offset) skipped++;
        int from = q.offset - skipped;
        int deleted = 0;
        while (deleted < removals && removed[deleted] <= from) { from++; deleted++; }
        int request = q.limit + removals - deleted;
        if (request > 1024) return null;
        Snapshot.Ranked result;
        if (partition == null) result = q.mode == 0 && !q.ascending ? snapshot.byAmount(owner,from,request)
                : snapshot.sorted(owner,q.mode,q.ascending,from,request);
        else {
            int[] positions = new int[Math.max(0,Math.min(size-from,request))];
            for (int i = 0; i < positions.length; i++) positions[i] = partition.raw(from+i);
            result = new Snapshot.Ranked(size,snapshot.amountIds(owner,positions));
        }
        if (result == null) return null;
        int total = Math.addExact(result.total()-removals, inserts.size());
        int count = Math.max(0, Math.min(total - q.offset, q.limit));
        var lines = new ArrayList<Line>(count);
        int ordinary = 0;
        while (lines.size() < count) {
            if (skipped < inserts.size() && inserts.get(skipped).position + skipped == q.offset + lines.size()) {
                lines.add(inserts.get(skipped++).line);
            } else {
                while (deleted < removals && removed[deleted] == from+ordinary) { ordinary++; deleted++; }
                long id = result.ids()[ordinary++];
                Variant v = variant(snapshot,id);
                lines.add(new Line(id, v, snapshot.balance(new Key(owner,id)), false, q.pinned.contains(v.item())));
            }
        }
        return new Page(List.copyOf(lines), total, q.offset, snapshot.sequence());
    }

    Page query(Snapshot snapshot, Query q, java.util.function.BooleanSupplier cancellation) {
        cancelled = cancellation;
        try { checkpoint(); return query(snapshot,q); }
        finally { cancelled = () -> false; }
    }

    public Page query(Snapshot snapshot,Query q) {
        if(!q.frozen)disconnect(q.viewer);
        if(!q.frozen && !q.collapse) {
            var page = indexedPage(snapshot, q);
            if (page != null) return page;
        }
        if(ranks==null)ranks=new RankStore();
        Scope scope=new Scope(q);
        View view=q.frozen?frozen.get(q.viewer):live.get(scope);
        if(view==null || !view.scope.equals(scope) || view.stale || view.sequence!=snapshot.sequence()) {
            if(view!=null){if(q.frozen)disconnect(q.viewer);else live.remove(scope).close();}
            view=new View(q,snapshot);
            if(q.frozen)frozen.put(q.viewer,view);
            else {
                live.put(scope,view);
                if(live.size()>8){var it=live.values().iterator();it.next().close();it.remove();}
            }
        }
        try {return view.page(q,snapshot);}
        catch(RuntimeException | Error failure){view.stale=true;throw failure;}
    }
    public void disconnect(UUID viewer){View previous=frozen.remove(viewer);if(previous!=null)previous.close();}
    @Override public void close(){live.clear();frozen.clear();payloads.clear();partitions.clear();if(ranks!=null)ranks.close();}
}
