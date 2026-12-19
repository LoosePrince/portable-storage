package com.portablestorage.engine;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32C;
import org.h2.mvstore.*;
import org.h2.mvstore.type.*;
import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.query.SortKey;
import java.math.BigInteger;

/** Only this adapter uses H2 types. All maps in a batch share one store version. */
public final class MvWarehouseStore implements WarehouseStore {
    private final MVStore store;
    private final MVMap<String,String> header;
    private final MVMap<Long,byte[]> variants;
    private final MVMap<Long,byte[]> textBlocks, textMasks;
    private final MVMap<Key,Balance> stock;
    private final MVMap<String,byte[]> owners;
    private final MVMap<Choice,Long> choices;
    private final MVMap<Rank,Long> amounts, alternate;
    private final UUID world;
    private final boolean readOnly, interrupted, packed;
    private volatile long sequence;
    private boolean failed, closed;
    private int readers;
    private boolean restoring, importing;

    @FunctionalInterface
    public interface Importer {
        void load(WarehouseStore stage) throws IOException;
    }

    /** Create a new, unpublished database. During load only dictionary, balance and
     * metadata reads are available. Build the derived indexes from final balances. */
    public static long importOffline(Path file, UUID world, Importer importer) throws IOException {
        var stage=createRestoreStage(file,world);
        try {
            stage.importing=true;
            importer.load(stage);
            if (stage.readers!=0) throw new IOException("Import retained a snapshot");
            stage.buildRestoredIndexes(file.toAbsolutePath().getParent());
            stage.finishRestore(stage.sequence);
            stage.close();
            return stage.sequence;
        } finally {stage.abort();}
    }

    /** Only a new, unpublished staging database can receive the sequence of a logical archive. */
    static MvWarehouseStore createRestoreStage(Path file, UUID world) {
        var stage = create(file, world);
        stage.restoring = true;
        // Only this disposable copy has no snapshots or independent durability promises.
        stage.store.setRetentionTime(0);
        stage.store.setVersionsToKeep(0);
        return stage;
    }

    boolean hasStagedVariant(long id) {
        if (!restoring) throw new IllegalStateException("Not restoring an archive");
        return variants.containsKey(id);
    }

    // Preserve occupied probe slots with no remaining balance. They need a dictionary
    // entry and searchable fields, but must never acquire an owner or a ranking row.
    void restoreProbe(long id, Variant variant) throws IOException {
        if (id<=0 || hasStagedVariant(id)) throw new IOException("Invalid archived probe slot");
        variants.put(id,encode(variant));
        var blocks=new SearchBlocks(textBlocks,textMasks);
        blocks.add(id,variant);
        blocks.flush();
        header.remove("common");
        checkpointCopy(store);
    }

    // Iterate by signed UUID order, independent of the order of owners in the archive.
    // Each owner has four sort streams and one candidate stream with bounded buffers.
    void buildRestoredIndexes(Path directory) throws IOException {
        if (!restoring || !choices.isEmpty() || !amounts.isEmpty() || !alternate.isEmpty())
            throw new IllegalStateException("Expected an unindexed restore stage");
        var rows=stock.cursor(null);
        Key key=rows.hasNext()?rows.next():null;
        long items=0,foods=0;
        while (key!=null) {
            UUID owner=key.owner();
            try (var quantity=new SortedRuns(directory,(bytes,ordered)->putOrder(amounts,new Rank(owner,bytes),ordered));
                 var names=new SortedRuns(directory,(bytes,ordered)->putOrder(alternate,new Rank(owner,bytes),ordered));
                 var ids=new SortedRuns(directory,(bytes,ordered)->putOrder(alternate,new Rank(owner,bytes),ordered));
                 var times=new SortedRuns(directory,(bytes,ordered)->putOrder(alternate,new Rank(owner,bytes),ordered));
                 var candidates=new SortedRuns(directory,(bytes,ordered)->{
                     var in=ByteBuffer.wrap(bytes);
                     var choice=new Choice(owner,in.getLong()^Long.MIN_VALUE,in.getLong(),in.getLong());
                     if (ordered) choices.append(choice,1L); else choices.put(choice,1L);
                     checkpointCopy(store);
                 })) {
                while (key!=null && owner.equals(key.owner())) {
                    Balance balance=rows.getValue();
                    var data=checkedRecord(variants.get(key.id()));
                    if (data.get()==Kind.ITEM.ordinal()) {
                        data.getInt();
                        boolean food=data.get()!=0;
                        String item=text(data),name=text(data);
                        quantity.collect(rank(key,balance,item).sort);
                        names.collect(secondary(1,key,balance,item,name).sort);
                        ids.collect(secondary(2,key,balance,item,name).sort);
                        times.collect(secondary(3,key,balance,item,name).sort);
                        candidates.collect(choiceBytes(ALL,balance.ordinal(),key.id()));
                        candidates.collect(choiceBytes(bucket(item),balance.ordinal(),key.id()));
                        if (food) {
                            candidates.collect(choiceBytes(FOOD,balance.amount(),key.id()));
                            foods++;
                        }
                        items++;
                    }
                    key=rows.hasNext()?rows.next():null;
                }
                quantity.finish(); names.finish(); ids.finish(); times.finish(); candidates.finish();
            }
        }
        if (amounts.sizeAsLong()!=items || alternate.sizeAsLong()!=items*3 || choices.sizeAsLong()!=items*2+foods)
            throw new IOException("Restored index count mismatch");
    }
    private static byte[] choiceBytes(long group,long sort,long id) {
        return ByteBuffer.allocate(24).putLong(group^Long.MIN_VALUE).putLong(sort).putLong(id).array();
    }
    private void putOrder(MVMap<Rank,Long> map,Rank key,boolean ordered) {
        // A very large key can have been written directly by a later sort mode.
        if (ordered && (map.isEmpty() || map.getKeyType().compare(map.lastKey(),key)<0)) map.append(key,1L);
        else map.put(key,1L);
        checkpointCopy(store);
    }

    synchronized void finishRestore(long sourceSequence) {
        usable();
        if (!restoring || readers != 0 || sourceSequence < 0 || (sourceSequence == 0 && !owners.isEmpty()))
            throw new IllegalStateException("Invalid archive completion");
        store.setReuseSpace(false);
        header.put("sequence", Long.toString(sourceSequence));
        persist();
        sequence = sourceSequence;
        restoring = false;
    }

