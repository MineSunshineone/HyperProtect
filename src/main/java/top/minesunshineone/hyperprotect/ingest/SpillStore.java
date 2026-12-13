package top.minesunshineone.hyperprotect.ingest;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

import net.coreprotect.consumer.ConsumerRecord;
import net.coreprotect.utility.ErrorReporter;

/** Single writer, single reader. Only the short bookkeeping steps hold this monitor.
 * Detached frames stay charged until persisted. On write failure they remain readable in memory. */
final class SpillStore {
    private static final int SEGMENT_BYTES = 256 * 1024;
    private static final int MAGIC = 0x48505352;
    private final Path directory;
    private final long stagingLimit;
    private final ArrayDeque<Segment> segments = new ArrayDeque<>();
    private final ArrayDeque<Segment> pending = new ArrayDeque<>();
    private long bytes;
    private long staged;
    private boolean writing;
    private Segment tail;

    public SpillStore(Path directory, long stagingLimit) {
        this.directory = directory;
        this.stagingLimit = stagingLimit;
    }

    public synchronized long bytes() { return bytes; }

    public synchronized boolean append(byte[] frame, long limit) {
        int size = frame.length + Integer.BYTES;
        if (size > limit - bytes || (staged > 0 && size > stagingLimit - staged)) return false;
        // Start before publishing: a rejected worker must not leave an uncounted frame behind.
        if (!writing) {
            Thread.ofVirtual().name("HyperProtect-Spill").start(this::writePending);
            writing = true;
        }
        if (tail == null) {
            tail = new Segment();
            segments.addLast(tail);
            pending.addLast(tail);
        }
        tail.frames.add(frame);
        tail.bytes += size;
        bytes += size;
        staged += size;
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
        Segment head;
        synchronized (this) {
            head = segments.getFirst();
            if (head == tail) tail = null;
            if (head == pending.peekFirst()) pending.removeFirst();
            while (head.writing) {
                try { wait(); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Spill read interrupted", e);
                }
            }
        }
        if (head.frames == null) head.load();
        ConsumerRecord row = SpillCodec.decodeRecord(head.frames.get(head.read));
        if (row == null) throw new IllegalStateException("Malformed audit spill record; leaving segment intact");
        if (++head.read == head.frames.size()) {
            synchronized (this) {
                segments.removeFirst();
                bytes -= head.bytes;
                if (head.path == null) staged -= head.bytes;
            }
            delete(head.path);
        }
        return row;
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
        return files;
    }

    static void delete(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); }
        catch (IOException failure) { ErrorReporter.report(failure, false); }
    }

    private static final class Segment {
        List<byte[]> frames = new ArrayList<>();
        int bytes, count, read;
        long checksum;
        boolean writing, retired;
        Path path;

        void load() {
            List<byte[]> loaded = new ArrayList<>(count);
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
                if (in.readInt() != MAGIC) throw new IOException("Bad audit spill header");
                CRC32C actual = new CRC32C();
                int remaining = bytes;
                for (int i = 0; i < count; i++) {
                    int size = in.readInt();
                    remaining -= Integer.BYTES;
                    if (size <= 0 || size > SpillCodec.MAX_FRAME || size > remaining) throw new IOException("Bad audit spill length");
                    byte[] frame = new byte[size];
                    in.readFully(frame);
                    actual.update(frame);
                    loaded.add(frame);
                    remaining -= size;
                }
                if (remaining != 0 || in.read() != -1) throw new IOException("Bad audit segment size");
                if (actual.getValue() != checksum) throw new IOException("Bad audit spill checksum");
                frames = loaded;
            }
            catch (IOException failure) {
                throw new IllegalStateException("Audit spill read failed; leaving segment intact", failure);
            }
        }
    }
}
