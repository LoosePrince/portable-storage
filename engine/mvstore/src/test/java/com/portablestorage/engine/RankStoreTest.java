package com.portablestorage.engine;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.ByteBuffer;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class RankStoreTest {
    private static byte[] key(long id, int bytes) {
        return ByteBuffer.allocate(bytes).putLong(id).putLong(bytes-8,id).array();
    }

    @Test void mergeSpilledRunsAndApplyDeltas() {
        try (var store = new RankStore(); var index = store.create()) {
            for (int i=0; i<65536; i++) index.collect(key((i*7919)&65535,144));
            index.finish(()->{});
            for (int i=0;i<65536;i+=64) {
                long[] page=index.window(i,64);
                assertEquals(64,page.length);
                for (int j=0;j<64;j++) assertEquals(i+j,page[j]);
            }
            assertThrows(IllegalArgumentException.class, () -> index.add(key(12345,144),54321));
            index.remove(key(12345,144));
            index.add(key(65536,144),65536);
            assertArrayEquals(new long[]{12344,12346},index.window(12344,2));
            assertArrayEquals(new long[]{65536},index.window(65535,2));
        }
    }

    @Test void cancelMergeAndReuseStoreWithLargeKey() {
        try (var store = new RankStore()) {
            try (var cancelled = store.create()) {
                for (int i=0;i<4096;i++) cancelled.collect(key(i,1120));
                assertThrows(CancellationException.class,()->cancelled.finish(()->{throw new CancellationException();}));
            }
            try (var mixed = store.create()) {
                mixed.collect(key(3,16));
                mixed.collect(key(2,70000));
                mixed.collect(key(1,16));
                mixed.finish(()->{});
                assertArrayEquals(new long[]{1,2,3},mixed.window(0,3));
            }
        }
    }
}
