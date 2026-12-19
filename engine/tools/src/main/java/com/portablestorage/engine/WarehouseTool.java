package com.portablestorage.engine;

import java.nio.file.*;
import java.math.BigInteger;

public final class WarehouseTool {
    public static void main(String[] args)throws Exception {
        if(args.length==3 && args[0].equals("soak")) {
            new Soak(Integer.parseInt(args[1])).run(Integer.parseInt(args[2]));
        } else if(args.length==3 && args[0].equals("bench")) {
            Benchmark.run(Integer.parseInt(args[1]),Integer.parseInt(args[2]));
        } else if(args.length==2 && args[0].equals("check")) {
            try(var store=MvWarehouseStore.inspect(Path.of(args[1]));var view=store.snapshot()) {
                System.out.printf("world=%s sequence=%d interrupted=%s%n",store.world(),view.sequence(),store.interrupted());
                for(var owner:view.owners()) {
                    long count=0;
                    BigInteger total=BigInteger.ZERO;
                    var rows=view.entries(owner,0);
                    while(rows.hasNext()) {
                        var row=rows.next();
                        var v=view.variant(row.key().id());
                        if(v==null || view.resolve(v)!=row.key().id() || row.balance().amount()<=0)
                            throw new IllegalStateException("Invalid row "+row.key());
                        count++;
                        total=total.add(BigInteger.valueOf(row.balance().amount()));
                    }
                    System.out.printf("owner=%s rows=%d amount=%s metadataBytes=%d%n",owner,count,total,view.metadata(owner).length());
                }
            }
        } else if(args.length==2 && args[0].equals("space")) {
            try (var store=MvWarehouseStore.inspect(Path.of(args[1]))) {
                Benchmark.space("offline",store,true);
            }
        } else if(args.length==3 && args[0].equals("pack")) {
            Path source=Path.of(args[1]), target=Path.of(args[2]);
            MvWarehouseStore.pack(source,target);
            System.out.printf("Verified copy sourceBytes=%d packedBytes=%d%n",Files.size(source),Files.size(target));
        } else if(args.length==3 && args[0].equals("export")) {
            Archive.export(Path.of(args[1]),Path.of(args[2]));
        } else if(args.length==3 && args[0].equals("restore")) {
            Archive.restore(Path.of(args[1]),Path.of(args[2]));
        } else throw new IllegalArgumentException("check DB | space DB | pack DB NEW_DB | export DB ARCHIVE | restore ARCHIVE NEW_DB | bench ROWS ITERATIONS | soak ROWS_PER_OWNER SECONDS");
    }
}
