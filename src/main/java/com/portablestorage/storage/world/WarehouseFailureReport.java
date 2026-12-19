package com.portablestorage.storage.world;

import com.portablestorage.engine.Stock.Change;
import com.portablestorage.engine.WarehouseEngine.FailedCommit;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static java.nio.file.StandardOpenOption.*;

/** Local diagnostics only. A failed sync can still leave the complete batch on disk. */
final class WarehouseFailureReport {
    private WarehouseFailureReport() {}

    static Path write(Path directory, UUID world, long durable, long submitted, List<FailedCommit> failed,
                      List<Change> changes, Set<UUID> metadata, Set<UUID> cleared) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing warehouse directory");
        Path stage = Files.createTempFile(directory,".failure-",".tmp");
        Path report = directory.resolve("failure-" + UUID.randomUUID() + ".txt");
        try {
            try (var channel = FileChannel.open(stage, WRITE);
                 var out = new BufferedWriter(java.nio.channels.Channels.newWriter(channel, java.nio.charset.StandardCharsets.UTF_8))) {
                out.write("Warehouse V3 inspection only. Do not replay. A failed sync may have reached disk.\n");
                out.write("time=" + Instant.now() + " world=" + world + " durable=" + durable + " submitted=" + submitted + "\n");
                for (var commit : failed) {
                    var batch = commit.batch();
                    out.write("unacknowledged sequence=" + commit.sequence() + "\n");
                    describe(out,batch.changes(),batch.metadata().keySet(),batch.clear());
                }
                out.write("unsubmitted game-thread changes\n");
                describe(out,changes,metadata,cleared);
                out.write("end\n");
                out.flush();
                channel.force(true);
            }
            Files.move(stage,report,StandardCopyOption.ATOMIC_MOVE);
            return report;
        } finally { Files.deleteIfExists(stage); }
    }

    private static void describe(Writer out, List<Change> changes, Set<UUID> metadata, Set<UUID> cleared) throws IOException {
        for (UUID owner : cleared) out.write("clear owner=" + owner + "\n");
        for (UUID owner : metadata) out.write("metadata owner=" + owner + "\n");
        for (Change c : changes) {
            out.write("balance owner=" + c.key().owner() + " variant=" + c.key().id()
                    + " before=" + c.before().amount() + " after=" + c.after().amount() + "\n");
        }
    }
}
