package top.minesunshineone.hyperprotect.ingest;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.StreamCorruptedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32C;

import net.coreprotect.consumer.ConsumerRecord;
import net.coreprotect.utility.ErrorReporter;

/** Single writer, single reader. Only the short bookkeeping steps hold this monitor.
 * Detached frames stay charged until persisted. On write failure they remain readable in memory. */
public final class SpillStore {
    private static final int SEGMENT_BYTES = 256 * 1024;
    private static final int MAGIC = 0x48505352;
    private static final long WRITE_FAILURE_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(5L);

    record ReadOutcome(ConsumerRecord record, int skippedCorruptFrames) {}

    private final Path directory;
    private final long stagingLimit;
    private final ArrayDeque<Segment> segments = new ArrayDeque<>();
    private final ArrayDeque<Segment> pending = new ArrayDeque<>();
    private long bytes;
    private long staged;
    private boolean writing;
    private long writeCooldownUntilNanos;
    private Segment tail;

    public SpillStore(Path directory, long stagingLimit) {
        this.directory = directory;
        this.stagingLimit = stagingLimit;
    }

    /**
     * Removes orphaned {@code spill-*.bin} segment files left behind by a previous crashed JVM process.
     * Must only be invoked during startup/initialization when no active consumer is reading from {@code directory}.
     */
    public static void cleanOrphanedFiles(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "spill-*.bin")) {
            for (Path orphan : stream) {
                delete(orphan);
            }
        }
        catch (IOException failure) {
            ErrorReporter.report(failure, false);
        }
    }

    public synchronized long bytes() { return bytes; }

    // Staged frames include the active writer. Only the head can also be reloaded from disk.
    synchronized long residentFrameBytes() {
        Segment head = segments.peekFirst();
        return staged + (head != null && head.path != null && head.frames != null ? head.bytes : 0L);
    }

    synchronized boolean append(byte[] frame, long limit, boolean critical) {
        int size = frame.length + Integer.BYTES;
        if (size > limit - bytes || (staged > 0 && size > stagingLimit - staged)) return false;
        boolean cooledDown = writeCooldownUntilNanos == 0L || System.nanoTime() - writeCooldownUntilNanos >= 0L;
        if (tail == null) {
            tail = new Segment();
            segments.addLast(tail);
            pending.addLast(tail);
        }
        tail.frames.add(frame);
        if (critical) tail.criticalCount++;
        tail.bytes += size;
        bytes += size;
        staged += size;
        if (!writing && cooledDown) {
            try {
                Thread.ofVirtual().name("HyperProtect-Spill").start(this::writePending);
                writing = true;
            }
            catch (RuntimeException workerRejected) {
                writeCooldownUntilNanos = System.nanoTime() + WRITE_FAILURE_COOLDOWN_NANOS;
                ErrorReporter.report(workerRejected, false);
            }
        }
        if (tail.bytes >= SEGMENT_BYTES) {
            tail = null;
            notifyAll();
        }
        return true;
    }

    private void writePending() {
        for (;;) {
            Segment segment;
            synchronized (this) {
                // Coalesce bursts without delaying a reader: read() can claim the open segment
                // directly while the writer waits. Full segments never need this grace period.
                if (tail != null && pending.peekFirst() == tail) {
                    try { wait(2L); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
                if (writeCooldownUntilNanos != 0L && System.nanoTime() - writeCooldownUntilNanos < 0L) {
                    writing = false;
                    return;
                }
                segment = pending.pollFirst();
                if (segment == null) {
                    writing = false;
                    return;
                }
                if (segment == tail) tail = null;
                segment.writing = true;
            }
            Path file = null;
            boolean ok = false;
            try {
                Files.createDirectories(directory);
                file = Files.createTempFile(directory, "spill-", ".bin");
                try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                    CRC32C checksum = new CRC32C();
                    out.writeInt(MAGIC);
                    for (byte[] frame : segment.frames) {
                        out.writeInt(frame.length);
                        out.write(frame);
                        checksum.update(frame);
                    }
                    segment.checksum = checksum.getValue();
                }
                ok = true;
            }
            catch (IOException | RuntimeException failure) {
                ErrorReporter.report(failure);
            }
            finally {
                synchronized (this) {
                    if (ok && !segment.retired) {
                        segment.path = file;
                        file = null;
                        segment.count = segment.frames.size();
                        segment.frames = null;
                        staged -= segment.bytes;
                        writeCooldownUntilNanos = 0L;
                    }
                    else if (!ok && !segment.retired) {
                        // Re-queue for retry after cooldown while keeping frames safely readable in memory.
                        pending.addFirst(segment);
                        writeCooldownUntilNanos = System.nanoTime() + WRITE_FAILURE_COOLDOWN_NANOS;
                    }
                    segment.writing = false;
                    notifyAll();
                }
                delete(file);
            }
        }
    }

    // Calls are serialized by the queue's consumer-only drain lock, never the producer lock.
    public ConsumerRecord read() {
        ReadOutcome outcome = readOutcome();
        if (outcome.record() == null) {
            throw new IllegalStateException("Malformed or unreadable audit spill segment quarantined");
        }
        return outcome.record();
    }

    ReadOutcome readOutcome() {
        Segment head;
        synchronized (this) {
            head = segments.getFirst();
            if (head == tail) tail = null;
            while (head.writing) {
                try { wait(); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Spill read interrupted", e);
                }
            }
            // A failed writer may have requeued this segment while we were waiting.
            if (pending.peekFirst() == head) pending.removeFirst();
        }
        if (head.frames == null) {
            try {
                head.load();
            }
            catch (StreamCorruptedException | EOFException corruption) {
                int skipped = head.count - head.read;
                ErrorReporter.report(new IllegalStateException("Corrupt audit spill: skipping " + skipped
                        + " records (critical: " + head.criticalCount + ") in " + head.path.getFileName(), corruption));
                retireHeadSegment(head, true);
                return new ReadOutcome(null, skipped);
            }
            catch (IOException unavailable) {
                // Missing files, access errors and transient storage failures are not proof of corruption.
                // The consumer's existing retry loop backs off; keep this segment and its fence intact.
                throw new IllegalStateException("Audit spill temporarily unavailable; retaining segment", unavailable);
            }
        }
        ConsumerRecord row = SpillCodec.decodeRecord(head.frames.get(head.read));
        boolean exhausted = (++head.read >= head.frames.size());
        if (exhausted) {
            retireHeadSegment(head, false);
        }
        if (row == null) {
            ErrorReporter.report(new IllegalStateException("Skipping malformed audit spill frame"));
            return new ReadOutcome(null, 1);
        }
        return new ReadOutcome(row, 0);
    }

    private void retireHeadSegment(Segment head, boolean quarantine) {
        synchronized (this) {
            if (!segments.isEmpty() && segments.peekFirst() == head) {
                segments.removeFirst();
            }
            else {
                segments.remove(head);
            }
            bytes = Math.max(0L, bytes - head.bytes);
            if (head.path == null) {
                staged = Math.max(0L, staged - head.bytes);
            }
        }
        if (quarantine && head.path != null) {
            quarantineFile(head.path);
        }
        else {
            delete(head.path);
        }
    }

    private static void quarantineFile(Path path) {
        try {
            if (Files.exists(path)) {
                Path target = path.resolveSibling(path.getFileName().toString().replace(".bin", ".corrupt"));
                Files.move(path, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        catch (IOException moveFailure) {
            ErrorReporter.report(moveFailure); // Keep the original file for diagnosis.
        }
    }

    synchronized List<Path> retire() {
        List<Path> files = new ArrayList<>();
        for (Segment segment : segments) {
            segment.retired = true;
            if (segment.path != null) files.add(segment.path);
        }
        segments.clear();
        pending.clear();
        tail = null;
        staged = bytes = 0;
        writeCooldownUntilNanos = 0L;
        return files;
    }

    static void delete(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); }
        catch (IOException failure) { ErrorReporter.report(failure, false); }
    }

    private static final class Segment {
        volatile List<byte[]> frames = new ArrayList<>();
        int bytes, count, read, criticalCount;
        long checksum;
        boolean writing, retired;
        Path path;

        void load() throws IOException {
            List<byte[]> loaded = new ArrayList<>(count);
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
                if (in.readInt() != MAGIC) throw new StreamCorruptedException("Bad audit spill header");
                CRC32C actual = new CRC32C();
                int remaining = bytes;
                for (int i = 0; i < count; i++) {
                    int size = in.readInt();
                    remaining -= Integer.BYTES;
                    if (size <= 0 || size > SpillCodec.MAX_FRAME || size > remaining) throw new StreamCorruptedException("Bad audit spill length");
                    byte[] frame = new byte[size];
                    in.readFully(frame);
                    actual.update(frame);
                    loaded.add(frame);
                    remaining -= size;
                }
                if (remaining != 0 || in.read() != -1) throw new StreamCorruptedException("Bad audit segment size");
                if (actual.getValue() != checksum) throw new StreamCorruptedException("Bad audit spill checksum");
                frames = loaded;
            }
        }
    }
}
