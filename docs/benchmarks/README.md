# 仓储选型实验 · Java 25

[目标方案](../服务端仓储重构方案.md)选用独立 MVStore。这里保留可复查的合成实验，全部代码与发行模组的依赖隔离。[上轮 SQLite 搜索实验](SQLite实验.md)只用于解释为什么需要按命中率选查询策略。

## 复测结果

环境为 Windows 11、JDK 25.0.2，独立进程顺序执行。每组先建立一百万条数据、关闭、重开、构建两份 Java 排序索引。随机取 54 条的位置在第 90 万条以后。下表取更新后 500 次带载荷查询与 200 批随机更新，每批 64 个不同键。延迟为毫秒，分配量为当前调用线程的平均字节数。

| 引擎与分裂阈值 | 读取 P95 | 读取 B/op | 更新 P95 | 更新 B/批 | 随机更新行/秒 |
|---|---:|---:|---:|---:|---:|
| MVStore 4096 | 1.4234 | 185236 | 5.4389 | 479790 | 15993 |
| MVStore 2048 | 1.5340 | 108587 | 6.8681 | 593219 | 11367 |
| MVStore 1024 | 2.2110 | 77909 | 8.2942 | 832443 | 9680 |
| MVStore 512 | 3.2755 | 98749 | 13.4628 | 1442594 | 7334 |
| SQLite 后台检查点 | 1.1217 | 10368 | 5.6519 | 34389 | 12887 |

[原始记录](results.txt)包含两轮读取、热点与随机更新、重开、校验和、最大耗时及滚动实验。五组的查询校验和一致。每组对照独立排序结果，分别在写入后与重开后校验两份索引的全部键和 128 个窗口。分裂阈值是 `pageSplitSize` 参数，不能据此推断物理页长。将其从 4096 调至 1024 能减少读取分配，同时增加更新分配和延迟。4096 作为初始配置。

[滚动探针](ScrollProbe.java)使用 4096 那组生成的库。切换是否复用相邻窗口中身份相同的不可变载荷，以关闭、开启、开启、关闭的顺序各执行 2,000 个窗口。每个输出都以根据变体编号重新生成的载荷校验。连续滚动一行时每屏访问载荷从 54 次减为 9 次，随机跳页在该种子下两组都是 54 次。这是逻辑查询次数。首轮预热和后续页缓存不同，不能将冷暖延迟的差值直接归因于复用。

## 复现

使用 JDK 25 和 Maven Central 的 `com.h2database:h2-mvstore:2.5.252`。只有执行 SQLite 对照时另需 `org.xerial:sqlite-jdbc:3.55.0.0`。以下是 Bash 示例。在仓库根目录运行，环境变量 `MV_JAR` 和 `SQLITE_JAR` 指向各自的本机绝对路径。Windows Git Bash 的 Java classpath 分隔符为 `;`，可在运行前设置 `SEP=';'`。输出目录需有足够磁盘空间。示例保留测试库以便复查。

```bash
set -eu
work=$(mktemp -d)
mkdir "$work/classes"
sep=${SEP:-:}
cp_java="$work/classes$sep$MV_JAR"
javac -proc:none -d "$work/classes" -cp "$MV_JAR" docs/benchmarks/{Compare,ScrollProbe}.java
opts=(-Xms64m -Xmx192m -Dmemory=true)
for split in 4096 2048 1024 512; do
    java "${opts[@]}" -Dsplit="$split" -cp "$cp_java" Compare mv "$work/$split.db"
done
if [ -n "${SQLITE_JAR:-}" ]; then
    java "${opts[@]}" -Dbackground=true --enable-native-access=ALL-UNNAMED \
        -cp "$cp_java$sep$SQLITE_JAR" Compare sql "$work/reference.db"
fi
java "${opts[@]}" -Dsplit=4096 -cp "$cp_java" ScrollProbe "$work/4096.db"
printf 'Test output: %s\n' "$work"
```

## 解释限制

- [对照探针](Compare.java)使用固定种子、单仓、160 字节模拟组件，数量与时间各维护一个升序索引。测试数据把 20 位行号与有限数值压进一个 long。这个编码无法容纳生产版的完整数量、时间与标识。两份索引预留数组约 22.9 MiB，仅在此测试模型下成立。
- MVStore 配置 32 MiB 缓存，每批 `commit()` 后 `sync()`。对照组为 WAL + FULL，主连接与维护连接分别建议 31 和 1 MiB。每十批尝试在独立连接执行一次 PASSIVE 检查点。更新 P95 按写入线程计，吞吐含最后检查点排空时间。未包含最终关库存储整理时间，也未覆盖长期文件回收。
- 分配量不包括原生内存和其他线程，也不等于常驻内存。每个配置本次各运行一次，只能用来筛选参数。发布前需多轮交换顺序、固定缓存条件并记录 JFR、GC、进程工作集和 I/O。
- 探针中的写入先改内存索引再提交，仅供单线程测量，失败时终止。正式实现需要一致快照、失败恢复、增量追赶、版本校验和索引页回收。这里未运行 MC、网络、注册表编解码、真实搜索、共享、并发交易或断电实验。
