package com.portablestorage.testing;

import com.google.gson.JsonObject;
import com.portablestorage.PortableStorage;
import com.portablestorage.engine.MvWarehouseStore;
import com.portablestorage.item.WarehouseDebugItems;
import com.portablestorage.storage.sync.WarehouseSyncStats;
import com.portablestorage.storage.world.WorldDirectory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.item.ItemStack;

public final class WarehouseTrials {
    private static final Map<MinecraftServer, Session> RUNS = new WeakHashMap<>();
    private static final long GIB = 1L << 30;
    private static final int CHECKPOINT_TICKS = 400;

    private WarehouseTrials() {}

    public static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, environment) -> dispatcher.register(
                Commands.literal("pslab").requires(PermissionPredicates.custom(context ->
                        context.get(PermissionContext.ENTITY) instanceof ServerPlayer player && allowed(player), true))
                        .then(Commands.literal("kit").executes(context -> {
                            var player = context.getSource().getPlayerOrException();
                            int free = 0;
                            for (int i = 0; i < 36; i++) if (player.getInventory().getItem(i).isEmpty()) free++;
                            if (free < WarehouseTrial.values().length) {
                                message(player, "inventory_full", WarehouseTrial.values().length);
                                return 0;
                            }
                            for (WarehouseTrial test : WarehouseTrial.values())
                                player.getInventory().add(new ItemStack(WarehouseDebugItems.trial(test)));
                            message(player, "kit");
                            return 1;
                        }))
                        .then(Commands.literal("status").executes(context -> {
                            var player = context.getSource().getPlayerOrException();
                            var run = RUNS.get(player.level().getServer());
                            if (run == null) message(player, "idle"); else run.status(player);
                            return 1;
                        }))
                        .then(Commands.literal("cancel").executes(context -> finish(context.getSource().getPlayerOrException(), "cancelled", "", false)))
                        .then(Commands.literal("pass").executes(context -> finish(context.getSource().getPlayerOrException(), "manual_pass", "", true)))
                        .then(Commands.literal("fail").executes(context -> finish(context.getSource().getPlayerOrException(), "manual_fail", "", true))
                                .then(Commands.argument("note", StringArgument.greedyString()).executes(context -> finish(
                                        context.getSource().getPlayerOrException(), "manual_fail", StringArgument.getString(context, "note"), true))))));
        ServerTickEvents.END_SERVER_TICK.register(WarehouseTrials::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            var run = RUNS.remove(server);
            if (run != null) {
                run.end(server, "interrupted", "server_stopping");
                try { run.done.join(); }
                catch (java.util.concurrent.CompletionException error) {
                    PortableStorage.LOGGER.error("Could not finish the warehouse trial report", error);
                }
            }
        });
    }

    private static boolean allowed(ServerPlayer player) {
        var server = player.level().getServer();
        var profile = new NameAndId(player.getGameProfile());
        return server.isSingleplayerOwner(profile) || server.getPlayerList().isOp(profile);
    }

    public static void use(ServerPlayer player, WarehouseTrial test, boolean sneak) {
        if (!allowed(player)) { message(player, "permission"); return; }
        var server = player.level().getServer();
        var run = RUNS.get(server);
        if (run != null) {
            if (run.owner.equals(player.getUUID()) && run.test == test && run.done == null && sneak)
                run.end(server, test.manual() ? "manual_fail" : "cancelled", "");
            else run.status(player);
            return;
        }
        if (sneak) { message(player, "idle"); return; }
        run = new Session(server, player, test);
        RUNS.put(server, run);
        message(player, "started", Component.translatable(test.key()), run.folder.getFileName().toString());
        if (test.manual()) {
            player.sendSystemMessage(Component.translatable(test.key() + ".steps"));
            message(player, "manual_controls");
        }
    }

    private static int finish(ServerPlayer player, String outcome, String note, boolean manual) {
        var server = player.level().getServer();
        var run = RUNS.get(server);
        if (run == null || !run.owner.equals(player.getUUID()) || run.done != null || (manual && !run.test.manual())) {
            message(player, "no_match");
            return 0;
        }
        run.end(server, outcome, note);
        return 1;
    }

    private static void tick(MinecraftServer server) {
        var run = RUNS.get(server);
        if (run == null) return;
        var player = server.getPlayerList().getPlayer(run.owner);
        if (run.done != null) {
            if (!run.done.isDone()) return;
            RUNS.remove(server);
            if (player != null) {
                try { message(player, "finished", run.done.join(), run.folder.getFileName().toString()); }
                catch (java.util.concurrent.CompletionException error) {
                    PortableStorage.LOGGER.error("Could not finish the warehouse trial report", error);
                    message(player, "report_error");
                }
            }
            return;
        }
        try { run.tick(server, player); }
        catch (RuntimeException error) { run.end(server, "failed", error.toString()); }
    }

    private static void message(ServerPlayer player, String key, Object... args) {
        player.sendSystemMessage(Component.translatable("portablestorage.trial." + key, args));
    }

    private static final class Session {
        final WarehouseTrial test;
        final UUID owner;
        final Path folder, fixturePath, worldDatabase;
        final long startNanos = System.nanoTime();
        final long startTimeMillis = System.currentTimeMillis();
        final WarehouseSyncStats.Snapshot initialNetwork = WarehouseSyncStats.snapshot();
        final long initialGcCount = gc(false), initialGcMs = gc(true);
        final TrialMetrics serverTick = new TrialMetrics(), fixtureTick = new TrialMetrics();
        final ExecutorService io = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "warehouse-trial-io");
            thread.setDaemon(true);
            return thread;
        });
        final CompletableFuture<MvWarehouseStore> opened;
        CompletableFuture<Void> checkpoint = CompletableFuture.completedFuture(null);
        CompletableFuture<String> done;
        TrialFixture fixture;
        int ticks, loadTicks, peakPlayers;
        long heapPeak;

        Session(MinecraftServer server, ServerPlayer player, WarehouseTrial test) {
            this.test = test;
            owner = player.getUUID();
            folder = server.getServerDirectory().toAbsolutePath().normalize().resolve("portablestorage-test-results")
                    .resolve(test.id + "-" + UUID.randomUUID());
            fixturePath = folder.resolve("fixture.mv");
            worldDatabase = WorldDirectory.get(server).diagnosticDatabasePath();
            var start = snapshot(server);
            start.addProperty("event", "start");
            start.addProperty("targetLoadTicks", test.seconds * 20);
            opened = CompletableFuture.supplyAsync(() -> {
                try {
                    Files.createDirectories(folder.getParent());
                    Files.createDirectory(folder);
                    append(start);
                    if (!test.isolated()) return null;
                    if (Files.getFileStore(folder).getUsableSpace() < 2 * GIB)
                        throw new IOException("The isolated fixture needs 2 GiB free to start");
                    return MvWarehouseStore.create(fixturePath, UUID.randomUUID());
                } catch (IOException error) { throw new UncheckedIOException(error); }
            }, io);
        }

        void tick(MinecraftServer server, ServerPlayer player) {
            if (ticks++ > 0) {
                long[] times = server.getTickTimesNanos();
                long last = times[Math.floorMod(server.getTickCount() - 1, times.length)];
                if (last > 0) serverTick.add(last);
            }
            Runtime runtime = Runtime.getRuntime();
            heapPeak = Math.max(heapPeak, runtime.totalMemory() - runtime.freeMemory());
            peakPlayers = Math.max(peakPlayers, server.getPlayerList().getPlayerCount());
            if (!opened.isDone()) return;
            var store = opened.join();
            if (checkpoint.isCompletedExceptionally()) checkpoint.join();
            if (test.isolated()) {
                if (fixture == null) fixture = new TrialFixture(server, store, fixturePath, test.owners, test.rowsPerOwner);
                boolean load = fixture.seeded() && loadTicks < test.seconds * 20;
                long start = System.nanoTime();
                fixture.tick(load);
                fixtureTick.add(System.nanoTime() - start);
                if (load) loadTicks++;
                if (fixture.seeded() && loadTicks >= test.seconds * 20 && fixture.drained()) {
                    end(server, "passed", "");
                    return;
                }
            } else if (!test.manual() && ++loadTicks >= test.seconds * 20) {
                end(server, "completed", "");
                return;
            } else if (test.manual() && (player == null || ticks >= 36_000)) {
                end(server, "interrupted", player == null ? "player_disconnected" : "manual_timeout");
                return;
            }
            if (ticks % CHECKPOINT_TICKS == 0 && checkpoint.isDone()) {
                var progress = snapshot(server);
                progress.addProperty("event", "checkpoint");
                checkpoint = CompletableFuture.runAsync(() -> {
                    try {
                        append(progress);
                        if (test.isolated() && (size(fixturePath) >= 2 * GIB || Files.getFileStore(folder).getUsableSpace() < GIB / 2))
                            throw new IOException("Fixture stopped at its disk space limit");
                    } catch (IOException error) { throw new UncheckedIOException(error); }
                }, io);
            }
            if (ticks % 1200 == 0 && player != null && !test.manual()) status(player);
        }

        JsonObject snapshot(MinecraftServer server) {
            var json = new JsonObject();
            json.addProperty("schema", 1);
            json.addProperty("case", test.id);
            json.addProperty("timestamp", Instant.now().toString());
            json.addProperty("server", server.isDedicatedServer() ? "dedicated" : "integrated");
            json.addProperty("elapsedMs", (System.nanoTime() - startNanos) / 1_000_000);
            json.addProperty("serverTicks", ticks);
            json.addProperty("loadTicks", loadTicks);
            json.addProperty("peakOnlinePlayers", peakPlayers);
            json.addProperty("heapMaximumBytes", Runtime.getRuntime().maxMemory());
            json.addProperty("heapPeakUsedBytes", heapPeak);
            json.addProperty("gcCollections", gc(false) - initialGcCount);
            json.addProperty("gcMs", gc(true) - initialGcMs);
            json.add("previousCompletedServerTick", serverTick.json());
            var network = WarehouseSyncStats.snapshot();
            json.addProperty("serverWindowPackets", network.windowPackets() - initialNetwork.windowPackets());
            json.addProperty("serverWindowBytes", network.windowBytes() - initialNetwork.windowBytes());
            json.addProperty("serverWindowEntries", network.windowEntries() - initialNetwork.windowEntries());
            json.addProperty("serverWindowErrors", network.errors() - initialNetwork.errors());
            if (fixture != null) {
                json.add("fixtureMainThreadWork", fixtureTick.json());
                fixture.record(json);
            }
            return json;
        }

        void status(ServerPlayer player) {
            message(player, "status", Component.translatable(test.key()), loadTicks / 20, test.seconds,
                    folder.getFileName().toString());
            if (fixture != null && !fixture.seeded()) {
                var progress = new JsonObject();
                fixture.record(progress);
                message(player, "preparing", progress.get("fixtureRowsInserted").getAsInt(), fixture.target());
            }
        }

        void end(MinecraftServer server, String outcome, String note) {
            if (done != null) return;
            if (fixture != null) {
                try { fixture.flush(); }
                catch (RuntimeException error) {
                    outcome = "failed";
                    note = "Final fixture flush failed: " + error;
                }
            }
            String finalOutcome = outcome;
            String finalNote = note;
            var result = snapshot(server);
            result.addProperty("event", "result");
            if (!finalNote.isBlank()) result.addProperty("note", finalNote.substring(0, Math.min(finalNote.length(), 500)));
            done = CompletableFuture.supplyAsync(() -> {
                String state = finalOutcome;
                try {
                    var store = opened.join();
                    if (fixture != null) fixture.finish(result, "passed".equals(finalOutcome), test.seconds > 0);
                    else if (store != null) store.close();
                } catch (IOException | RuntimeException error) {
                    state = "failed";
                    result.addProperty("error", error.toString());
                    PortableStorage.LOGGER.warn("Warehouse trial {} failed", test.id, error);
                }
                result.addProperty("outcome", state);
                try {
                    append(result);
                    var summary = ByteBuffer.wrap(("Portable Storage in-game acceptance result\n"
                            + "case=" + test.id + "\n"
                            + "outcome=" + state + "\n"
                            + "startedAt=" + Instant.ofEpochMilli(startTimeMillis) + "\n"
                            + "elapsedMs=" + result.get("elapsedMs") + "\n"
                            + "onlinePlayersPeak=" + peakPlayers + "\n"
                            + "report=report.jsonl\n\n"
                            + result + "\n").getBytes(StandardCharsets.UTF_8));
                    try (var file = FileChannel.open(folder.resolve("summary.txt"), StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE)) {
                        while (summary.hasRemaining()) file.write(summary);
                        file.force(true);
                    }
                } catch (IOException | RuntimeException error) {
                    PortableStorage.LOGGER.error("Could not save warehouse trial report at {}", folder, error);
                    return "report_error";
                }
                return state;
            }, io);
            io.shutdown();
        }

        private void append(JsonObject event) throws IOException {
            event.addProperty("liveDatabaseBytes", size(worldDatabase));
            if (test.isolated()) event.addProperty("fixtureDatabaseBytes", size(fixturePath));
            var bytes = ByteBuffer.wrap((event + "\n").getBytes(StandardCharsets.UTF_8));
            try (var file = FileChannel.open(folder.resolve("report.jsonl"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                while (bytes.hasRemaining()) file.write(bytes);
                file.force(true);
            }
        }
    }

    private static long size(Path path) {
        try { return Files.size(path); }
        catch (IOException inaccessible) { return -1; }
    }

    private static long gc(boolean time) {
        long count = 0;
        for (var collector : ManagementFactory.getGarbageCollectorMXBeans())
            count += Math.max(0, time ? collector.getCollectionTime() : collector.getCollectionCount());
        return count;
    }
}