    public static MvWarehouseStore create(Path file, UUID world) {
        Objects.requireNonNull(world);
        try { Files.createFile(file); }
        catch (IOException e) { throw new UncheckedIOException(e); }
        return new MvWarehouseStore(file,world,true,false);
    }
    public static MvWarehouseStore open(Path file, UUID world) {
        return new MvWarehouseStore(file,Objects.requireNonNull(world),false,false);
    }
    public static MvWarehouseStore inspect(Path file) {
        var first = new MvWarehouseStore(file,null,false,true);
        if (!first.interrupted()) return first;
        first.close();
        // A reused chunk can be newer than both the file tail and the header's prediction.
        // Force an exhaustive chunk search only for interrupted databases. Keep ordinary
        // strict page reads: MVStore.Builder.recoveryMode() can hide damaged pages.
        return new MvWarehouseStore(file,first.world,false,true,new FullScanFile());
    }

    private static final class FullScanFile extends SingleFileStore {
        FullScanFile() { super(new HashMap<>(Map.of("cacheSize",32,"autoCommitDelay",0))); }
        @Override protected void readStoreHeader(boolean recovery) { super.readStoreHeader(true); }
    }

    private MvWarehouseStore(Path file,UUID expected,boolean fresh,boolean inspect) {
        this(file,expected,fresh,inspect,null);
    }
    MvWarehouseStore(Path file,UUID expected,boolean fresh,boolean inspect,SingleFileStore input) {
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Missing warehouse file: "+file);
        readOnly=inspect;
        var builder=new MVStore.Builder().autoCommitDisabled().compress().pageSplitSize(2048).cacheSize(32);
        if (inspect) builder.readOnly();
        if (input!=null) {
            try {
                input.open(file.toAbsolutePath().toString(),inspect,null);
                store = builder.adoptFileStore(input).open();
            } catch (RuntimeException | Error error) {
                input.close();
                throw error;
            }
        } else store=builder.fileName(file.toAbsolutePath().toString()).open();
        store.setVersionsToKeep(2);
        // Every published batch is forced. Keep an additional time margin on top of
        // version tracking, which also pins every outstanding read snapshot.
        if (!inspect) store.setRetentionTime(3000);
        try {
            if (!fresh && !store.getMapNames().containsAll(List.of("manifest","owners","variants","balances","choices","amounts")))
                throw new IllegalStateException("Incomplete warehouse database");
            header=store.openMap("manifest",new MVMap.Builder<String,String>().keyType(StringDataType.INSTANCE).valueType(StringDataType.INSTANCE));
            if (fresh) {
                header.put("search","blocks-2");
                header.put("orders","1");
                header.put("schema","4"); header.put("pages","prefix-1"); header.put("world",expected.toString());
                header.put("sequence","0"); header.put("state","closed");
            }
            packed = "4".equals(header.get("schema"));
            if (!packed && !"3".equals(header.get("schema"))) throw new IllegalStateException("Unsupported warehouse schema");
            world=UUID.fromString(header.get("world"));
            if (expected!=null && !world.equals(expected)) throw new IllegalStateException("World identity mismatch");
            sequence=Long.parseLong(header.get("sequence"));
            interrupted=!"closed".equals(header.get("state"));
            owners=store.openMap("owners",new MVMap.Builder<String,byte[]>().keyType(StringDataType.INSTANCE).valueType(ByteArrayDataType.INSTANCE));
            variants=store.openMap("variants",new MVMap.Builder<Long,byte[]>().keyType(LongDataType.INSTANCE).valueType(ByteArrayDataType.INSTANCE));
            if (packed && (!"prefix-1".equals(header.get("pages")) || !"1".equals(header.get("orders")) || !"blocks-2".equals(header.get("search"))))
                throw new IllegalStateException("Incomplete packed warehouse indexes");
            var indexValue = packed ? new Presence() : LongDataType.INSTANCE;
            stock=store.openMap("balances",new MVMap.Builder<Key,Balance>().keyType(packed ? new PackedKeys() : new Keys()).valueType(packed ? new CompactBalances() : new Balances()));
            choices=store.openMap("choices",new MVMap.Builder<Choice,Long>().keyType(packed ? new PackedChoices() : new Choices()).valueType(indexValue));
            amounts=store.openMap("amounts",new MVMap.Builder<Rank,Long>().keyType(packed ? new PackedRanks() : new Ranks()).valueType(indexValue));
            boolean ordered = "1".equals(header.get("orders"));
            if (ordered && !fresh && !store.hasMap("alternate")) throw new IllegalStateException("Missing sort index");
            alternate = ordered ? store.openMap("alternate",new MVMap.Builder<Rank,Long>()
                    .keyType(packed ? new PackedRanks() : new Ranks()).valueType(indexValue)) : null;
            boolean masked = "blocks-2".equals(header.get("search"));
            boolean indexed = masked || "blocks-1".equals(header.get("search"));
            if (indexed && !fresh && !store.hasMap("textBlocks")) throw new IllegalStateException("Missing text blocks");
            textBlocks = indexed ? store.openMap("textBlocks",new MVMap.Builder<Long,byte[]>()
                    .keyType(LongDataType.INSTANCE).valueType(ByteArrayDataType.INSTANCE)) : null;
            if (masked && !fresh && !store.hasMap("textMasks")) throw new IllegalStateException("Missing text filters");
            textMasks = masked ? store.openMap("textMasks",new MVMap.Builder<Long,byte[]>()
                    .keyType(LongDataType.INSTANCE).valueType(ByteArrayDataType.INSTANCE)) : null;
            if (masked && textMasks.sizeAsLong() != textBlocks.sizeAsLong()) throw new IllegalStateException("Incomplete text filters");
            if (!inspect) {
                if (interrupted) throw new IllegalStateException("Previous session interrupted. Inspect and reconcile before recovery");
                // Make the session marker discoverable at the tail even before the first
                // balance change. Every later commit in this session inherits it.
                store.setReuseSpace(false);
                header.put("state","running"); persist();
                store.setReuseSpace(true);
            }
        } catch (RuntimeException | Error failure) { store.closeImmediately(); throw failure; }
    }
    public UUID world() { return world; }
    public long sequence() { return sequence; }
    public boolean interrupted() { return interrupted; }
    private void persist() { store.commit(); store.sync(); }
    private long indexValue(long id) { return packed ? 1L : id; }
    private void usable() {
        if (failed || closed) throw new IllegalStateException("Warehouse unavailable");
    }
    public synchronized void commit(long nextSequence, Batch batch) {
        usable();
        if (readOnly || nextSequence != Math.incrementExact(sequence)) throw new IllegalStateException("Invalid commit sequence");
        try {
            for (UUID owner : batch.clear()) {
                // Every secondary row is owned by a balance. Clearing the last owner can
                // retire whole trees without deleting millions of individual index keys.
                if (stock.isEmpty() || (owner.equals(stock.firstKey().owner()) && owner.equals(stock.lastKey().owner()))) {
                    stock.clear();
                    choices.clear();
                    amounts.clear();
                    if (alternate != null) alternate.clear();
                    break;
                }
                Key from=new Key(owner,0);
                Key key;
                while ((key=stock.ceilingKey(from))!=null && key.owner().equals(owner)) stock.remove(key);
                Rank min=new Rank(owner,new byte[0]), rank;
                while ((rank=amounts.ceilingKey(min))!=null && rank.owner.equals(owner)) amounts.remove(rank);
                if (alternate != null) while ((rank=alternate.ceilingKey(min))!=null && rank.owner.equals(owner)) alternate.remove(rank);
                Choice low = new Choice(owner, Long.MIN_VALUE, 0, 0), choice;
                while ((choice=choices.ceilingKey(low))!=null && choice.owner.equals(owner)) choices.remove(choice);
            }
            for (var meta : batch.metadata().entrySet()) owners.put(meta.getKey().toString(),meta.getValue().copy());
            UUID last=null;
            SearchBlocks blocks = null;
            List<String> common = null;
            for (Change d : batch.changes()) {
                Key key=d.key();
                if (!key.owner().equals(last)) {
                    last=key.owner();
                    if (!owners.containsKey(last.toString())) owners.put(last.toString(),new byte[0]);
                }
                Balance actual=stock.get(key);
                if (!d.before().equals(actual==null?Balance.EMPTY:actual)) throw new ConcurrentModificationException("Stale balance "+key);
                boolean reindex = !restoring && actual != null && (d.after().amount()==0 || actual.ordinal()!=d.after().ordinal());
                Variant priorValue = reindex ? decode(variants.get(key.id())) : null;
                if (reindex) {
                    index(key, actual, priorValue, false);
                }
                if (d.after().amount()==0) { stock.remove(key); continue; }
                if (actual==null || d.variant()!=null) {
                    byte[] prior=variants.get(key.id());
                    if (prior==null) {
                        if (d.variant()==null) throw new IllegalArgumentException("New stock missing variant");
                        Variant inserted = d.variant();
                        if (common == null) common = new ArrayList<>(readCommon());
                        if (variants.isEmpty()) {
                            common.add(inserted.item());
                            common.add(inserted.name());
                            common.addAll(inserted.lore().subList(0,Math.min(16,inserted.lore().size())));
                            common.removeIf(s -> s.isEmpty() || s.length()>256 || s.indexOf('\0')>=0);
                        } else if (!common.isEmpty()) {
                            common.removeIf(s -> !s.equals(inserted.item()) && !s.equals(inserted.name()) && !inserted.lore().contains(s));
                        }
                        variants.put(key.id(),encode(inserted));
                        if (textBlocks != null) {
                            if (blocks == null) blocks = new SearchBlocks(textBlocks,textMasks);
                            blocks.add(key.id(),d.variant());
                        }
                    } else if (d.variant()!=null && !decode(prior).sameKey(d.variant())) {
                        throw new IllegalArgumentException("Variant collision: " + key.id());
                    }
                }
                if (restoring) {
                    if (!importing && actual!=null) throw new IllegalStateException("Restore requires unique balances");
                    // Rebuild the six derived rows per item in key order after the input is verified.
                } else if (actual==null || actual.ordinal()!=d.after().ordinal()) {
                    index(key,d.after(),d.variant()!=null ? d.variant() : decode(variants.get(key.id())),true);
                } else if (actual.amount()!=d.after().amount() || (alternate != null && actual.touched()!=d.after().touched())) {
                    updateAmount(key,actual,d.after());
                }
                stock.put(key,d.after());
            }
            if (blocks != null) blocks.flush();
            if (common != null) header.put("common",String.join("\0",common));
            header.put("sequence",Long.toString(nextSequence));
        } catch (RuntimeException | Error error) {
            try { store.rollback(); } catch (RuntimeException rollback) { failed=true; error.addSuppressed(rollback); }
            throw error;
        }
        try {
            // Reclaim fragmented chunks in the writer, never on a query or game thread.
            // Rewritten pages and this batch share the same commit and durability barrier.
            if (restoring) {
                // Multiple small input batches can share one physical write. finishRestore
                // forces the complete unpublished copy before it is reopened for verification.
                if (importing || store.getUnsavedMemory() >= (16 << 20)) store.commit();
            } else {
                // Large insert bursts leave partially live chunks that the normal 256 KiB
                // budget rarely selects. Keep the small budget on interactive commits.
                boolean bulk=batch.changes().size()>=1024;
                if ((nextSequence & (bulk?1:7)) == 0 && store.getFileStore().size() >= (8L << 20)) {
                    store.compact(55,bulk ? 4 << 20 : 256 << 10);
                }
                persist();
            }
            sequence=nextSequence;
        }
        catch (RuntimeException | Error failure) { failed=true; throw failure; }
    }
    // Only fields proven common to every immutable dictionary row can bypass a search.
    // An old nonempty store without a summary starts with the conservative empty intersection.
    private List<String> readCommon() {
        String encoded = header.get("common");
        return encoded == null || encoded.isEmpty() ? List.of() : List.of(encoded.split("\0"));
    }
    public synchronized Snapshot snapshot() {
        usable();
        var token=store.registerVersionUsage();
        try {
            long version=store.getCurrentVersion();
            var copy=new ReadView(token,sequence,owners.openVersion(version),variants.openVersion(version),stock.openVersion(version),choices.openVersion(version),amounts.openVersion(version),
                    textBlocks == null ? null : textBlocks.openVersion(version),
                    textMasks == null ? null : textMasks.openVersion(version),
                    alternate == null ? null : alternate.openVersion(version));
            readers++;
            return copy;
        } catch (RuntimeException | Error failure) { store.deregisterVersionUsage(token); throw failure; }
    }
    private final class ReadView implements Snapshot {
        private MVStore.TxCounter token;
        private final long revision;
        private final MVMap<String,byte[]> meta;
        private final MVMap<Long,byte[]> dictionary;
        private final MVMap<Key,Balance> rows;
        private final MVMap<Choice,Long> ordered;
        private final MVMap<Rank,Long> ranked, extraRanks;
        private final MVMap<Long,byte[]> blocks,masks;
        private final List<String> common = readCommon();
        public List<String> commonFields() { check(); return common; }
        ReadView(MVStore.TxCounter token,long revision,MVMap<String,byte[]> meta,MVMap<Long,byte[]> dictionary,MVMap<Key,Balance> rows,MVMap<Choice,Long> ordered,MVMap<Rank,Long> ranked,MVMap<Long,byte[]> blocks,MVMap<Long,byte[]> masks,MVMap<Rank,Long> extraRanks) {
            this.extraRanks=extraRanks;
            this.masks=masks;
            this.blocks=blocks;
            this.ranked=ranked;
            this.ordered=ordered;
            this.token=token; this.revision=revision; this.meta=meta; this.dictionary=dictionary; this.rows=rows;
        }
        private void check() { if(token==null) throw new IllegalStateException("Snapshot released"); }
        public long sequence() { check(); return revision; }
        public Fields fields(long id) {
            check();
            ByteBuffer input = checkedRecord(Objects.requireNonNull(dictionary.get(id)));
            input.position(6); // kind, data version, food flag
            return readFields(input);
        }
        public Variant variant(long id) { check(); byte[] data=dictionary.get(id); return data==null?null:decode(data); }
        public Balance balance(Key key) { check(); Balance b=rows.get(key); return b==null?Balance.EMPTY:b; }
        public Iterator<Entry> entries(UUID owner,long fromId) {
            check(); var cursor=rows.cursor(new Key(owner,fromId),new Key(owner,Long.MAX_VALUE),false);
            return new Iterator<>() {
                public boolean hasNext() { check(); return cursor.hasNext(); }
                public Entry next() { check(); return new Entry(cursor.next(),cursor.getValue()); }
            };
        }
        // One immutable bookmark per snapshot keeps sequential filtered pages linear
        // even when two registry names have the same Java hash.
        private record Bookmark(UUID owner,String item,boolean food,boolean descending,int matched,long examined) {}
        private volatile Bookmark bookmark;
        public List<Entry> candidates(UUID owner,String item,boolean food,boolean descending,int offset,int limit) {
            check();
            if (offset<0 || limit<0 || limit>1024) throw new IllegalArgumentException("Invalid candidate page");
            long group = food ? FOOD : item==null ? ALL : bucket(item);
            Choice first=new Choice(owner,group,0,0), last=new Choice(owner,group,Long.MAX_VALUE,Long.MAX_VALUE);
            long low=ordered.getKeyIndex(first), high=ordered.getKeyIndex(last);
            if(low<0) low=~low;
            high=high<0 ? ~high : high+1;
            if(high-low<=offset || limit==0) return List.of();
            long examined=offset;
            int skip=0;
            if (item!=null && offset>0) {
                var lastPage=bookmark;
                if (lastPage!=null && lastPage.owner.equals(owner) && lastPage.item.equals(item)
                        && lastPage.food==food && lastPage.descending==descending && lastPage.matched==offset) {
                    examined=lastPage.examined;
                    if (examined>=high-low) return List.of();
                } else {
                    examined=0;
                    skip=offset;
                }
            }
            Choice start=ordered.getKey(descending ? high-1-examined : low+examined);
            var iter=ordered.cursor(start,descending ? first : last,descending);
            List<Entry> out=new ArrayList<>(limit);
            while(out.size()<limit && iter.hasNext()) {
                Choice row=iter.next();
                examined++;
                if (item!=null) {
                    var input=checkedRecord(dictionary.get(row.id));
                    input.position(6);
                    if (!text(input).equals(item)) continue;
                    if (skip>0) {skip--;continue;}
                }
                Key key=new Key(owner,row.id);
                out.add(new Entry(key,rows.get(key)));
            }
            if (item!=null) bookmark=new Bookmark(owner,item,food,descending,offset+out.size(),examined);
            return out;
        }
        public long[] firstPinned(UUID owner, Set<String> pins, int count) {
            check();
            if (count < 1 || count > 1024) throw new IllegalArgumentException("Invalid prefix");
            var match = SortKey.amountItemFilter(pins);
            var it = ranked.cursor(new Rank(owner,new byte[0]),new Rank(owner,new byte[]{2}),false);
            long[] ids = new long[count];
            int found = 0;
            for (int i = 0; i < 4096 && it.hasNext(); i++) {
                var sort = it.next().sort;
                if (match.test(sort)) ids[found++] = SortKey.amountId(sort);
                if (found == count) return ids;
            }
            return null;
        }
        public BitSet amountPins(UUID owner, Set<String> pins, java.util.function.BooleanSupplier cancelled) {
            check();
            BitSet result = new BitSet();
            // A short whitelist normally covers only a handful of distinct variants.
            int remaining = 64;
            for (String item : pins) {
                long group = bucket(item);
                var it = ordered.cursor(new Choice(owner,group,0,0),new Choice(owner,group,Long.MAX_VALUE,Long.MAX_VALUE),false);
                while (it.hasNext() && remaining > 0) {
                    long id = it.next().id;
                    Variant v = variant(id);
                    if (v.item().equals(item)) result.set(amountPosition(owner,id,v,balance(new Key(owner,id))));
                    remaining--;
                }
                if (remaining == 0) break;
            }
            if (remaining > 0) return result;
            var match = SortKey.amountItemFilter(pins);
            var it = ranked.cursor(new Rank(owner,new byte[0]),new Rank(owner,new byte[]{2}),false);
            int position = 0;
            while (it.hasNext()) {
                if ((position & 255) == 0 && cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                if (match.test(it.next().sort)) result.set(position);
                position++;
            }
            return result;
        }
        public long[] amountIds(UUID owner, int[] positions) {
            check();
            if (positions.length > 1024) throw new IllegalArgumentException("Invalid page");
            long low = ~ranked.getKeyIndex(new Rank(owner,new byte[0]));
            long[] ids = new long[positions.length];
            for (int i = 0; i < ids.length; i++) {
                Rank key = ranked.getKey(low + positions[i]);
                if (!key.owner.equals(owner)) throw new IllegalStateException("Quantity index out of range");
                ids[i] = SortKey.amountId(key.sort);
            }
            return ids;
        }
        public int amountPosition(UUID owner, long id, Variant variant, Balance balance) {
            check();
            byte[] sort = SortKey.encode(0, false, false, BigInteger.valueOf(balance.amount()), balance.touched(),
                    variant.item(), variant.name(), balance.ordinal(), id);
            long low = ~ranked.getKeyIndex(new Rank(owner, new byte[0]));
            long position = ranked.getKeyIndex(new Rank(owner, sort));
            return Math.toIntExact((position < 0 ? ~position : position) - low);
        }
        private static long lower(MVMap<Rank,Long> map, UUID owner, byte[] prefix) {
            long pos = map.getKeyIndex(new Rank(owner,prefix));
            return pos < 0 ? ~pos : pos;
        }
        private static long afterGroup(MVMap<Rank,Long> map, UUID owner, byte[] prefix) {
            int last = prefix.length-1;
            while ((prefix[last]&255)==255) last--;
            byte[] next = Arrays.copyOf(prefix,last+1);
            next[last]++;
            return lower(map,owner,next);
        }
        public int sortedPosition(UUID owner, int mode, boolean ascending, long id, Variant variant,
                                  Balance balance, BigInteger exactAmount) {
            check();
            var map = mode == 0 ? ranked : extraRanks;
            if (map == null) return -1;
            int section = Math.max(mode,1);
            byte[] sort = SortKey.encode(mode,mode!=0,false,exactAmount,balance.touched(),
                    variant.item(),variant.name(),balance.ordinal(),id);
            sort[0] = (byte)section;
            long pos = lower(map,owner,sort);
            if (mode == 0 ? !ascending : ascending)
                return Math.toIntExact(pos-lower(map,owner,new byte[]{(byte)section}));
            byte[] prefix = Arrays.copyOf(sort,SortKey.primaryLength(mode,sort));
            long high = lower(map,owner,new byte[]{(byte)(section+1)});
            return Math.toIntExact(high-afterGroup(map,owner,prefix) + pos-lower(map,owner,prefix));
        }
        public Ranked sorted(UUID owner,int mode,boolean ascending,int offset,int limit) {
            check();
            if (mode < 0 || mode > 3 || offset < 0 || limit < 1 || limit > 1024) throw new IllegalArgumentException("Invalid sort page");
            var map = mode == 0 ? ranked : extraRanks;
            if (map == null) return null;
            int section = Math.max(mode,1);
            long low = lower(map,owner,new byte[]{(byte)section});
            long high = lower(map,owner,new byte[]{(byte)(section+1)});
            int total = Math.toIntExact(high-low);
            int count = Math.max(0,Math.min(limit,total-offset));
            long[] ids = new long[count];
            boolean reverse = mode == 0 ? ascending : !ascending;
            for (int i = 0; i<count;) {
                long start = low + offset + i;
                int length = count-i;
                if (reverse) {
                    long pos = high-1-offset-i;
                    var target = map.getKey(pos);
                    int n = SortKey.primaryLength(mode,target.sort);
                    byte[] prefix = Arrays.copyOf(target.sort,n);
                    long first = lower(map,owner,prefix);
                    long end = afterGroup(map,owner,prefix);
                    start = first + (end-1-pos);
                    length = (int)Math.min(length,end-start);
                    if (length <= 0) throw new IllegalStateException("Broken rank range");
                }
                var cursor = map.cursor(map.getKey(start));
                for (int j=0; j<length; j++) { ids[i++] = SortKey.amountId(cursor.next().sort); }
            }
            return new Ranked(total,ids);
        }
        public Ranked byAmount(UUID owner,int offset,int limit) {
            check();
            if(offset<0 || limit<1 || limit>1024)throw new IllegalArgumentException("Invalid page");
            long low=~ranked.getKeyIndex(new Rank(owner,new byte[0]));
            long high=~ranked.getKeyIndex(new Rank(owner,new byte[]{2}));
            int total=Math.toIntExact(high-low);
            int count=Math.max(0,Math.min(limit,total-offset));
            long[] ids=new long[count];
            if(count!=0){
                var cursor=ranked.cursor(ranked.getKey(low+offset));
                for(int i=0;i<count;i++){ids[i]=SortKey.amountId(cursor.next().sort);}
            }
            return new Ranked(total,ids);
        }
        public long[] textCandidates(String literal, FieldFilter filter, int limit,
                                     java.util.function.BooleanSupplier cancelled) {
            check();
            if (limit < 1 || limit > 65536) throw new IllegalArgumentException("Invalid candidate budget");
            return blocks == null ? null : SearchBlocks.select(blocks,masks,literal,filter,limit,cancelled);
        }
        public Iterator<Long> exact(UUID owner,String term) {
            check();
            if (packed) return null; // Exact searches use the same text blocks as substring searches.
            long group=field(term);
            var it=ordered.cursor(new Choice(owner,group,0,0),new Choice(owner,group,Long.MAX_VALUE,Long.MAX_VALUE),false);
            return new Iterator<>() {
                public boolean hasNext(){check();return it.hasNext();}
                public Long next(){check();return it.next().id;}
            };
        }
        public Iterator<Long> ids() { check(); return dictionary.keyIterator(null); }
        public Set<UUID> owners() {
            check(); Set<UUID> out=new LinkedHashSet<>();
            for(String key:meta.keySet()) out.add(UUID.fromString(key));
            return Collections.unmodifiableSet(out);
        }
        public Bytes metadata(UUID owner) { check(); byte[] data=meta.get(owner.toString()); return data==null?null:new Bytes(data); }
        public void close() {
            synchronized(MvWarehouseStore.this) {
                if(token==null)return;
                store.deregisterVersionUsage(token); token=null; readers--;
            }
        }
    }
    /** Check only when the host has exclusive access to a closed database. */
    public synchronized boolean needsPacking() {
        usable();
        if (!packed || !readOnly || interrupted) return false;
        return space(false).shouldPackAtStartup();
    }

