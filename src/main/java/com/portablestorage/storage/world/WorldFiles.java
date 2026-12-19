package com.portablestorage.storage.world;

import com.portablestorage.engine.MvWarehouseStore;
import com.portablestorage.engine.WarehouseStore;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Only a forced and atomically installed manifest activates a database. All other files are provisional. */
final class WorldFiles {
    interface Importer {
        void load(Path source, WarehouseStore store) throws IOException;
        void verify(WarehouseStore.Snapshot snapshot) throws IOException;
    }

    static WarehouseStore open(Path root, List<Path> sources, Importer importer) throws IOException {
        Path directory = root.resolve("portable-storage-v3");
        Path identity = root.resolve("portable-storage.id");
        Path manifest = directory.resolve("active");
        if (Files.notExists(directory, NOFOLLOW_LINKS) && Files.notExists(identity, NOFOLLOW_LINKS)) {
            UUID staged = verifiedImport(root);
            if (staged != null) {
                resumeActivation(root, directory, staged, sources);
                return MvWarehouseStore.open(directory.resolve(staged + ".mv"), staged);
            }
        }
        if (Files.exists(directory, NOFOLLOW_LINKS) || Files.exists(identity, NOFOLLOW_LINKS)) {
            UUID world;
            try { world = UUID.fromString(readSmall(identity).strip()); }
            catch (IllegalArgumentException invalid) { throw new IOException("Invalid warehouse identity", invalid); }
            if (Files.notExists(directory, NOFOLLOW_LINKS) || Files.exists(directory.resolve("verified"), NOFOLLOW_LINKS)) {
                resumeActivation(root, directory, world, sources);
            }
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw new IOException("Missing warehouse directory");
            long minimum = readManifest(manifest,world).minimum();
            Path file = directory.resolve(world + ".mv");
            boolean pack;
            long sequence;
            try (var inspect = MvWarehouseStore.inspect(file)) {
                sequence = inspect.sequence();
                if (minimum < 0 || sequence < minimum || !world.equals(inspect.world()))
                    throw new IOException("Warehouse identity or sequence mismatch");
                pack = inspect.needsPacking() && sequence == minimum;
            }
            if (pack) packAtStartup(file,world,sequence);
            return MvWarehouseStore.open(file, world);
        }
        Path legacy = legacySource(sources);
        UUID world = UUID.randomUUID();
        String source = "new";
        if (legacy != null) {
            source = digest(legacy);
            backup(root, world, expandedSize(legacy));
        }
        Path stage = Files.createDirectory(root.resolve(".warehouse-import-" + world));
        Path file = stage.resolve(world + ".mv");
        long sequence;
        if (legacy != null) {
            sequence = MvWarehouseStore.importOffline(file,world,store -> importer.load(legacy,store));
        } else {
            try (var store = MvWarehouseStore.create(file, world)) { sequence = store.sequence(); }
        }
        // Only the unpublished import is replaceable here. Reopen and validate the exact
        // file that will be activated, keeping the old world and its backup untouched.
        if (legacy != null) MvWarehouseStore.compactImport(file);
        try (var check = MvWarehouseStore.inspect(file); var snapshot = check.snapshot()) {
            if (check.interrupted() || snapshot.sequence() != sequence || !world.equals(check.world()))
                throw new IOException("Staged warehouse failed reopen");
            if (legacy != null) {
                importer.verify(snapshot);
                if (!source.equals(digest(legacy))) throw new IOException("Legacy storage changed during migration");
            }
        }
        String body = "3\n" + world + "\n" + sequence + "\n" + source;
        writeNew(stage.resolve("active"), body + "\n" + hash(body) + "\n");
        // A forced receipt binds this exact, verified copy to its manifest. Remove it
        // before any writable open so a used database can never be resumed as a stage.
        writeNew(stage.resolve("verified"), receipt(stage,world));
        Path pending = stage.resolve("identity");
        writeNew(pending, world + "\n");
        Files.move(pending, identity, StandardCopyOption.ATOMIC_MOVE);
        Files.move(stage, directory, StandardCopyOption.ATOMIC_MOVE);
        Files.delete(directory.resolve("verified"));
        return MvWarehouseStore.open(directory.resolve(file.getFileName()), world);
    }

    private static UUID verifiedImport(Path root) throws IOException {
        UUID candidate = null;
        String prefix = ".warehouse-import-";
        try (var entries = Files.newDirectoryStream(root, prefix + "*")) {
            for (Path path : entries) {
                if (!Files.isDirectory(path, NOFOLLOW_LINKS) || Files.notExists(path.resolve("verified"), NOFOLLOW_LINKS)) continue;
                if (candidate != null) throw new IOException("Ambiguous verified warehouse imports");
                try { candidate = UUID.fromString(path.getFileName().toString().substring(prefix.length())); }
                catch (IllegalArgumentException invalid) { throw new IOException("Invalid warehouse import path", invalid); }
                if (!path.getFileName().toString().equals(prefix + candidate)) throw new IOException("Invalid warehouse import name");
            }
        }
        return candidate;
    }

