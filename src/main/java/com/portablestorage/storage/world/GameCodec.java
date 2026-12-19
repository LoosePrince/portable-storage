package com.portablestorage.storage.world;

import com.portablestorage.engine.Stock.*;
import com.portablestorage.storage.key.*;
import java.io.*;
import java.util.*;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

/** This codec runs on the game thread. Database workers see only immutable bytes and text. */
public final class GameCodec {
    private final HolderLookup.Provider registry;
    public GameCodec(HolderLookup.Provider registry) { this.registry=registry; }

    public Variant encode(ItemWarehouseKey key) {
        ItemStack stack=key.toStack();
        var ops=registry.createSerializationContext(NbtOps.INSTANCE);
        CompoundTag root=new CompoundTag();
        root.putString("type",WarehouseStackKey.TYPE_ITEM);
        root.put("stack",ItemStack.CODEC.encodeStart(ops,stack).getOrThrow());
        var lore=stack.get(DataComponents.LORE);
        return new Variant(Kind.ITEM,BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(),stack.getHoverName().getString(),
                lore==null?List.of():lore.lines().stream().map(Component::getString).toList(),bytes(root),
                SharedConstants.getCurrentVersion().dataVersion().version(),stack.has(DataComponents.FOOD));
    }
    public ItemWarehouseKey decode(Variant value) {
        var compound=tag(value.payload());
        ItemStack stack=ItemStack.CODEC.parse(registry.createSerializationContext(NbtOps.INSTANCE),compound.get("stack")).getOrThrow();
        if(stack.isEmpty() || !BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(value.item()))
            throw new IllegalStateException("Unrecognized warehouse item "+value.item());
        return new ItemWarehouseKey(stack);
    }
    public static Bytes bytes(CompoundTag tag) {
        try {
            var buffer=new ByteArrayOutputStream();
            write(tag,new DataOutputStream(buffer));
            return new Bytes(buffer.toByteArray());
        } catch(IOException error) {throw new UncheckedIOException(error);}
    }
    private static void write(Tag tag,DataOutput out) throws IOException {
        if(tag instanceof CompoundTag compound) {
            String[] names=compound.keySet().toArray(String[]::new);Arrays.sort(names);
            for(String name:names){
                Tag child=Objects.requireNonNull(compound.get(name));
                out.writeByte(child.getId());out.writeUTF(name);write(child,out);
            }
            out.writeByte(Tag.TAG_END);
        } else if(tag instanceof ListTag list && !list.isEmpty()) {
            byte type=list.get(0).getId();
            for(Tag child:list) if(child.getId()!=type) { list.write(out);return; }
            out.writeByte(type);out.writeInt(list.size());
            for(Tag child:list)write(child,out);
        } else tag.write(out);
    }
    public static CompoundTag tag(Bytes bytes) {
        try(var input=new DataInputStream(new ByteArrayInputStream(bytes.copy()))) {
            CompoundTag tag=CompoundTag.TYPE.load(input,NbtAccounter.create(128L<<20));
            if(input.available()!=0)throw new IOException("Trailing warehouse data");
            return tag;
        } catch(IOException error){throw new UncheckedIOException(error);}
    }
}