    /** Select the smaller verified copy of a fresh import before activation. */
    public static void compactImport(Path stage) throws IOException {
        long size = Files.size(stage);
        if (size < (8L << 20) || Files.getFileStore(stage).getUsableSpace() < size) return;
        try (var check = inspect(stage)) {
            if (check.interrupted()) throw new IOException("Cannot compact an interrupted import");
            if (!check.space(false).shouldPackStage()) return;
        }
        Path packed = stage.resolveSibling("packed-" + UUID.randomUUID() + ".mv");
        pack(stage,packed);
        try {
            if (Files.size(packed) < size) {
                Files.move(packed,stage,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(packed); }
    }

    /** Create a verified, current-format database. Only the caller can promote it to the active file. */
    public static void pack(Path source, Path target) throws IOException {
        if (!Files.notExists(target,LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
        try (var from = inspect(source)) {
            if (from.interrupted) throw new IOException("Cannot compact an interrupted warehouse");
            Path directory = Files.createTempDirectory(target.toAbsolutePath().getParent(),".warehouse-pack-");
            Path stage = directory.resolve("copy.mv");
            try {
                BitSet live = from.liveDictionary();
                try (var to = createRestoreStage(stage,from.world)) {
                    from.copyInto(to,live);
                    to.finishRestore(from.sequence);
                }
                try (var check = inspect(stage)) {
                    from.verifyCopy(check,live);
                }
                Files.move(stage,target);
            } finally {
                Files.deleteIfExists(stage);
                Files.deleteIfExists(directory);
            }
        }
    }

    /** Stable only in an offline read-only database. Used for export's one-bit-per-variant set. */
    int dictionaryIndex(long id) throws IOException {
        if (!readOnly) throw new IllegalStateException("Dictionary positions require an immutable database");
        long position=variants.getKeyIndex(id);
        if (position<0) throw new IOException("Missing variant " + id);
        return Math.toIntExact(position);
    }

    void verifyRestoredProbes() throws IOException {
        if (liveDictionary().cardinality()!=variants.sizeAsLong()) throw new IOException("Unreferenced archived probe slot");
    }

    // One bit per dictionary row across all owners. Preserve every occupied slot in a
    // displaced identity's probe chain, even when that predecessor has no balance.
    private BitSet liveDictionary() throws IOException {
        BitSet live = new BitSet(Math.toIntExact(variants.sizeAsLong()));
        var rows = stock.cursor(null);
        UUID owner = null;
        while (rows.hasNext()) {
            Key key = rows.next();
            if (!key.owner().equals(owner)) {
                owner = key.owner();
                if (!owners.containsKey(owner.toString())) throw new IOException("Missing warehouse owner");
            }
            if (rows.getValue().amount() == 0) throw new IOException("Invalid balance " + key);
            int index = dictionaryIndex(key.id());
            if (live.get(index)) continue;
            live.set(index);
            Variant v = decode(variants.get(key.id()));
            long id = v.fingerprint();
            while (id != key.id()) {
                long prior = variants.getKeyIndex(id);
                if (prior < 0 || v.sameKey(decode(variants.get(id)))) throw new IOException("Broken identity chain " + key);
                live.set(Math.toIntExact(prior));
                id = id == Long.MAX_VALUE ? 1 : id+1;
            }
        }
        return live;
    }

    private void copyInto(MvWarehouseStore to, BitSet live) {
        transfer(owners,to.owners,k -> true,to.store);
        transfer(stock,to.stock,k -> true,to.store);
        var blocks = new SearchBlocks(to.textBlocks,to.textMasks);
        var dictionary = variants.cursor(null);
        for (int i=0; dictionary.hasNext() && !live.isEmpty(); i++) {
            long id = dictionary.next();
            if (!live.get(i)) continue;
            byte[] data = dictionary.getValue();
            to.variants.append(id,data);
            blocks.add(id,decode(data));
            checkpointCopy(to.store);
        }
        blocks.flush();
        if (!live.isEmpty()) to.header.put("common",String.join("\0",readCommon()));
        if (alternate == null) {
            // Early schema 3 databases have no secondary sort trees.
            var entries = stock.cursor(null);
            while (entries.hasNext()) {
                Key key = entries.next();
                to.index(key,entries.getValue(),decode(variants.get(key.id())),true);
                checkpointCopy(to.store);
            }
        } else {
            transfer(choices,to.choices,k -> k.group >= FOOD,to.store);
            transfer(amounts,to.amounts,k -> true,to.store);
            transfer(alternate,to.alternate,k -> true,to.store);
        }
    }

    private static void checkpointCopy(MVStore destination) {
        // The unpublished stage is disposable until finishRestore forces it to disk.
        if (destination.getUnsavedMemory() >= 4 << 20) destination.commit();
    }
    private static <K,V> void transfer(MVMap<K,V> from, MVMap<K,V> to, java.util.function.Predicate<K> keep, MVStore destination) {
        var it = from.cursor(null);
        while (it.hasNext()) {
            K key = it.next();
            if (keep.test(key)) to.append(key,it.getValue());
            checkpointCopy(destination);
        }
    }

    private void verifyCopy(MvWarehouseStore copy, BitSet live) throws IOException {
        if (copy.interrupted || !world.equals(copy.world) || sequence != copy.sequence ||
                copy.variants.sizeAsLong() != live.cardinality() || copy.stock.sizeAsLong() != stock.sizeAsLong() ||
                owners.sizeAsLong() != copy.owners.sizeAsLong()) throw new IOException("Packed warehouse header mismatch");
        for (var entry : owners.entrySet()) {
            if (!Arrays.equals(entry.getValue(),copy.owners.get(entry.getKey()))) throw new IOException("Packed metadata mismatch");
        }
        var before = stock.cursor(null);
        var after = copy.stock.cursor(null);
        while (before.hasNext()) {
            if (!before.next().equals(after.next()) || !before.getValue().equals(after.getValue()))
                throw new IOException("Packed balance mismatch");
        }
        var kept = copy.variants.cursor(null);
        for (int i=live.nextSetBit(0); i>=0; i=live.nextSetBit(i+1)) {
            long id = kept.next();
            if (variants.getKey(i) != id || !Arrays.equals(variants.get(id),kept.getValue()))
                throw new IOException("Packed variant mismatch");
        }
        if (copy.amounts.sizeAsLong()!=amounts.sizeAsLong() || copy.alternate.sizeAsLong()!=3*amounts.sizeAsLong())
            throw new IOException("Packed order count mismatch");
        verifyIndex(amounts,copy.amounts,key -> true);
        verifyIndex(choices,copy.choices,key -> key.group>=FOOD);
        if (alternate!=null) verifyIndex(alternate,copy.alternate,key -> true);
    }

    private static <K> void verifyIndex(MVMap<K,Long> before, MVMap<K,Long> after,
                                        java.util.function.Predicate<K> retained) throws IOException {
        var source=before.cursor(null);
        var dest=after.cursor(null);
        var type=after.getKeyType();
        while (source.hasNext()) {
            K key=source.next();
            if (retained.test(key) && (!dest.hasNext() || type.compare(key,dest.next())!=0))
                throw new IOException("Packed index mismatch: "+after.getName());
        }
        if (dest.hasNext()) throw new IOException("Extra packed index keys: "+after.getName());
    }

    /** Offline diagnostics. Includes current application trees, excluding H2 layout and obsolete pages. */
    public record Space(long bytes, long balances, long variants, int fileFill, int chunkFill,
                        int retentionMs, Map<String,Long> pageBytes) {
        boolean shouldPackAtStartup() {
            if (balances == 0) return bytes >= (8L << 20) && variants > 0;
            // A file with large holes can have dense chunks but little live data overall.
            return bytes >= (64L << 20) && (fileFill * chunkFill < 3500 || variants > 2L * balances);
        }

        /** A fresh staged import has no old dictionary entries to prune. Estimate
         * reclaimable space from both gaps between chunks and obsolete pages in them. */
        public boolean shouldPackStage() {
            return bytes >= (8L << 20) && fileFill * chunkFill < 9500;
        }
    }
    public synchronized Space space(boolean detail) {
        usable();
        var pages = new LinkedHashMap<String,Long>();
        if (detail) {
            for (var map : new MVMap<?,?>[]{header, owners, variants, stock, choices, amounts, alternate, textBlocks, textMasks}) {
                if (map != null) pages.put(map.getName(), map.getRootPage().getDiskSpaceUsed(false));
            }
        }
        var file = store.getFileStore();
        return new Space(file.size(), stock.sizeAsLong(), variants.sizeAsLong(), file.getFillRate(),
                file.getChunksFillRate(), store.getRetentionTime(), Collections.unmodifiableMap(pages));
    }

    /** Only run in maintenance or on an unpublished import, never on a live game tick. */
    public synchronized void compact(int milliseconds) {
        usable();
        if(readOnly || readers!=0 || milliseconds<=0)throw new IllegalStateException("Compaction requires exclusive access");
        store.compactFile(milliseconds);
        store.sync();
    }
    public synchronized void abort() {
        if(!closed) { closed=true; store.closeImmediately(); }
    }
    public synchronized void close() {
        if(closed)return;
        if(readers!=0) throw new IllegalStateException("Cannot close with outstanding snapshots");
        if(failed || readOnly) { abort(); return; }
        try { header.put("state","closed"); persist(); store.close(); closed=true; }
        catch(RuntimeException | Error failure) { abort(); throw failure; }
    }

    private static byte[] encode(Variant v) {
        try {
            var bytes=new ByteArrayOutputStream(); var out=new DataOutputStream(bytes);
            out.writeByte(v.kind().ordinal()); out.writeInt(v.dataVersion()); out.writeBoolean(v.food());
            text(out,v.item()); text(out,v.name()); out.writeInt(v.lore().size());
            for (String line:v.lore()) text(out,line);
            out.write(v.payload().copy());
            var crc=new CRC32C(); byte[] record=bytes.toByteArray(); crc.update(record);
            out.writeInt((int)crc.getValue()); return bytes.toByteArray();
        } catch(IOException e) {throw new UncheckedIOException(e);}
    }
    private static void text(DataOutputStream out,String value)throws IOException {
        byte[] b=value.getBytes(StandardCharsets.UTF_8); out.writeInt(b.length); out.write(b);
    }
    private static String text(ByteBuffer in) {
        int count=in.getInt(); if(count<0 || count>in.remaining()) throw new IllegalStateException("Invalid string length");
        String text=new String(in.array(),in.position(),count,StandardCharsets.UTF_8); in.position(in.position()+count); return text;
    }
    private static ByteBuffer checkedRecord(byte[] data) {
        var crc=new CRC32C(); crc.update(data,0,data.length-4);
        ByteBuffer in=ByteBuffer.wrap(data);
        if ((int)crc.getValue()!=in.getInt(data.length-4)) throw new IllegalStateException("Corrupt variant");
        return in;
    }
    private static Snapshot.Fields readFields(ByteBuffer in) {
        String item=text(in),name=text(in); int count=in.getInt();
        if(count<0 || count>65536)throw new IllegalStateException("Invalid lore count");
        List<String> lore=count==0?List.of():new ArrayList<>(count);
        for(int i=0;i<count;i++)lore.add(text(in));
        return new Snapshot.Fields(item,name,List.copyOf(lore));
    }
    private static Variant decode(byte[] data) {
        ByteBuffer in = checkedRecord(data);
        Kind kind=Kind.values()[in.get()]; int ver=in.getInt(); boolean food=in.get()!=0;
        var fields = readFields(in);
        return new Variant(kind,fields.item(),fields.name(),fields.lore(),new Bytes(Arrays.copyOfRange(data,in.position(),data.length-4)),ver,food);
    }
    private void updateAmount(Key key, Balance old, Balance updated) {
        // The amount index uses only kind, food flag and registry id. Avoid copying NBT and Lore.
        ByteBuffer input = checkedRecord(variants.get(key.id()));
        if (input.get() != Kind.ITEM.ordinal()) return;
        input.getInt();
        boolean food = input.get() != 0;
        String item = text(input);
        if (alternate != null && old.touched() != updated.touched()) {
            alternate.remove(secondary(3,key,old,item,""));
            alternate.put(secondary(3,key,updated,item,""),indexValue(key.id()));
        }
        if (old.amount() == updated.amount()) return;
        amounts.remove(rank(key,old,item));
        amounts.put(rank(key,updated,item),indexValue(key.id()));
        if (food) {
            choices.remove(new Choice(key.owner(), FOOD, old.amount(), key.id()));
            choices.put(new Choice(key.owner(), FOOD, updated.amount(), key.id()), indexValue(key.id()));
        }
    }
    private static long field(String text){return Long.MIN_VALUE+Integer.toUnsignedLong(text.toLowerCase(Locale.ROOT).hashCode());}
    private record Rank(UUID owner,byte[] sort) {}
    private static Rank secondary(int mode, Key key, Balance b, String item, String name) {
        byte[] sort = SortKey.encode(mode,true,false,BigInteger.ZERO,b.touched(),item,name,b.ordinal(),key.id());
        sort[0] = (byte)mode;
        return new Rank(key.owner(),sort);
    }
    private static Rank rank(Key key,Balance b,String item){
        return new Rank(key.owner(),SortKey.encode(0,false,false,BigInteger.valueOf(b.amount()),b.touched(),item,"",b.ordinal(),key.id()));
    }
    private static class Ranks extends BasicDataType<Rank> {
        public int compare(Rank a,Rank b){int c=a.owner.compareTo(b.owner);return c==0?Arrays.compareUnsigned(a.sort,b.sort):c;}
        public int getMemory(Rank key){return 80+key.sort.length;}
        public void write(WriteBuffer b,Rank v){b.putLong(v.owner.getMostSignificantBits()).putLong(v.owner.getLeastSignificantBits()).putInt(v.sort.length).put(v.sort);}
        public Rank read(ByteBuffer b){var owner=new UUID(b.getLong(),b.getLong());int n=b.getInt();if(n<0 || n>b.remaining())throw new IllegalStateException("Invalid rank key");byte[] sort=new byte[n];b.get(sort);return new Rank(owner,sort);}
        public Rank[] createStorage(int n){return new Rank[n];}
    }
    private static final long ALL=-1, FOOD=-2;
    private static long bucket(String name) { return Integer.toUnsignedLong(name.hashCode()); }
    private void index(Key key,Balance balance,Variant variant,boolean add) {
        if(variant.kind()!=Kind.ITEM) return;
        if (alternate != null) for (int mode=1; mode<=3; mode++) {
            Rank other = secondary(mode,key,balance,variant.item(),variant.name());
            if (add) alternate.put(other,indexValue(key.id())); else alternate.remove(other);
        }
        Rank rank=rank(key,balance,variant.item());
        if(add)amounts.put(rank,indexValue(key.id()));else amounts.remove(rank);
        if (!packed) {
            setChoice(new Choice(key.owner(),field(variant.item()),balance.ordinal(),key.id()),add);
            setChoice(new Choice(key.owner(),field(variant.name()),balance.ordinal(),key.id()),add);
            for(String line:variant.lore())setChoice(new Choice(key.owner(),field(line),balance.ordinal(),key.id()),add);
        }
        setChoice(new Choice(key.owner(),ALL,balance.ordinal(),key.id()),add);
        setChoice(new Choice(key.owner(),bucket(variant.item()),balance.ordinal(),key.id()),add);
        if(variant.food()) setChoice(new Choice(key.owner(),FOOD,balance.amount(),key.id()),add);
    }
    private void setChoice(Choice key,boolean add) {
        if(add) choices.put(key,indexValue(key.id)); else choices.remove(key);
    }
    private record Choice(UUID owner,long group,long sort,long id) {}
    private static class Choices extends BasicDataType<Choice> {
        public int compare(Choice a,Choice b) {
            int c=a.owner.compareTo(b.owner);
            if(c==0)c=Long.compare(a.group,b.group);
            if(c==0)c=Long.compare(a.sort,b.sort);
            return c==0?Long.compare(a.id,b.id):c;
        }
        public int getMemory(Choice v){return 80;}
        public void write(WriteBuffer b,Choice v){b.putLong(v.owner.getMostSignificantBits()).putLong(v.owner.getLeastSignificantBits()).putLong(v.group).putLong(v.sort).putLong(v.id);}
        public Choice read(ByteBuffer b){return new Choice(new UUID(b.getLong(),b.getLong()),b.getLong(),b.getLong(),b.getLong());}
        public Choice[] createStorage(int n){return new Choice[n];}
    }
    // Sorted keys usually share an owner for the entire page. All state is page-local
    // so point reads, concurrent snapshots and MVStore rewrites remain independent.
    private static void writeOwner(WriteBuffer out, UUID owner, UUID last) {
        if (owner.equals(last)) out.put((byte)0);
        else out.put((byte)1).putLong(owner.getMostSignificantBits()).putLong(owner.getLeastSignificantBits());
    }
    private static UUID readOwner(ByteBuffer in, UUID last) {
        byte tag = in.get();
        if (tag == 1) return new UUID(in.getLong(),in.getLong());
        if (tag == 0 && last != null) return last;
        throw new IllegalStateException("Invalid page owner");
    }
    private static final class PackedKeys extends Keys {
        public void write(WriteBuffer out,Object data,int count) {
            UUID owner = null;
            Key[] keys = cast(data);
            for (int i=0; i<count; i++) {
                writeOwner(out,keys[i].owner(),owner);
                owner = keys[i].owner();
                out.putLong(keys[i].id());
            }
        }
        public void read(ByteBuffer in,Object data,int count) {
            UUID owner = null;
            Key[] keys = cast(data);
            for (int i=0; i<count; i++) {
                owner = readOwner(in,owner);
                keys[i] = new Key(owner,in.getLong());
            }
        }
    }
    private static final class PackedChoices extends Choices {
        public void write(WriteBuffer out,Object data,int count) {
            UUID owner = null;
            long group = 0, sort = 0;
            Choice[] keys = cast(data);
            for (int i=0; i<count; i++) {
                Choice key = keys[i];
                writeOwner(out,key.owner,owner);
                out.putVarLong(key.group-group).putVarLong(key.sort-sort).putLong(key.id);
                owner = key.owner;
                group = key.group;
                sort = key.sort;
            }
        }
        public void read(ByteBuffer in,Object data,int count) {
            UUID owner = null;
            long group = 0, sort = 0;
            Choice[] keys = cast(data);
            for (int i=0; i<count; i++) {
                owner = readOwner(in,owner);
                group += DataUtils.readVarLong(in);
                sort += DataUtils.readVarLong(in);
                keys[i] = new Choice(owner,group,sort,in.getLong());
            }
        }
    }
    private static final class PackedRanks extends Ranks {
        public void write(WriteBuffer out,Object data,int count) {
            UUID owner = null;
            byte[] previous = null;
            Rank[] keys = cast(data);
            for (int i=0; i<count; i++) {
                Rank key = keys[i];
                writeOwner(out,key.owner,owner);
                int prefix = previous == null ? 0 : Arrays.mismatch(previous,key.sort);
                if (prefix < 0) prefix = key.sort.length;
                int rest = key.sort.length-prefix;
                out.putVarInt(prefix).putVarInt(rest).put(key.sort,prefix,rest);
                owner = key.owner;
                previous = key.sort;
            }
        }
        public void read(ByteBuffer in,Object data,int count) {
            UUID owner = null;
            byte[] previous = null;
            Rank[] keys = cast(data);
            for (int i=0; i<count; i++) {
                owner = readOwner(in,owner);
                int prefix = DataUtils.readVarInt(in), rest = DataUtils.readVarInt(in);
                if (prefix < 0 || prefix > (previous == null ? 0 : previous.length) || rest < 0 || rest > in.remaining())
                    throw new IllegalStateException("Invalid rank prefix");
                byte[] sort = new byte[Math.addExact(prefix,rest)];
                if (prefix != 0) System.arraycopy(previous,0,sort,0,prefix);
                in.get(sort,prefix,rest);
                keys[i] = new Rank(owner,sort);
                previous = sort;
            }
        }
    }
    private static class Keys extends BasicDataType<Key> {
        public int compare(Key a,Key b){ return a.compareTo(b); }
        public int getMemory(Key v){return 64;}
        public void write(WriteBuffer b,Key v){ b.putLong(v.owner().getMostSignificantBits()).putLong(v.owner().getLeastSignificantBits()).putLong(v.id()); }
        public Key read(ByteBuffer b){return new Key(new UUID(b.getLong(),b.getLong()),b.getLong());}
        public Key[] createStorage(int n){return new Key[n];}
    }
    // Each index key already contains the full id. A non-null singleton keeps MVMap's
    // map semantics while requiring no bytes for the leaf value section.
    static final class Presence extends BasicDataType<Long> {
        public int getMemory(Long value) { return 0; }
        public void write(WriteBuffer out, Long value) {}
        public Long read(ByteBuffer in) { return 1L; }
        public Long[] createStorage(int n) { return new Long[n]; }
    }
    private static final class CompactBalances extends Balances {
        public void write(WriteBuffer out, Balance v) {
            out.putVarLong(v.amount()).putVarLong(v.touched()).putVarLong(v.ordinal());
        }
        public Balance read(ByteBuffer in) {
            return new Balance(DataUtils.readVarLong(in), DataUtils.readVarLong(in), DataUtils.readVarLong(in));
        }
    }
    private static class Balances extends BasicDataType<Balance> {
        public int getMemory(Balance v){return 40;}
        public void write(WriteBuffer b,Balance v){b.putLong(v.amount()).putLong(v.touched()).putLong(v.ordinal());}
        public Balance read(ByteBuffer b){return new Balance(b.getLong(),b.getLong(),b.getLong());}
        public Balance[] createStorage(int n){return new Balance[n];}
    }
}