    private static Path legacySource(List<Path> sources) throws IOException {
        Path legacy = null;
        for (Path candidate : sources) {
            if (Files.notExists(candidate, NOFOLLOW_LINKS)) continue;
            if (!Files.isRegularFile(candidate, NOFOLLOW_LINKS)) throw new IOException("Cannot read legacy warehouse " + candidate);
            if (legacy != null) throw new IOException("Ambiguous legacy warehouse files " + sources);
            legacy = candidate;
        }
        return legacy;
    }

    private static String receipt(Path stage, UUID world) throws IOException {
        Path db = stage.resolve(world + ".mv");
        if (!Files.isRegularFile(db, NOFOLLOW_LINKS)) throw new IOException("Missing staged warehouse");
        return hash(readSmall(stage.resolve("active")) + digest(db)) + "\n";
    }

    private static void resumeActivation(Path root, Path directory, UUID world, List<Path> sources) throws IOException {
        Path pending = root.resolve(".warehouse-import-" + world);
        boolean moved = Files.isDirectory(directory, NOFOLLOW_LINKS);
        Path stage = moved ? directory : pending;
        if (!Files.isDirectory(stage, NOFOLLOW_LINKS) || (moved && !Files.notExists(pending, NOFOLLOW_LINKS)))
            throw new IOException("Missing or ambiguous staged warehouse");
        String verified = readSmall(stage.resolve("verified"));
        Manifest manifest = readManifest(stage.resolve("active"),world);
        Path legacy = legacySource(sources);
        if (!manifest.source.equals(legacy == null ? "new" : digest(legacy)) || !verified.equals(receipt(stage,world)))
            throw new IOException("Warehouse changed after migration verification");
        try (var store = MvWarehouseStore.inspect(stage.resolve(world + ".mv"))) {
            if (store.interrupted() || store.sequence() != manifest.minimum || !world.equals(store.world()))
                throw new IOException("Cannot resume invalid warehouse migration");
        }
        Path identity = root.resolve("portable-storage.id");
        if (Files.notExists(identity, NOFOLLOW_LINKS)) {
            Path pendingIdentity = stage.resolve("identity");
            if (Files.notExists(pendingIdentity, NOFOLLOW_LINKS)) writeNew(pendingIdentity, world + "\n");
            if (!readSmall(pendingIdentity).equals(world + "\n")) throw new IOException("Mismatched pending warehouse identity");
            Files.move(pendingIdentity, identity, StandardCopyOption.ATOMIC_MOVE);
        } else if (!readSmall(identity).strip().equals(world.toString())) {
            throw new IOException("Warehouse identity changed during activation");
        }
        if (!moved) Files.move(stage, directory, StandardCopyOption.ATOMIC_MOVE);
        Files.delete(directory.resolve("verified"));
    }

