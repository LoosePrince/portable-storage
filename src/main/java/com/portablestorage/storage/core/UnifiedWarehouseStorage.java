package com.portablestorage.storage.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import com.portablestorage.storage.key.WarehouseStackKey;

/**
 * 仓库的唯一权威数据模型：{@code key -> 数量}。
 *
 * <p>这里刻意不保存 {@link net.minecraft.world.item.ItemStack}，只保存可比较的
 * {@link WarehouseStackKey}，因此一次存取只是对一张 Map 的读写，不会被“重建整张物品表”的
 * 成本拖垮。UI 层的 {@code WarehouseEntry} 列表只是由本类派生出的只读视图（见
 * {@code PlayerWarehouse#getStorageList()}），按需惰性生成。
 *
 * <p>索引说明：
 * <ul>
 *   <li>{@code typeBuckets}：按 key 类型（item/fluid/tool）分桶，用于 O(1) 的种类数限制检查。</li>
 *   <li>{@code slotIndex}：为每个 key 分配一个稳定的逻辑槽位号，用于调试统计与未来分页。</li>
 *   <li>{@code lastTouched}：每个 key 的最后修改时间（毫秒），驱动“按更新时间排序”与增量同步。</li>
 * </ul>
 */
public final class UnifiedWarehouseStorage {
    private final Map<WarehouseStackKey, Long> amountMap = new LinkedHashMap<>();
    private final Map<WarehouseStackKey, Long> lastTouched = new LinkedHashMap<>();
    private final Consumer<Void> onChanged;
    private final Map<String, Set<WarehouseStackKey>> typeBuckets = new LinkedHashMap<>();
    private final Map<WarehouseStackKey, Integer> slotIndex = new LinkedHashMap<>();
    private long nextSlot = 0;
    private long lastModified = 0;
    private boolean dirty;
    /**
     * 批量事务深度。仓库的一次用户操作通常会连续修改多个 key（例如一次快速移动扫过整组物品），
     * 如果没有批处理，每次修改都会触发一次 {@code onChanged}（UI 缓存失效 + 脏标记 + 同步调度）。
     * 用 {@link #batch(Runnable)} 把一整次操作合并成一次通知。
     */
    private int batchDepth;
    private boolean batchChanged;
    /**
     * 当前正在录制的撤销日志；非 {@code null} 时，每次写入都会记录该 key 的“旧值”。
     *
     * <p>为什么不是整表快照：仓库同一种物品在两次操作之间通常只改动个别 key，
     * 而整表快照的成本与仓库规模成正比（几千个 key 时每次操作都要复制一份）。
     * 记录“改过的 key + 旧值”后，回滚只需按日志逆序写回这几个 key，
     * 成本只与<b>改动量</b>成正比，与仓库规模无关。
     */
    private Map<WarehouseStackKey, Long> undoJournal;
    /** 录制嵌套深度：>1 表示当前调用处于内层，结束时不负责回滚。 */
    private int undoDepth;
    /**
     * 版本折叠深度。>0 时 {@link #onChanged()} 只记录“有变化”，不推进版本号也不通知；
     * 由最外层 {@link #withDeferredVersion} 一次性兑现。见该方法的说明。
     */
    private int deferredVersionDepth;
    private boolean deferredVersionPending;

    public UnifiedWarehouseStorage(Consumer<Void> onChanged) {
        this.onChanged = onChanged;
    }

    // ========== 撤销日志（供事务回滚使用）==========

    /**
     * 开始记录撤销日志。
     *
     * <p>嵌套调用直接复用外层日志，由最外层负责收尾。
     * 这样一次事务里再套一层 {@code batch} 也不会产生两份日志。
     *
     * @return {@code false} 表示当前已在录制中（嵌套）
     */
    public boolean beginUndoLog() {
        if (undoJournal != null) {
            undoDepth++;
            return false; // 嵌套：复用外层
        }
        undoJournal = new LinkedHashMap<>();
        undoDepth = 1;
        return true;
    }

    /**
     * 结束录制并返回撤销日志。
     *
     * @param rollback {@code true} 时把本次改动全部撤销
     * @return 本次的撤销日志；{@code null} 表示这是嵌套层、由外层负责。
     *         也可能返回空表（录制了但没有任何写入）
     */
    public Map<WarehouseStackKey, Long> endUndoLog(boolean rollback) {
        if (undoJournal == null) {
            return null;
        }
        if (undoDepth > 1) {
            // 嵌套层只负责退一层深度，日志与回滚由最外层决定。
            undoDepth--;
            return null;
        }
        Map<WarehouseStackKey, Long> journal = undoJournal;
        undoJournal = null;
        undoDepth = 0;
        if (rollback && !journal.isEmpty()) {
            applyUndo(journal);
        }
        return journal;
    }

