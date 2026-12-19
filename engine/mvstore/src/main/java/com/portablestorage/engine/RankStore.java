package com.portablestorage.engine;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import com.portablestorage.engine.query.SortKey;
import org.h2.mvstore.*;
import org.h2.mvstore.type.*;

/** Disposable ordered pages shared by active views. No game payloads or authoritative state here. */
public final class RankStore implements AutoCloseable {
    private final Path file;
    private final MVStore store;
    private int next;
    public RankStore() {
        try {
            file=Files.createTempFile("warehouse-rank-", ".mv");
            store=new MVStore.Builder().fileName(file.toString()).cacheSize(16).compress().pageSplitSize(4096)
                    .autoCommitDisabled().open();
            store.setRetentionTime(0);
            store.setVersionsToKeep(0);
        } catch(IOException e) {throw new UncheckedIOException(e);}
    }
    public long bytes() {return store.getFileStore().size();}
    public Index create() {return new Index();}
    public final class Index implements AutoCloseable {
        private final MVMap<byte[],Long> rows=store.openMap("rank"+(++next),new MVMap.Builder<byte[],Long>()
                .keyType(new Order()).valueType(new MvWarehouseStore.Presence()));
        private int buffered;
        private final SortedRuns sort = new SortedRuns(file.getParent(),this::append);
        private Runnable check;
        public void collect(byte[] key) { sort.collect(key); }
        public void finish(Runnable checkpoint) {
            check=checkpoint;
            try {sort.finish();} finally {check=null;}
        }
        private void append(byte[] key, boolean ordered) {
            if (check!=null && (rows.sizeAsLong()&255)==0) check.run();
            if (ordered) rows.append(key,1L);
            else rows.put(key,1L);
            checkpoint(key.length);
        }
        public int size(){return Math.toIntExact(rows.sizeAsLong());}
        public void add(byte[] key,long id){
            if (SortKey.amountId(key)!=id) throw new IllegalArgumentException("Rank key and variant ID differ");
            rows.put(key,1L);
            checkpoint(key.length);
        }
        public void remove(byte[] key){rows.remove(key);checkpoint(key.length);}
        private void checkpoint(int size){
            buffered+=size+64;
            if(buffered>=2<<20){store.commit();buffered=0;}
        }
        public long[] window(int offset,int limit) {
            int count=Math.min(limit,size()-offset);
            if(count<=0)return new long[0];
            long[] result=new long[count];
            var cursor=rows.cursor(rows.getKey(offset));
            for(int i=0;i<count;i++) result[i]=SortKey.amountId(cursor.next());
            return result;
        }
        public void close(){try {sort.close();} finally {store.removeMap(rows);}}
    }
    @Override public void close(){
        try {store.closeImmediately();}
        finally {
            try {Files.deleteIfExists(file);}
            catch(IOException e){throw new UncheckedIOException(e);}
        }
    }
    private static final class Order extends BasicDataType<byte[]> {
        public int compare(byte[] a,byte[] b){return Arrays.compareUnsigned(a,b);}
        public int getMemory(byte[] key){return key.length+24;}
        public void write(WriteBuffer out,byte[] key){out.putInt(key.length).put(key);}
        public byte[] read(ByteBuffer in){int n=in.getInt();if(n<0 || n>in.remaining())throw new IllegalStateException("Invalid rank page");byte[] key=new byte[n];in.get(key);return key;}
        public byte[][] createStorage(int size){return new byte[size][];}
    }
}
