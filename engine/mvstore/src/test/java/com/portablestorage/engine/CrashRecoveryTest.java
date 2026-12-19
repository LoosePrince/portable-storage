package com.portablestorage.engine;

import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.query.SortKey;
import org.h2.mvstore.MVStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class CrashRecoveryTest {
    @TempDir Path root;

    /** Only launched in a dedicated child VM, with a new database in the test directory. */
    public static final class Writer {
        static final UUID OWNER=new UUID(3,4);
        static final Variant ITEM=new Variant(Kind.ITEM,"test:crash","test",List.of(),new Bytes(new byte[]{1}),1,true);
        static final Key KEY=new Key(OWNER,ITEM.fingerprint());
        public static void main(String[] args) throws Exception {
            var store=MvWarehouseStore.open(Path.of(args[0]),UUID.fromString(args[1]));
            int batches=Integer.parseInt(args[2]);
            var before=Balance.EMPTY;
            for(int i=1;i<=batches;i++) {
                var next=new Balance(i,i,1);
                store.commit(i,new Batch(List.of(new Change(KEY,ITEM,before,next)),
                        Map.of(OWNER,new Bytes(new byte[]{(byte)i})),Set.of()));
                before=next;
                if(i==16) Thread.sleep(store.space(false).retentionMs()+50L);
            }
            // Deliberately bypass finally, shutdown hooks, store.abort and store.close.
            Runtime.getRuntime().halt(73);
        }
    }

    @Test void sessionMarkerAndFsyncedBatchesSurviveAbruptVmExit() throws Exception {
        var paths=new LinkedHashSet<String>();
        for(var cls:List.of(Writer.class,MvWarehouseStore.class,Stock.class,SortKey.class,MVStore.class)) {
            paths.add(Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        }
        for(int batches:new int[]{0,49}) {
            var world=UUID.randomUUID();
            var file=root.resolve("session-"+batches+".mv");
            try(var created=MvWarehouseStore.create(file,world)) { assertEquals(0,created.sequence()); }
            var log=root.resolve("child-"+batches+".log");
            var child=new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),"-Xmx128m",
                    "-cp",String.join(File.pathSeparator,paths),Writer.class.getName(),file.toString(),world.toString(),
                    Integer.toString(batches)).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertTrue(child.waitFor(45,TimeUnit.SECONDS),"Child VM failed to exit");
                assertEquals(73,child.exitValue(),()->readLog(log));
            } finally {
                if(child.isAlive()) child.destroyForcibly().waitFor();
            }
            try(var check=MvWarehouseStore.inspect(file);var view=check.snapshot()) {
                assertEquals(world,check.world());
                assertTrue(check.interrupted());
                assertEquals(batches,view.sequence());
                assertEquals(batches,view.balance(Writer.KEY).amount());
                if(batches!=0) {
                    assertEquals(Writer.ITEM,view.variant(Writer.KEY.id()));
                    assertArrayEquals(new byte[]{(byte)batches},view.metadata(Writer.OWNER).copy());
                    assertArrayEquals(new long[]{Writer.KEY.id()},view.byAmount(Writer.OWNER,0,10).ids());
                }
            }
            assertThrows(IllegalStateException.class,()->MvWarehouseStore.open(file,world));
        }
    }

    private static String readLog(Path log) {
        try {return Files.readString(log);}
        catch (java.io.IOException e) {return e.toString();}
    }
}