    /** Only while Minecraft owns the world lock, before the writable warehouse opens. */
    private static void packAtStartup(Path file, UUID world, long sequence) throws IOException {
        long before = Files.size(file);
        if (Files.getFileStore(file).getUsableSpace() < before + (64L << 20)) return;
        var log = System.getLogger(WorldFiles.class.getName());
        log.log(System.Logger.Level.INFO,"Compacting warehouse before startup ({0} bytes)",before);
        Path packed = file.resolveSibling(".repack-" + UUID.randomUUID());
        MvWarehouseStore.pack(file,packed);
        try {
            long after = Files.size(packed);
            if (after >= before) return;
            try (var candidate = MvWarehouseStore.inspect(packed); var current = MvWarehouseStore.inspect(file)) {
                if (!world.equals(candidate.world()) || candidate.interrupted() || candidate.sequence()!=sequence
                        || !world.equals(current.world()) || current.interrupted() || current.sequence()!=sequence)
                    throw new IOException("Warehouse changed during startup compaction");
            }
            try {
                Files.move(packed,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                log.log(System.Logger.Level.INFO,"Compacted warehouse to {0} bytes",after);
            } catch (AtomicMoveNotSupportedException unsupported) {
                log.log(System.Logger.Level.WARNING,"Skipping warehouse compaction, atomic replacement unavailable");
            }
        } finally { Files.deleteIfExists(packed); }
    }

    private record Manifest(long minimum, String source) {}

    private static Manifest readManifest(Path path, UUID world) throws IOException {
        String[] fields = readSmall(path).strip().split("\\n", -1);
        if (fields.length != 5 || !fields[0].equals("3") || !fields[1].equals(world.toString())
                || !hash(String.join("\n", Arrays.copyOf(fields, 4))).equals(fields[4]))
            throw new IOException("Invalid warehouse manifest");
        try {
            long minimum = Long.parseLong(fields[2]);
            if (minimum < 0) throw new IOException("Negative warehouse sequence");
            return new Manifest(minimum, fields[3]);
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid warehouse sequence", invalid);
        }
    }

    /** Advance only after the matching final world save and before clearing the running marker. */
    static void checkpoint(Path root, UUID world, long sequence) throws IOException {
        if (!world.toString().equals(readSmall(root.resolve("portable-storage.id")).strip()))
            throw new IOException("Warehouse world changed during save");
        Path directory = root.resolve("portable-storage-v3");
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw new IOException("Missing warehouse directory");
        Path manifest = directory.resolve("active");
        Manifest prior = readManifest(manifest, world);
        if (sequence < prior.minimum) throw new IOException("Warehouse sequence went backwards");
        if (sequence == prior.minimum) return;
        String body = "3\n" + world + "\n" + sequence + "\n" + prior.source;
        Path stage = directory.resolve(".checkpoint-" + UUID.randomUUID());
        writeNew(stage, body + "\n" + hash(body) + "\n");
        Files.move(stage, manifest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static String readSmall(Path file) throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > 1024)
            throw new IOException("Missing or invalid warehouse control file " + file);
        return Files.readString(file);
    }

    private static void writeNew(Path file, String data) throws IOException {
        try (var channel = FileChannel.open(file, CREATE_NEW, WRITE)) {
            ByteBuffer buffer = StandardCharsets.UTF_8.encode(data);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }
    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static String hash(String text) {
        return HexFormat.of().formatHex(sha().digest(text.getBytes(StandardCharsets.UTF_8)));
    }
    private static String digest(Path file) throws IOException {
        MessageDigest digest = sha();
        try (var input = new DigestInputStream(Files.newInputStream(file), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    // The gzip trailer wraps at 4 GiB. Count a bounded stream and verify its CRC before copying the world.
    static long expandedSize(Path source) throws IOException {
        long limit = 64L << 30;
        try (var raw = new BufferedInputStream(Files.newInputStream(source))) {
            raw.mark(2);
            boolean gzip = raw.read() == 31 && raw.read() == 139;
            raw.reset();
            if (!gzip) {
                long size = Files.size(source);
                if (size > limit) throw new IOException("Legacy warehouse exceeds the 64 GiB limit");
                return size;
            }
            try (var input = new java.util.zip.GZIPInputStream(raw, 65536)) {
                byte[] buffer = new byte[65536];
                long size = 0;
                for (int n; (n = input.read(buffer)) >= 0;) {
                    size += n;
                    if (size > limit) throw new IOException("Expanded legacy warehouse exceeds the 64 GiB limit");
                }
                return size;
            }
        }
    }

    /** Invoked during SERVER_STARTING, while the world is locked and before loading dimensions. */
    private static void backup(Path root, UUID id, long expandedSize) throws IOException {
        Path backup = root.resolveSibling(root.getFileName() + ".pre-v3-" + id);
        long[] size = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attr) throws IOException {
                if (!attr.isRegularFile()) throw new IOException("Cannot safely back up special file " + file);
                size[0] = Math.addExact(size[0], attr.size());
                return FileVisitResult.CONTINUE;
            }
        });
        // The owner spool can coexist with the staged database while indexes are being built.
        var worldDisk = Files.getFileStore(root);
        var temporaryDisk = Files.getFileStore(Path.of(System.getProperty("java.io.tmpdir")));
        long required = Math.addExact(size[0], Math.max(64L << 20, Math.multiplyExact(expandedSize, 8)));
        if (worldDisk.equals(temporaryDisk)) required = Math.addExact(required, expandedSize);
        else if (temporaryDisk.getUsableSpace() < expandedSize) {
            throw new IOException("Insufficient temporary space for warehouse migration, estimated bytes " + expandedSize);
        }
        if (worldDisk.getUsableSpace() < required) throw new IOException("Insufficient space for migration, estimated bytes " + required);
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attr) throws IOException {
                Files.createDirectory(backup.resolve(root.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attr) throws IOException {
                if (file.equals(root.resolve("session.lock"))) return FileVisitResult.CONTINUE;
                if (!attr.isRegularFile()) throw new IOException("Cannot safely copy " + file);
                Path copy = backup.resolve(root.relativize(file));
                Files.copy(file, copy, NOFOLLOW_LINKS);
                if (Files.mismatch(file, copy) != -1) throw new IOException("Backup verification failed " + file);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
