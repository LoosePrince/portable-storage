package com.portablestorage.engine.query;

import java.util.*;
import java.util.function.IntFunction;

/** One compiled query per view. Pinyin states are matched lengths, never pronunciation combinations. */
public final class TextSearch {
    private final String term, latin;
    private final boolean start,end;
    private final IntFunction<String[]> readings;
    private final Map<Integer,String[]> cache=new HashMap<>();
    private final BitSet a=new BitSet(), b=new BitSet();
    public TextSearch(String query,IntFunction<String[]> readings) {
        this.readings=readings;
        String text=query.strip().toLowerCase(Locale.ROOT);
        start=text.startsWith("!"); end=text.endsWith("!");
        term=text.substring(start?1:0,Math.max(start?1:0,text.length()-(end?1:0)));
        latin=term.replace(" ","");
    }
    public String literal() { return term; }
    public boolean matches(String item,String name,List<String> lore) {
        if(term.isEmpty() || field(item) || field(name))return true;
        for(String line:lore)if(field(line))return true;
        return false;
    }
    /** Match ASCII fields in place. Unicode case folding and pinyin use the full text matcher. */
    public boolean field(java.nio.ByteBuffer input, int offset, int length) {
        if (term.isEmpty()) return true;
        for (int i=0; i<length; i++) {
            if (input.get(offset+i) < 0) {
                var slice = input.slice(offset,length);
                return field(java.nio.charset.StandardCharsets.UTF_8.decode(slice).toString());
            }
        }
        int last = length-term.length();
        if (last < 0 || (start && end && last != 0)) return false;
        int stop = start ? 0 : last;
        for (int first=end ? last : 0; first<=stop; first++) {
            int j = 0;
            while (j < term.length()) {
                int c = input.get(offset + first + j);
                if (c >= 'A' && c <= 'Z') c += 'a' - 'A';
                if (c != term.charAt(j)) break;
                j++;
            }
            if (j == term.length()) return true;
        }
        return false;
    }
    public boolean field(String field) {
        if (term.isEmpty()) return true;
        String s=field.toLowerCase(Locale.ROOT);
        if(start)return end?s.equals(term):s.startsWith(term);
        if(end)return s.endsWith(term);
        if(s.contains(term))return true;
        if(readings==null || latin.isEmpty())return false;
        int first = 0;
        while (first<s.length() && s.charAt(first)<128) first++;
        if (first==s.length())return false;
        BitSet prev=a,next=b;
        prev.clear();
        for(int p=0;p<s.length();) {
            int cp=s.codePointAt(p);p+=Character.charCount(cp);
            String[] alternatives=cache.computeIfAbsent(cp,c->{
                String[] values=c<128?null:readings.apply(c);
                return values==null || values.length==0?new String[]{Character.toString(c)}:values;
            });
            prev.set(0);next.clear();
            for(int pos=prev.nextSetBit(0);pos>=0;pos=prev.nextSetBit(pos+1)) {
                for(String word:alternatives) {
                    for(int j=0;j<word.length() && word.charAt(j)==latin.charAt(pos+j);j++) {
                        if(pos+j+1==latin.length())return true;
                        next.set(pos+j+1);
                    }
                }
            }
            BitSet swap=prev;prev=next;next=swap;
        }
        return false;
    }
}
