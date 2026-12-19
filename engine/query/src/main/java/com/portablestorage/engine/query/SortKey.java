package com.portablestorage.engine.query;

import java.io.ByteArrayOutputStream;
import java.util.Locale;
import java.math.BigInteger;

/** Unsigned binary ordering. Only the primary field is complemented on descending views. */
public final class SortKey {
    private SortKey() {}
    public static byte[] encode(int mode,boolean ascending,boolean pinned,BigInteger amount,long touched,
                                String item,String name,long ordinal,long id) {
        var out=new ByteArrayOutputStream(80);
        out.write(pinned?0:1);
        int mask=ascending?0:255;
        switch(mode) {
            case 0 -> {number(out,amount.shiftRight(64).longValueExact(),mask);number(out,amount.longValue(),mask);}
            case 1 -> text(out,name.toLowerCase(Locale.ROOT),mask);
            case 2 -> item(out,item,mask);
            case 3 -> number(out,touched^Long.MIN_VALUE,mask);
            default -> throw new IllegalArgumentException("Unknown sort mode");
        }
        if(mode!=2)item(out,item,0);
        number(out,ordinal,0);number(out,id,0);
        return out.toByteArray();
    }
    /** Length through the primary field. Equal-primary rows always use ascending tie breakers. */
    public static int primaryLength(int mode, byte[] key) {
        if (mode == 0) return 17;
        if (mode == 2) return key.length - 16;
        if (mode == 3) return 9;
        for (int i=1; i<key.length-16; i++) {
            int c = key[i] & 255;
            if (c == 0) return i+1;
            if (c == 128) i += 2;
        }
        throw new IllegalStateException("Missing display name terminator");
    }

    public static long amountId(byte[] sort) {
        return java.nio.ByteBuffer.wrap(sort).getLong(sort.length - Long.BYTES);
    }

    /** Compare just the item identifier between the 17-byte quantity prefix and the two trailing longs. */
    public static java.util.function.Predicate<byte[]> amountItemFilter(java.util.Set<String> items) {
        var keys = new java.util.TreeSet<byte[]>((a,b) -> java.util.Arrays.compareUnsigned(
                a, 17, a.length - 16, b, 17, b.length - 16));
        for (String id : items) keys.add(encode(0,false,false,BigInteger.ZERO,0,id,"",0,0));
        return keys::contains;
    }

    private static void item(ByteArrayOutputStream out,String id,int mask) {
        int colon=id.indexOf(':');
        text(out,id.substring(colon+1),mask);
        text(out,colon<0?"minecraft":id.substring(0,colon),mask);
    }
    private static void number(ByteArrayOutputStream out,long value,int mask) {
        for(int i=56;i>=0;i-=8)out.write((int)(value>>>i)^mask);
    }
    private static void text(ByteArrayOutputStream out,String value,int mask) {
        for(int i=0;i<value.length();i++) {
            int c=value.charAt(i);
            if(c<127)out.write((c+1)^mask);
            else {out.write(128^mask);out.write((c>>>8)^mask);out.write(c^mask);}
        }
        out.write(mask);
    }
}
