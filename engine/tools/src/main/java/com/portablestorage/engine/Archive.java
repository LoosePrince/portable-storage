package com.portablestorage.engine;

import com.portablestorage.engine.Stock.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Logical export of live records. Never writes to the input store or replaces the destination. */
final class Archive {
    private static final int LEGACY=0x50535703, MAGIC=0x50535704, PROBES=0x50;
    private static final int MAX_FIELD=32<<20;
    private static final long MAX_EXPANDED=64L<<30;

    private static boolean flag(DataInput in) throws IOException {
        int value=in.readUnsignedByte();
        if (value>1) throw new IOException("Invalid archive flag");
        return value==1;
    }
    private static MessageDigest sha() {
        try{return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    private static void bytes(DataOutput out,byte[] value)throws IOException {out.writeInt(value.length);out.write(value);}
    private static byte[] bytes(DataInput in, int limit)throws IOException {
        int n=in.readInt();
        if(n<0 || n>limit)throw new IOException("Invalid field length");
        byte[] data=new byte[n];in.readFully(data);return data;
    }
    private static void text(DataOutput out,String s)throws IOException {bytes(out,s.getBytes(StandardCharsets.UTF_8));}
    private static final class TextBudget {
        private int remaining=MAX_FIELD;
        String read(DataInput in) throws IOException {
            byte[] data=bytes(in,remaining);
            remaining-=data.length;
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
        }
    }
    private static void writeVariant(DataOutput out,Variant v)throws IOException {
        out.writeByte(v.kind().ordinal());out.writeInt(v.dataVersion());out.writeBoolean(v.food());
        text(out,v.item());text(out,v.name());out.writeInt(v.lore().size());
        for(String line:v.lore())text(out,line);
        bytes(out,v.payload().copy());
    }
    private static Variant readVariant(DataInput in)throws IOException {
        int kind=in.readUnsignedByte(),version=in.readInt();boolean food=flag(in);
        var text=new TextBudget();
        String item=text.read(in),name=text.read(in);int n=in.readInt();
        if(kind>=Kind.values().length || item.isEmpty() || n<0 || n>65536)throw new IOException("Invalid variant");
        List<String> lore=new ArrayList<>(n);
        for(int i=0;i<n;i++)lore.add(text.read(in));
        byte[] payload=bytes(in,MAX_FIELD);
        if(payload.length==0)throw new IOException("Empty variant payload");
        return new Variant(Kind.values()[kind],item,name,lore,new Bytes(payload),version,food);
    }
    static void export(Path source,Path target)throws IOException {
        if(!Files.notExists(target,LinkOption.NOFOLLOW_LINKS))throw new FileAlreadyExistsException(target.toString());
        Path folder=Files.createTempDirectory(target.toAbsolutePath().getParent(),"warehouse-export-");
        Path stage=folder.resolve("export");
        try {
            write(source,stage);
            Files.move(stage,target);
        } finally {
            Files.deleteIfExists(stage);
            Files.deleteIfExists(folder);
        }
    }
    private static void write(Path source,Path target)throws IOException {
        try(var store=MvWarehouseStore.inspect(source);var view=store.snapshot();
            var digest=new DigestOutputStream(new BufferedOutputStream(Files.newOutputStream(target,StandardOpenOption.CREATE_NEW)),sha());
            var compressed=new GZIPOutputStream(digest,65536);
            var out=new DataOutputStream(new BufferedOutputStream(compressed,65536))) {
            var written = new BitSet();
            var probes = new TreeSet<Long>();
            out.writeInt(MAGIC);out.writeLong(store.world().getMostSignificantBits());out.writeLong(store.world().getLeastSignificantBits());
            out.writeLong(view.sequence());out.writeBoolean(store.interrupted());
            var owners=view.owners();out.writeInt(owners.size());
            for(UUID owner:owners) {
                out.writeLong(owner.getMostSignificantBits());out.writeLong(owner.getLeastSignificantBits());
                bytes(out,view.metadata(owner).copy());
                var rows=view.entries(owner,0);
                while(rows.hasNext()) {
                    var row=rows.next();var balance=row.balance();
                    long id=row.key().id();
                    out.writeLong(id);out.writeLong(balance.amount());out.writeLong(balance.touched());out.writeLong(balance.ordinal());
                    int index = store.dictionaryIndex(id);
                    boolean first = !written.get(index);
                    out.writeBoolean(first);
                    if (first) {
                        var variant=view.variant(id);
                        writeVariant(out,variant);
                        written.set(index);
                        // An earlier colliding variant may have lost its last balance.
                        for (long slot=variant.fingerprint();slot!=id;slot=slot==Long.MAX_VALUE?1:slot+1) {
                            var prior=view.variant(slot);
                            if (prior==null || variant.sameKey(prior)) throw new IOException("Broken probe chain for "+id);
                            probes.add(slot);
                        }
                    }
                }
                out.writeLong(0);
            }
            boolean extension=false;
            for(long slot:probes) {
                if (written.get(store.dictionaryIndex(slot))) continue;
                if (!extension) {out.writeByte(PROBES);extension=true;}
                out.writeLong(slot);
                writeVariant(out,view.variant(slot));
            }
            if (extension) out.writeLong(0);
            out.flush();
            compressed.finish();
            digest.on(false);
            digest.write(digest.getMessageDigest().digest());
        }
    }

    // The raw boundary excludes the SHA trailer. The decoded boundary must report
    // overflow even when a valid archive ends exactly at the configured limit.
    private static final class Limited extends FilterInputStream {
        private long remaining;
        private final boolean expanded;
        Limited(InputStream in,long remaining,boolean expanded) {
            super(in);
            this.remaining=remaining;
            this.expanded=expanded;
        }
        private int end() throws IOException {
            if (expanded && in.read()!=-1) throw new IOException("Archive exceeds expanded size limit");
            return -1;
        }
        @Override public int read() throws IOException {
            if (remaining==0) return end();
            int value=in.read();
            if (value>=0) remaining--;
            return value;
        }
        @Override public int read(byte[] data,int offset,int count)throws IOException {
            if (count==0) return 0;
            if (remaining==0) return end();
            int n=in.read(data,offset,(int)Math.min(count,remaining));
            if(n>0) remaining-=n;
            return n;
        }
    }
    private record Verified(DataInputStream in,DigestInputStream raw,byte[] expected) implements Closeable {
        void finish() throws IOException {
            if (in.read()!=-1) throw new IOException("Trailing archive data");
            if (raw.read()!=-1 || !MessageDigest.isEqual(expected,raw.getMessageDigest().digest()))
                throw new IOException("Archive changed during restore");
        }
        public void close() throws IOException {in.close();}
    }
    private static Verified verifiedInput(FileInputStream file,long limit)throws IOException {
        long length=file.getChannel().size()-32;
        if (length<4 || limit<0) throw new IOException("Invalid archive length");
        var digest=new DigestInputStream(new Limited(file,length,false),sha());
        if (digest.transferTo(OutputStream.nullOutputStream())!=length) throw new EOFException("Truncated archive");
        byte[] expected=digest.getMessageDigest().digest();
        if(!MessageDigest.isEqual(expected,file.readNBytes(32)) || file.read()!=-1)
            throw new IOException("Archive checksum mismatch");
        file.getChannel().position(0);
        var second=new DigestInputStream(new Limited(file,length,false),sha());
        var input = new BufferedInputStream(second,65536);
        input.mark(2);
        boolean gzip = input.read()==0x1f && input.read()==0x8b;
        input.reset();
        InputStream decoded=gzip ? new GZIPInputStream(input,65536) : input;
        var stream=new BufferedInputStream(new Limited(decoded,limit,true),65536);
        return new Verified(new DataInputStream(stream),second,expected);
    }

    record Recovery(long stagedBytes,long packedBytes,long finalBytes) {}
    static Recovery restore(Path archive,Path target)throws IOException {
        return restore(archive,target,Long.getLong("warehouse.archive.maxExpandedBytes",MAX_EXPANDED));
    }
    static Recovery restore(Path archive,Path target,long limit)throws IOException {
        if(!Files.notExists(target,LinkOption.NOFOLLOW_LINKS))throw new FileAlreadyExistsException(target.toString());
        var folder=Files.createTempDirectory(target.toAbsolutePath().getParent(),"warehouse-restore-");
        Path stage=folder.resolve("restored.mv");
        Path packed=folder.resolve("packed.mv");
        try(var file=new FileInputStream(archive.toFile());var verified=verifiedInput(file,limit)) {
            var in=verified.in();
            int format=in.readInt();
            if(format!=MAGIC && format!=LEGACY)throw new IOException("Unknown archive version");
            var world=new UUID(in.readLong(),in.readLong());long seq=in.readLong();boolean interrupted=flag(in);
            int n=in.readInt();if(n<0 || seq<0 || (seq==0 && n!=0))throw new IOException("Invalid manifest");
            Set<UUID> seen=new HashSet<>();
            boolean displaced=false;
            try(var store=MvWarehouseStore.createRestoreStage(stage,world)) {
                for(int i=0;i<n;i++) {
                    var owner=new UUID(in.readLong(),in.readLong());
                    if(!seen.add(owner))throw new IOException("Duplicate owner");
                    var metadata=Map.of(owner,new Bytes(bytes(in,MAX_FIELD)));
                    List<Change> changes=new ArrayList<>();long weight=0,last=0;
                    for(long id;(id=in.readLong())!=0;) {
                        if(id<=last)throw new IOException("Invalid row order");last=id;
                        long amount=in.readLong(),touched=in.readLong(),ordinal=in.readLong();
                        if(amount<=0 || ordinal<0)throw new IOException("Invalid archived balance");
                        var balance=new Balance(amount,touched,ordinal);
                        boolean define=format==LEGACY || flag(in);
                        // Rows are strictly ordered within each owner. Earlier owners are
                        // committed, so a reference must already exist in the stage.
                        if (format==MAGIC && define==store.hasStagedVariant(id))
                            throw new IOException(define?"Duplicate variant definition":"Unknown variant reference");
                        Variant variant=define ? readVariant(in) : null;
                        if (variant!=null && variant.fingerprint()!=id) displaced=true;
                        changes.add(new Change(new Key(owner,id),variant,Balance.EMPTY,balance));
                        weight+=256L+(variant==null ? 0 : variant.weight());
                        if(weight>=2L<<20) {
                            store.commit(store.sequence()+1,new Batch(changes,Map.of(),Set.of()));
                            changes.clear();weight=0;
                        }
                    }
                    store.commit(store.sequence()+1,new Batch(changes,metadata,Set.of()));
                }
                if (displaced && format==MAGIC) {
                    int tag=in.read();
                    if (tag==PROBES) {
                        for(long slot;(slot=in.readLong())!=0;) store.restoreProbe(slot,readVariant(in));
                    } else if(tag!=-1) throw new IOException("Invalid probe section");
                }
                verified.finish();
                store.buildRestoredIndexes(folder);
                store.finishRestore(seq);
                if(interrupted)store.abort();
            }
            MvWarehouseStore.Space space;
            try(var check=MvWarehouseStore.inspect(stage);var view=check.snapshot()) {
                space=check.space(false);
                if(seq != view.sequence() || !seen.equals(view.owners()) || !world.equals(check.world()) || interrupted!=check.interrupted())throw new IOException("Restore verification failed");
                if (displaced) check.verifyRestoredProbes();
                for(UUID owner:seen) {
                    var rows=view.entries(owner,0);
                    while(rows.hasNext()) {
                        var row=rows.next();var v=view.variant(row.key().id());
                        if(v==null || (v.fingerprint()!=row.key().id() && view.resolve(v)!=row.key().id()))
                            throw new IOException("Invalid restored identity");
                    }
                }
            }
            Path publish=stage;
            long stagedBytes=Files.size(stage), packedBytes=-1;
            if (!interrupted && space.shouldPackStage()
                    && Files.getFileStore(folder).getUsableSpace() >= stagedBytes) {
                MvWarehouseStore.pack(stage,packed);
                packedBytes=Files.size(packed);
                if (packedBytes<stagedBytes) publish=packed;
            }
            long finalBytes=Files.size(publish);
            Files.move(publish,target);
            System.out.printf("Recovered copy world=%s sourceSequence=%d interrupted=%s stagedBytes=%d packedBytes=%d finalBytes=%d%n",
                    world,seq,interrupted,stagedBytes,packedBytes,finalBytes);
            return new Recovery(stagedBytes,packedBytes,finalBytes);
        } finally {
            Files.deleteIfExists(packed);
            Files.deleteIfExists(stage);
            Files.deleteIfExists(folder);
        }
    }
}