    /** 把撤销日志逆序写回：每个 key 恢复到日志里记录的“首次写入前的值”（0 表示应删除）。 */
    private void applyUndo(Map<WarehouseStackKey, Long> journal) {
        // 用 batch 合并通知：回滚是原子的，不该让订阅者看到中间状态。
        batch(() -> {
            for (Map.Entry<WarehouseStackKey, Long> entry : journal.entrySet()) {
                WarehouseStackKey key = entry.getKey();
                long oldAmount = entry.getValue();
                if (oldAmount <= 0) {
                    amountMap.remove(key);
                    lastTouched.remove(key);
                    removeIndex(key);
                } else {
                    boolean existed = amountMap.containsKey(key);
                    amountMap.put(key, oldAmount);
                    if (!existed) {
                        addIndex(key);
                    }
                }
            }
        });
    }

    /**
     * 记录某个 key 在本次写入前的值。
     *
     * <p>同一个 key 在一次事务里被改多次时只记录<b>第一次</b>的旧值——回滚目标是事务开始时的状态，
     * 不是中间某一步。这正是用 {@link Map#putIfAbsent} 的原因。
     */
    private record Previous(long amount, long touched, Integer slot) {}
    private final java.util.ArrayDeque<Savepoint> savepoints = new java.util.ArrayDeque<>();

    public final class Savepoint implements Runnable {
        private final Map<WarehouseStackKey, Previous> before = new LinkedHashMap<>();
        private final long version = lastModified, next = nextSlot;
        private final boolean wasDirty = dirty, batched = batchChanged, deferred = deferredVersionPending;
        private boolean aborted;

        private Savepoint() {}
        @Override public void run() {
            if (savepoints.peek() != this || aborted) throw new IllegalStateException("Unbalanced rollback");
            aborted = true;
            before.forEach((key, old) -> {
                if (old.slot == null) {
                    amountMap.remove(key);
                    lastTouched.remove(key);
                    removeIndex(key);
                } else {
                    amountMap.put(key, old.amount);
                    lastTouched.put(key, old.touched);
                    addIndex(key, old.slot);
                }
            });
            lastModified = version;
            nextSlot = next;
            dirty = wasDirty;
            batchChanged = batched;
            deferredVersionPending = deferred;
        }
    }

    public Savepoint openSavepoint() {
        Savepoint point = new Savepoint();
        savepoints.push(point);
        return point;
    }

    public boolean releaseSavepoint(Runnable point) {
        if (savepoints.peek() != point) throw new IllegalStateException("Unbalanced savepoint");
        Savepoint frame = savepoints.pop();
        if (!frame.aborted && !savepoints.isEmpty()) frame.before.forEach(savepoints.peek().before::putIfAbsent);
        return frame.aborted;
    }

    private void recordUndo(WarehouseStackKey key) {
        if (!savepoints.isEmpty()) {
            savepoints.peek().before.computeIfAbsent(key, k -> new Previous(getAmount(k), getLastTouched(k), slotIndex.get(k)));
        }
        if (undoJournal == null) {
            return;
        }
        // 同一个 key 在一次事务里被改多次时只记第一次的旧值：回滚目标是事务开始时的状态。
        // 日志条目数上限天然不超过“仓库里的 key 数”，因此不可能比整表快照更占内存。
        undoJournal.putIfAbsent(key, amountMap.getOrDefault(key, 0L));
    }

    public long insert(WarehouseStackKey key, long amount, boolean simulate) {
        if (key == null || amount <= 0) {
            return 0;
        }
        amount = Math.min(amount, Long.MAX_VALUE - getAmount(key));
        if (simulate || amount == 0) {
            return amount;
        }

        recordUndo(key);
        boolean existed = amountMap.containsKey(key);
        amountMap.put(key, amountMap.getOrDefault(key, 0L) + amount);
        if (!existed) {
            addIndex(key);
        }
        lastTouched.put(key, System.currentTimeMillis());
        onChanged();
        return amount;
    }

    public long extract(WarehouseStackKey key, long amount, boolean simulate) {
        if (key == null || amount <= 0) {
            return 0;
        }
        long current = amountMap.getOrDefault(key, 0L);
        long extracted = Math.min(current, amount);
        if (!simulate && extracted > 0) {
            recordUndo(key);
            long next = current - extracted;
            if (next > 0) {
                amountMap.put(key, next);
                lastTouched.put(key, System.currentTimeMillis());
            } else {
                amountMap.remove(key);
                lastTouched.remove(key);
                removeIndex(key);
            }
            onChanged();
        }
        return extracted;
    }

