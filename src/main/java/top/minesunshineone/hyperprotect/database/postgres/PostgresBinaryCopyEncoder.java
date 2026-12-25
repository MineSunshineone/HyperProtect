package top.minesunshineone.hyperprotect.database.postgres;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

import net.coreprotect.utility.serialize.BinaryCodecSupport;

/**
 * PostgreSQL wire-protocol {@code COPY ... FROM STDIN (FORMAT BINARY)} encoder.
 *
 * <p>Implements the official PostgreSQL binary copy specification:
 * <ol>
 *   <li>11-byte header signature {@code "PGCOPY\n\377\r\n\0"}</li>
 *   <li>4-byte flags field ({@code 0}) and 4-byte header extension length ({@code 0})</li>
 *   <li>Per tuple: 2-byte big-endian column count, followed by big-endian length-prefixed values ({@code -1} = NULL)</li>
 *   <li>2-byte trailer ({@code -1} / {@code 0xFFFF})</li>
 * </ol>
 */
public final class PostgresBinaryCopyEncoder {

    public static final byte[] HEADER_SIGNATURE = new byte[] {
            'P', 'G', 'C', 'O', 'P', 'Y', '\n', (byte) 0xFF, '\r', '\n', 0
    };

    // One encoder per flush, owned by the consumer. ByteBuffer defaults to network byte order.
    private ByteBuffer out;
    private boolean finished;

    public PostgresBinaryCopyEncoder(int initialCapacity) {
        out = ByteBuffer.allocate(Math.max(256, initialCapacity));
        out.put(HEADER_SIGNATURE).putInt(0).putInt(0);
    }

    private ByteBuffer reserve(int size) {
        if (finished) throw new IllegalStateException("PostgreSQL binary COPY encoder is already finished");
        if (out.remaining() < size) {
            int needed = Math.addExact(out.position(), size);
            int capacity = (int) Math.min(Integer.MAX_VALUE - 8L, Math.max(needed, out.capacity() * 2L));
            if (capacity < needed) throw new IllegalArgumentException("COPY payload too large");
            out = ByteBuffer.allocate(capacity).put(out.flip());
        }
        return out;
    }

    public void startRow(int columnCount) {
        reserve(2).putShort((short) columnCount);
    }

    public void writeNull() {
        reserve(4).putInt(-1);
    }

    public void writeSmallInt(short value) {
        reserve(6).putInt(2).putShort(value);
    }

    public void writeSmallInt(int value) {
        writeSmallInt((short) value);
    }

    public void writeInt(int value) {
        reserve(8).putInt(4).putInt(value);
    }

    public void writeLong(long value) {
        reserve(12).putInt(8).putLong(value);
    }

    public void writeNullableLong(Long value) {
        if (value == null) writeNull();
        else writeLong(value);
    }

    public void writeBytea(byte[] value) {
        if (value == null) writeNull();
        else reserve(Math.addExact(4, value.length)).putInt(value.length).put(value);
    }

    public void writeText(String value) {
        writeBytea(value == null ? null : BinaryCodecSupport.sanitizePostgresText(value).getBytes(StandardCharsets.UTF_8));
    }

    public void writeUuid(UUID value) {
        if (value == null) writeNull();
        else reserve(20).putInt(16).putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits());
    }

    private void seal() {
        if (!finished) {
            reserve(2).putShort((short) -1);
            finished = true;
        }
    }

    /** A detached copy for public callers; mutations must not affect subsequent finish() calls. */
    public byte[] finish() {
        seal();
        return Arrays.copyOf(out.array(), out.position());
    }

    /** One-shot view of the written region for synchronous pgJDBC COPY, never exposed outside the write path. */
    ByteBuffer payload() {
        seal();
        return out.duplicate().flip();
    }
}
