package com.portablestorage.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Bounded external sort for initial query rankings and offline index builds. */
final class SortedRuns implements AutoCloseable {
    interface Sink { void accept(byte[] key, boolean ordered); }
    private final Path directory;
    private final Sink sink;
    SortedRuns(Path directory, Sink sink) {
        this.directory=directory;
        this.sink=sink;
    }
    private List<byte[]> pending = new ArrayList<>();
    private boolean direct;
    private int pendingBytes;
    private final ArrayList<Run> runs = new ArrayList<>();

    void collect(byte[] sort) {
        // Limit merge fan-in to 32 readers and keep unusually large keys out of
        // the merge heap. MVMap can also accept these keys in arbitrary order.
        if (sort.length > (64<<10) || runs.size() >= 32) {
            direct = true;
            sink.accept(sort,false);
            return;
        }
        pending.add(sort);
        pendingBytes += sort.length+24;
        if (pendingBytes >= (4<<20)) spill();
    }
    private void spill() {
        pending.sort(Arrays::compareUnsigned);
        try {
            var run = new Run(Files.createTempFile(directory,"warehouse-sort-",".run"),pending.size());
            runs.add(run);
            try (var out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(run.path)))) {
                for(byte[] sort:pending) {
                    out.writeInt(sort.length);
                    out.write(sort);
                }
            }
            pending.clear();
            pendingBytes=0;
        } catch(IOException e) {throw new UncheckedIOException(e);}
    }
    void finish() {
        try {
            if (runs.isEmpty()) {
                pending.sort(Arrays::compareUnsigned);
                for (byte[] sort : pending) sink.accept(sort,!direct);
            } else {
                if (!pending.isEmpty()) spill();
                var queue = new PriorityQueue<Run>((a,b)->Arrays.compareUnsigned(a.key,b.key));
                for (Run run : runs) {
                    run.open();
                    if (run.advance()) queue.add(run);
                }
                while (!queue.isEmpty()) {
                    var first=queue.remove();
                    sink.accept(first.key,!direct);
                    if (first.advance()) queue.add(first);
                }
            }
        } catch(IOException error) {throw new UncheckedIOException(error);}
        finally { close(); }
    }
    public void close() {
        pending=null;
        UncheckedIOException failure=null;
        for (Run run:runs) {
            try { run.close(); }
            catch (UncheckedIOException e) {
                if (failure==null) failure=e;
                else failure.addSuppressed(e);
            }
        }
        runs.clear();
        if (failure!=null) throw failure;
    }
    private static final class Run {
        final Path path;
        int remaining;
        DataInputStream input;
        byte[] key;
        Run(Path path,int count) {this.path=path;remaining=count;}
        void open() throws IOException {
            input=new DataInputStream(new BufferedInputStream(Files.newInputStream(path),32768));
        }
        boolean advance() throws IOException {
            if (remaining==0) return false;
            remaining--;
            int n=input.readInt();
            if (n<16 || n>(64<<10)) throw new IOException("Invalid sort record");
            key=new byte[n];
            input.readFully(key);
            return true;
        }
        void close() {
            try {
                try { if (input!=null) input.close(); }
                finally { Files.deleteIfExists(path); }
            } catch(IOException e){throw new UncheckedIOException(e);}
        }
    }
}
