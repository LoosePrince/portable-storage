package com.portablestorage.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.portablestorage.storage.core.UnifiedWarehouseStorage;
import com.portablestorage.storage.key.WarehouseStackKey;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;

/**
 * 事务撤销日志的契约。
 *
 * <p>它是“用改动量代替仓库规模”的关键：只要这里记错一个 key，回滚就会让玩家丢物品或凭空多物品。
 */
class UnifiedWarehouseUndoLogTest {
    @Test
    void rollbackRestoresExactPriorAmounts() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        WarehouseStackKey a = new TestKey("item", "a");
        WarehouseStackKey b = new TestKey("item", "b");
        storage.insert(a, 10, false);
        storage.insert(b, 3, false);

        storage.beginUndoLog();
        storage.extract(a, 4, false);
        storage.insert(b, 100, false);
        storage.endUndoLog(true);

        assertEquals(10, storage.getAmount(a));
        assertEquals(3, storage.getAmount(b));
    }

    @Test
    void rollbackRemovesKeysThatDidNotExistBefore() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        WarehouseStackKey fresh = new TestKey("item", "fresh");

        storage.beginUndoLog();
        storage.insert(fresh, 64, false);
        storage.endUndoLog(true);

        assertEquals(0, storage.getAmount(fresh));
        assertFalse(storage.snapshot().containsKey(fresh));
        assertFalse(storage.getSlotIndexSnapshot().containsKey(fresh),
                "回滚必须同时清理索引，否则会残留不可见的幽灵槽位");
    }

    @Test
    void rollbackRestoresKeysThatWereFullyRemoved() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        WarehouseStackKey a = new TestKey("item", "a");
        storage.insert(a, 5, false);

        storage.beginUndoLog();
        storage.extract(a, Long.MAX_VALUE, false);
        storage.endUndoLog(true);

        assertEquals(5, storage.getAmount(a));
        assertTrue(storage.getSlotIndexSnapshot().containsKey(a));
        assertEquals(1, storage.getTypeCount("item"));
    }

    @Test
    void sameKeyTouchedTwiceRollsBackToTheValueBeforeTheTransaction() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        WarehouseStackKey a = new TestKey("item", "a");
        storage.insert(a, 10, false);

        storage.beginUndoLog();
        storage.extract(a, 4, false); // 10 -> 6
        storage.insert(a, 1, false);  // 6 -> 7
        storage.extract(a, 2, false); // 7 -> 5
        storage.endUndoLog(true);

        // 关键点：回滚目标是“事务开始前”的 10，而不是某一步的中间值。
        assertEquals(10, storage.getAmount(a));
    }

    @Test
    void commitDiscardsTheLogWithoutRollingBack() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        WarehouseStackKey a = new TestKey("item", "a");

        storage.beginUndoLog();
        storage.insert(a, 8, false);
        storage.endUndoLog(false);

        assertEquals(8, storage.getAmount(a));
    }

    @Test
    void endWithoutBeginIsHarmless() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        assertNull(storage.endUndoLog(true));
        assertNull(storage.endUndoLog(false));
    }

    @Test
    void nestedBeginReusesOuterRecording() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        WarehouseStackKey a = new TestKey("item", "a");
        storage.insert(a, 1, false);

        assertTrue(storage.beginUndoLog());
        assertFalse(storage.beginUndoLog(), "嵌套层不应重新开始录制");
        storage.insert(a, 4, false);
        // 内层的 end 由外层负责：它拿到 null，不能自行回滚。
        assertNull(storage.endUndoLog(true));
        assertEquals(5, storage.getAmount(a));

        storage.endUndoLog(true);
        assertEquals(1, storage.getAmount(a));
    }

    @Test
    void recordingIsNotActiveAfterEndingSoLaterWritesAreUntouched() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        WarehouseStackKey a = new TestKey("item", "a");
        storage.beginUndoLog();
        storage.insert(a, 2, false);
        storage.endUndoLog(false);

        storage.insert(a, 10, false);
        // 事务结束后不应再有录制状态；即便调用 end，也不能把后续写入回滚掉。
        assertNull(storage.endUndoLog(true));
        assertEquals(12, storage.getAmount(a));
    }

    @Test
    void replaceAllDuringRecordingCanStillBeRolledBack() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        WarehouseStackKey a = new TestKey("item", "a");
        WarehouseStackKey b = new TestKey("item", "b");
        storage.insert(a, 10, false);

        storage.beginUndoLog();
        Map<WarehouseStackKey, Long> next = new LinkedHashMap<>();
        next.put(b, 7L);
        storage.replaceAll(next, Map.of());
        storage.endUndoLog(true);

        assertEquals(10, storage.getAmount(a));
        assertEquals(0, storage.getAmount(b));
    }

    @Test
    void undoLogSizeIsBoundedByDistinctKeysNotByWriteCount() {
        UnifiedWarehouseStorage storage = new UnifiedWarehouseStorage(__ -> {
        });
        WarehouseStackKey a = new TestKey("item", "a");

        storage.beginUndoLog();
        for (int i = 0; i < 1000; i++) {
            storage.insert(a, 1, false);
        }
        Map<WarehouseStackKey, Long> journal = storage.endUndoLog(false);

        assertNotNull(journal);
        // 同一个 key 无论写多少次都只占一条：这正是它不会退化成整表快照的原因。
        assertEquals(1, journal.size());
    }

    private record TestKey(String typeId, String id) implements WarehouseStackKey {
        @Override
        public CompoundTag toNbt(HolderLookup.Provider registries) {
            CompoundTag tag = new CompoundTag();
            tag.putString("type", typeId);
            tag.putString("id", id);
            return tag;
        }
    }
}
