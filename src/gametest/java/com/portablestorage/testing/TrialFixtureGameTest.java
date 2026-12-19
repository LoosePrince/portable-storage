package com.portablestorage.testing;

import com.google.gson.JsonObject;
import com.portablestorage.engine.MvWarehouseStore;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

/** Small real-component fixture: seed on the server, reopen on an IO worker. */
public final class TrialFixtureGameTest {
    @GameTest(maxTicks = 2000)
    public void componentsReopenOffThread(GameTestHelper helper) throws Exception {
        var server = helper.getLevel().getServer();
        var parent = server.getServerDirectory().resolve("trial-fixture-tests");
        Files.createDirectories(parent);
        var directory = Files.createDirectory(parent.resolve(UUID.randomUUID().toString()));
        var path = directory.resolve("fixture.mv");
        var fixture = new TrialFixture(server, MvWarehouseStore.create(path, UUID.randomUUID()), path, 2, 40);
        var report = new JsonObject();
        // GameTest removes the current scheduled Runnable after execution. Reschedule a
        // fresh method-reference wrapper, not the same Runnable key, for the next tick.
        helper.runAfterDelay(1, new Runnable() {
            private int loadTicks, ticks;
            private CompletableFuture<Void> finished;

            @Override public void run() {
                try {
                    if (++ticks == 1800) throw new IllegalStateException("Fixture did not finish within test budget");
                    if (ticks % 200 == 0) {
                        var progress = new JsonObject();
                        fixture.record(progress);
                        System.out.println("TRIAL_FIXTURE_PROGRESS: loadTicks=" + loadTicks
                                + " seeded=" + fixture.seeded() + " drained=" + fixture.drained()
                                + " finishing=" + (finished != null) + " " + progress);
                    }
                    if (finished != null) {
                        if (!finished.isDone()) { helper.runAfterDelay(1, this::run); return; }
                        finished.join();
                        helper.assertTrue(report.get("fixtureVerifiedRows").getAsLong() == 80,
                                "Not all component rows survived reopen");
                        helper.assertTrue(report.get("fixtureDistinctVariants").getAsLong() == 78,
                                "Shared component identity changed");
                        helper.assertTrue(report.get("fixtureVerifiedQuantity").getAsLong() > 1640,
                                "Mixed-load writes did not survive reopen");
                        helper.succeed();
                        return;
                    }
                    boolean load = fixture.seeded() && loadTicks < 30;
                    fixture.tick(load);
                    if (load) loadTicks++;
                    if (loadTicks == 30 && fixture.drained()) {
                        fixture.flush();
                        fixture.record(report);
                        finished = CompletableFuture.runAsync(() -> {
                            if (server.isSameThread()) throw new AssertionError("Reopen must run off-thread");
                            try { fixture.finish(report, true, true); }
                            catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
                        }, task -> Thread.ofPlatform().daemon().name("trial-fixture-test-io").start(task));
                    }
                    helper.runAfterDelay(1, this::run);
                } catch (RuntimeException | AssertionError error) {
                    if (finished == null) {
                        try { fixture.flush(); fixture.finish(report, false, false); }
                        catch (Exception cleanup) { error.addSuppressed(cleanup); }
                    }
                    helper.fail("Component fixture failed: " + error);
                }
            }
        });
    }
}
