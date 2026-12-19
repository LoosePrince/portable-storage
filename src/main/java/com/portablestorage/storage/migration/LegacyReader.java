package com.portablestorage.storage.migration;

import com.portablestorage.storage.key.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.*;

/** Read the named SavedData envelope. Never materialize a whole inventory or its binary array. */
public final class LegacyReader {
    public interface Sink {
        void begin(UUID owner, CompoundTag metadata) throws IOException;
        void entry(WarehouseStackKey key,long amount,long touched,boolean pinned) throws IOException;
        void end() throws IOException;
    }
    private static final long RECORD_LIMIT=128L<<20;
    private final HolderLookup.Provider registries;
    private final Sink sink;
    private final DataInputStream in;
    private final Set<UUID> seen=new HashSet<>();
    private boolean envelope, warehouses;
    private LegacyReader(DataInputStream in,HolderLookup.Provider registries,Sink sink) {
        this.in=in; this.registries=registries; this.sink=sink;
    }
    public static void read(Path source,HolderLookup.Provider registries,Sink sink) throws IOException {
        try(var raw=new BufferedInputStream(Files.newInputStream(source))) {
            raw.mark(2);
            boolean gzip=raw.read()==31 && raw.read()==139;
            raw.reset();
            try(var input=new DataInputStream(new BufferedInputStream(new Limited(gzip?new GZIPInputStream(raw):raw,64L<<30)))) {
                var reader=new LegacyReader(input,registries,sink);
                require(input.readByte()==Tag.TAG_COMPOUND,"Invalid SavedData root");
                input.readUTF();
                reader.fields((type,name)->{
                    if(name.equals("data")) {
                        require(type==Tag.TAG_COMPOUND,"Invalid SavedData payload");
                        reader.envelope=true;
                        reader.fields(reader::root);
                    } else reader.skip(type);
                });
                require(reader.envelope && reader.warehouses,"Missing legacy warehouses");
                require(input.read()==-1,"Trailing SavedData bytes");
            }
        } catch(RuntimeException e) {throw new IOException("Invalid legacy warehouse",e);}
    }
    private interface Field {void accept(int type,String name)throws IOException;}
    private void fields(Field field)throws IOException {
        Set<String> names=new HashSet<>();
        for(int type;(type=in.readUnsignedByte())!=Tag.TAG_END;) {
            String name=in.readUTF();
            require(names.size()<4096 && names.add(name),"Invalid or repeated field "+name);
            field.accept(type,name);
        }
    }
    private void skip(int type)throws IOException {TagTypes.getType(type).skip(in,NbtAccounter.create(RECORD_LIMIT));}
    private void root(int type,String name)throws IOException {
        if(name.equals("portablestorage_schema_version")) {
            require(type==Tag.TAG_INT && in.readInt()==1,"Unsupported legacy world schema");
        } else if(name.equals("warehouses")) {
            require(type==Tag.TAG_LIST,"Invalid warehouse list");
            warehouses=true;
            int n=count(in);
            for(int i=0;i<n;i++) owner();
        } else skip(type);
    }
    private static int count(DataInputStream input)throws IOException {
        int type=input.readUnsignedByte(), count=input.readInt();
        require(count>=0 && (type==Tag.TAG_COMPOUND || (count==0 && type==0)),"Invalid compound list");
        return count;
    }
    private void owner()throws IOException {
        Path spool=Files.createTempFile("warehouse-owner-",".nbt");
        try {
            var meta=new CompoundTag();
            var identity=new CompoundTag();
            var listNames=new HashSet<String>();
            var quota=NbtAccounter.create(RECORD_LIMIT);
            try(var out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(spool)))) {
                fields((type,name)->{
                    if(name.equals("id")) {
                        require(type==Tag.TAG_STRING,"Invalid owner id");
                        identity.putString(name,in.readUTF());
                    } else if(name.equals("data")) {
                        require(type==Tag.TAG_COMPOUND,"Invalid owner data");
                        identity.putBoolean(name,true);
                        fields((field,key)->{
                            if(Set.of("unified_storage","storage","fluids").contains(key)) {
                                listNames.add(key);
                                out.writeUTF(key);
                                if(field==Tag.TAG_BYTE_ARRAY && key.equals("unified_storage")) {
                                    int length=in.readInt();
                                    require(length>=5,"Invalid binary length");
                                    var slice=new Limited(in,length);
                                    spoolList(new DataInputStream(slice),out);
                                    require(slice.remaining==0,"Invalid binary tail");
                                } else {
                                    require(field==Tag.TAG_LIST,"Invalid inventory field "+key);
                                    spoolList(in,out);
                                }
                            } else meta.put(key,TagTypes.getType(field).load(in,quota));
                        });
                    } else skip(type);
                });
            }
            UUID id=UUID.fromString(identity.getString("id").orElseThrow());
            require(seen.add(id) && identity.contains("data"),"Missing or duplicate warehouse "+id);
            int version=meta.getInt("warehouse_schema_version").orElse(1);
            require(version==1 || version==2,"Unsupported warehouse version "+version);
            require(version==1 ? !listNames.contains("unified_storage") : listNames.equals(Set.of("unified_storage")),"Inconsistent storage version");
            sink.begin(id,meta);
            try(var rows=new DataInputStream(new BufferedInputStream(Files.newInputStream(spool)))) {
                for(int i=0;i<listNames.size();i++) {
                    String kind=rows.readUTF();
                    int n=rows.readInt();
                    for(int j=0;j<n;j++) {
                        try {entry(kind,CompoundTag.TYPE.load(rows,NbtAccounter.create(RECORD_LIMIT)));}
                        catch(RuntimeException e){throw new IOException("Invalid "+kind+" row "+j+" of "+id,e);}
                    }
                }
                require(rows.read()==-1,"Invalid owner spool");
            }
            sink.end();
        } finally {Files.deleteIfExists(spool);}
    }
    private static void spoolList(DataInputStream input,DataOutputStream output)throws IOException {
        int count=count(input);
        output.writeInt(count);
        for(int i=0;i<count;i++)CompoundTag.TYPE.load(input,NbtAccounter.create(RECORD_LIMIT)).write(output);
    }
    private void entry(String kind,CompoundTag record)throws IOException {
        boolean item=kind.equals("storage");
        long amount=record.getLong(item?"count":"amount").orElseThrow();
        require(amount>0,"Invalid legacy balance");
        if(item){
            record.putString("type",WarehouseStackKey.TYPE_ITEM);
            record.put("stack",record.getCompound("item").orElseThrow());
        } else if(kind.equals("fluids")) record.putString("type",WarehouseStackKey.TYPE_FLUID);
        var key=WarehouseStackKey.fromNbt(record,registries);
        sink.entry(key,amount,record.getLong(item?"lastUpdated":"lastTouched").orElse(0L),record.getBoolean("pinned").orElse(false));
    }
    private static void require(boolean valid,String message)throws IOException {if(!valid)throw new IOException(message);}
    private static final class Limited extends FilterInputStream {
        long remaining;
        Limited(InputStream input,long remaining){super(input);this.remaining=remaining;}
        @Override public int read()throws IOException {
            if(remaining==0)throw new EOFException("Legacy byte limit exceeded");
            int value=super.read();if(value>=0)remaining--;return value;
        }
        @Override public int read(byte[] b,int off,int len)throws IOException {
            if(remaining==0)throw new EOFException("Legacy byte limit exceeded");
            int n=super.read(b,off,(int)Math.min(remaining,len));if(n>0)remaining-=n;return n;
        }
        @Override public long skip(long n)throws IOException {long bytes=super.skip(Math.min(remaining,n));remaining-=bytes;return bytes;}
    }
}