    public long getAmount(WarehouseStackKey key) {
        return amountMap.getOrDefault(key, 0L);
    }

    /** 只读实时视图，避免为渲染/同步路径复制整张表。调用方不得修改返回的 Map。 */
    public Map<WarehouseStackKey, Long> view() {
        return Collections.unmodifiableMap(amountMap);
    }

    public Map<WarehouseStackKey, Long> snapshot() {
        return new LinkedHashMap<>(amountMap);
    }

    /**
     * 只读遍历当前所有条目（不复制 Map）。
     *
     * <p>存档写盘用：百万条时把整张表复制一份没有意义，遍历期间也禁止修改仓库
     * （写盘发生在保存窗口内，主线程此时不会改数据）。
     */
    public java.util.Set<Map.Entry<WarehouseStackKey, Long>> entryView() {
        return Collections.unmodifiableMap(amountMap).entrySet();
    }

    /** 条目数（O(1)）。 */
    public int size() {
        return amountMap.size();
    }

    public void replaceAll(Map<WarehouseStackKey, Long> newData) {
        replaceAll(newData, Map.of());
    }

    /**
     * 整表替换。
     *
     * @param newData     新数据
     * @param touchedData 已知的最后修改时间；未提供的 key 记为当前时间（例如新加入的 key）。
     *                    从存档加载时应传入持久化时间，避免“按更新时间排序”在重登录后全部变成“刚刚”。
     */
    public void replaceAll(Map<WarehouseStackKey, Long> newData, Map<WarehouseStackKey, Long> touchedData) {
        // 整表替换会改动所有 key：若有录制中的事务，必须把“旧表里有的”和“新表里才出现的”
        // 都记入日志。只记旧表会漏掉新增 key —— 回滚后它们会残留，等于凭空多出物品。
        if (undoJournal != null || !savepoints.isEmpty()) {
            for (WarehouseStackKey key : amountMap.keySet()) {
                recordUndo(key);
            }
            for (WarehouseStackKey key : newData.keySet()) {
                recordUndo(key); // 尚不存在 -> 记为 0，回滚时删除
            }
        }
        Map<WarehouseStackKey, Long> previousTouched = new LinkedHashMap<>(lastTouched);
        amountMap.clear();
        amountMap.putAll(newData);
        lastTouched.clear();
        long now = System.currentTimeMillis();
        for (WarehouseStackKey key : amountMap.keySet()) {
            Long known = touchedData == null ? null : touchedData.get(key);
            if (known == null) {
                known = previousTouched.get(key);
            }
            lastTouched.put(key, known == null ? now : known);
        }
        rebuildIndexes();
        onChanged();
    }

    public void clear() {
        if (amountMap.isEmpty()) {
            return;
        }
        for (WarehouseStackKey key : amountMap.keySet()) {
            recordUndo(key); // 录制中的事务必须能回滚这次清空
        }
        amountMap.clear();
        lastTouched.clear();
        rebuildIndexes();
        onChanged();
    }

    public boolean isEmpty() {
        return amountMap.isEmpty();
    }

    public boolean isDirty() {
        return dirty;
    }

    public long getLastModified() {
        return lastModified;
    }

    public long getLastTouched(WarehouseStackKey key) {
        return lastTouched.getOrDefault(key, 0L);
    }

    public Map<String, Set<WarehouseStackKey>> getTypeBucketsSnapshot() {
        Map<String, Set<WarehouseStackKey>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Set<WarehouseStackKey>> entry : typeBuckets.entrySet()) {
            copy.put(entry.getKey(), new LinkedHashSet<>(entry.getValue()));
        }
        return copy;
    }

    public int getTypeCount(String typeId) {
        Set<WarehouseStackKey> bucket = typeBuckets.get(typeId);
        return bucket == null ? 0 : bucket.size();
    }

    /**
     * 按类型分桶的只读实时视图（不复制）。用于只关心少量 key（如工具槽位）的查询，
     * 避免为一次查找而复制整张仓库表。
     */
    public Set<WarehouseStackKey> getTypeBucketView(String typeId) {
        Set<WarehouseStackKey> bucket = typeBuckets.get(typeId);
        return bucket == null ? Collections.emptySet() : Collections.unmodifiableSet(bucket);
    }

    public Map<WarehouseStackKey, Integer> getSlotIndexSnapshot() {
        return new LinkedHashMap<>(slotIndex);
    }

    /** 逻辑槽位的只读实时视图（不复制）。 */
    public Map<WarehouseStackKey, Integer> slotIndexView() {
        return Collections.unmodifiableMap(slotIndex);
    }

    public void clearDirty() {
        this.dirty = false;
    }

    private void rebuildIndexes() {
        Map<WarehouseStackKey, Integer> previousSlotMap = new LinkedHashMap<>(slotIndex);
        typeBuckets.clear();
        slotIndex.clear();
        for (WarehouseStackKey key : amountMap.keySet()) {
            addIndex(key, previousSlotMap.get(key));
        }
    }

    private void addIndex(WarehouseStackKey key) {
        addIndex(key, slotIndex.get(key));
    }

    private void addIndex(WarehouseStackKey key, Integer preferredSlot) {
        typeBuckets.computeIfAbsent(key.typeId(), __ -> new LinkedHashSet<>()).add(key);
        if (preferredSlot != null) {
            slotIndex.put(key, preferredSlot);
        } else {
            slotIndex.put(key, (int) nextSlot++);
        }
    }

    private void removeIndex(WarehouseStackKey key) {
        Set<WarehouseStackKey> bucket = typeBuckets.get(key.typeId());
        if (bucket != null) {
            bucket.remove(key);
            if (bucket.isEmpty()) {
                typeBuckets.remove(key.typeId());
            }
        }
        slotIndex.remove(key);
    }

    /**
     * 把一整次用户操作产生的多次改动合并为“一次版本号推进 + 一次通知”。
     * 注意：版本号仍按操作粒度递增，因此内层读取 {@code getLastModified()} 的缓存逻辑不会被破坏。
     *
     * @return 本次操作是否真的有数据变化。调用方据此决定要不要标脏/排同步，
     *         避免“点了个没实际效果的槽位”也触发一次全量会话
     */
    public boolean batch(Runnable action) {
        if (action == null) {
            return false;
        }
        batchDepth++;
        try {
            action.run();
            if (batchDepth != 1) {
                return false; // 嵌套批处理：由最外层统一通知
            }
            if (!batchChanged) {
                return false;
            }
            batchChanged = false;
            flushChanged();
            return true;
        } finally {
            // 注意：这里只做深度回退。绝不能从 finally 里 return，否则会吞掉 action 抛出的异常。
            batchDepth--;
        }
    }

    private void onChanged() {
        this.dirty = true;
        if (!savepoints.isEmpty()) { lastModified++; return; }
        if (deferredVersionDepth > 0) {
            // 大批量写入（百万级调试数据）期间的版本折叠：
            // 每次写入都推进版本号会让“按版本判断缓存是否过期”的读取路径每批都重排整座仓库。
            // 这里只记“有变化”，版本号与通知留到最外层结束时一次性兑现。
            deferredVersionPending = true;
            return;
        }
        this.lastModified++;
        if (batchDepth > 0) {
            batchChanged = true;
            return;
        }
        if (onChanged != null) {
            onChanged.accept(null);
        }
    }

    /**
     * 在大批量写入期间折叠版本推进与通知。
     *
     * <p>为什么需要它：写入 100 万条会分很多批完成，每批都推进版本号就意味着
     * 每次窗口推送都要重建并排序 100 万条 —— 写 75 秒就是上千次整表排序。
     *
     * <p>折叠期间数据仍然实时可见（{@code view()} 不受影响），只是缓存与同步
     * 不会在中间状态反复重建；结束时一次性兑现。
     */
    public <T> T withDeferredVersion(java.util.function.Supplier<T> action) {
        beginDeferredVersion();
        try {
            return action.get();
        } finally {
            endDeferredVersion();
        }
    }

    /**
     * 开始折叠版本推进（可跨 tick）。
     *
     * <p>比 {@link #withDeferredVersion} 更底层：用于“任务跨越多个 tick”的场合
     * （例如分批写入百万条调试数据）。调用方<b>必须</b>在结束时调用
     * {@link #endDeferredVersion()}，否则版本号永远不会推进，界面与同步都会停在旧状态。
     */
    public void beginDeferredVersion() {
        deferredVersionDepth++;
    }

    /** 结束折叠；深度归零且有未兑现的变化时，推进一次版本并通知一次。 */
    public void endDeferredVersion() {
        if (deferredVersionDepth <= 0) {
            return;
        }
        deferredVersionDepth--;
        if (deferredVersionDepth == 0 && deferredVersionPending) {
            deferredVersionPending = false;
            this.lastModified++;
            if (onChanged != null) {
                onChanged.accept(null);
            }
        }
    }

    private void flushChanged() {
        if (onChanged != null) {
            onChanged.accept(null);
        }
    }
}