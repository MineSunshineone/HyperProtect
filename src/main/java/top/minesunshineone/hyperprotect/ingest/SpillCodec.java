package top.minesunshineone.hyperprotect.ingest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.consumer.ConsumerRecord;
import net.coreprotect.consumer.QueuePayload;

/** Ephemeral, bounded wire format; unsupported Bukkit objects remain in the live queue. */
public final class SpillCodec {
    private SpillCodec() {}
    static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final int MAX_ELEMENTS = 4096;

    // Value type tags for compact binary spill codec
    private static final byte TAG_NULL = 0;
    private static final byte TAG_STRING = 1;
    private static final byte TAG_INT = 2;
    private static final byte TAG_LONG = 3;
    private static final byte TAG_BOOL = 4;
    private static final byte TAG_MATERIAL = 5;
    private static final byte TAG_LOCATION = 6;
    private static final byte TAG_PAYLOAD = 8;
    private static final byte TAG_OBJECT_ARRAY = 9;
    private static final byte TAG_UUID = 10;

    private static final byte TAG_EMPTY_INVENTORY = 11;
    private static final byte TAG_MESSAGE = 12;
    private static final byte TAG_PLAYER_KILL = 13;
    private static final byte TAG_SIGN = 14;

    public static byte[] encodeRecord(ConsumerRecord record) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
            DataOutputStream out = newBoundedOutputStream(baos);
            out.writeLong(record.storageToken().getMostSignificantBits());
            out.writeLong(record.storageToken().getLeastSignificantBits());
            out.writeInt(record.id());
            if (!writeUserArray(out, record.user())
                    || !writeDataArray(out, record.data())
                    || !writeValue(out, record.object(), 0)) {
                return null;
            }
            out.flush();
            return baos.toByteArray();
        }
        catch (IOException e) {
            return null;
        }
    }

    private static DataOutputStream newBoundedOutputStream(ByteArrayOutputStream baos) {
        return new DataOutputStream(new java.io.OutputStream() {
            @Override
            public void write(int value) throws IOException {
                if (baos.size() >= MAX_FRAME) {
                    throw new IOException("Spill frame too large");
                }
                baos.write(value);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                if (length > MAX_FRAME - baos.size()) {
                    throw new IOException("Spill frame too large");
                }
                baos.write(bytes, offset, length);
            }
        });
    }

    private static boolean writeUserArray(DataOutputStream out, String[] user) throws IOException {
        if (user == null) {
            out.writeInt(-1);
            return true;
        }
        if (user.length > MAX_ELEMENTS) {
            return false;
        }
        out.writeInt(user.length);
        for (String u : user) {
            writeNullableString(out, u);
        }
        return true;
    }

    private static boolean writeDataArray(DataOutputStream out, Object[] data) throws IOException {
        if (data == null) {
            out.writeInt(-1);
            return true;
        }
        if (data.getClass() != Object[].class || data.length > MAX_ELEMENTS) {
            return false;
        }
        out.writeInt(data.length);
        for (Object elem : data) {
            if (!writeValue(out, elem, 0)) {
                return false;
            }
        }
        return true;
    }

    public static ConsumerRecord decodeRecord(byte[] bytes) {
        if (bytes == null || bytes.length > MAX_FRAME) return null;
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            long msb = in.readLong();
            long lsb = in.readLong();
            UUID token = new UUID(msb, lsb);
            int id = in.readInt();

            int userLen = readArrayLength(in, true);
            String[] user = null;
            if (userLen >= 0) {
                user = new String[userLen];
                for (int i = 0; i < userLen; i++) {
                    user[i] = readNullableString(in);
                }
            }

            int dataLen = readArrayLength(in, true);
            Object[] data = null;
            if (dataLen >= 0) {
                data = new Object[dataLen];
                for (int i = 0; i < dataLen; i++) {
                    data[i] = readValue(in, 0);
                }
            }

            Object obj = readValue(in, 0);
            if (in.available() != 0) return null;
            return new ConsumerRecord(token, id, data, user, obj);
        }
        catch (IOException e) {
            return null;
        }
    }

    private static boolean writeValue(DataOutputStream out, Object val, int depth) throws IOException {
        if (depth > 6) {
            return false;
        }
        if (val == null) {
            out.writeByte(TAG_NULL);
            return true;
        }
        if (writeScalarValue(out, val)) {
            return true;
        }
        return writeCompoundValue(out, val, depth);
    }

    private static boolean writeScalarValue(DataOutputStream out, Object val) throws IOException {
        if (val instanceof String s) {
            out.writeByte(TAG_STRING);
            writeLengthPrefixedString(out, s);
            return true;
        }
        if (val instanceof Integer i) {
            out.writeByte(TAG_INT);
            out.writeInt(i);
            return true;
        }
        if (val instanceof Long l) {
            out.writeByte(TAG_LONG);
            out.writeLong(l);
            return true;
        }
        if (val instanceof Boolean b) {
            out.writeByte(TAG_BOOL);
            out.writeBoolean(b);
            return true;
        }
        if (val instanceof Material m) {
            out.writeByte(TAG_MATERIAL);
            out.writeUTF(m.name());
            return true;
        }
        if (val instanceof UUID u) {
            out.writeByte(TAG_UUID);
            out.writeLong(u.getMostSignificantBits());
            out.writeLong(u.getLeastSignificantBits());
            return true;
        }
        if (val instanceof Location loc) {
            out.writeByte(TAG_LOCATION);
            writeNullableString(out, loc.getWorld() != null ? loc.getWorld().getName() : null);
            out.writeInt(loc.getBlockX());
            out.writeInt(loc.getBlockY());
            out.writeInt(loc.getBlockZ());
            return true;
        }
        return false;
    }

    private static boolean writeCompoundValue(DataOutputStream out, Object val, int depth) throws IOException {
        if (val instanceof QueuePayload qp) {
            out.writeByte(TAG_PAYLOAD);
            return writeValue(out, QueuePayload.primary(qp), depth + 1)
                    && writeValue(out, QueuePayload.detail(qp), depth + 1);
        }
        if (val instanceof ItemStack[] slots) {
            return writeEmptyInventory(out, slots);
        }
        if (val instanceof AuditPayload.Message message) {
            out.writeByte(TAG_MESSAGE);
            out.writeLong(message.timestamp());
            return writeValue(out, message.location(), depth + 1);
        }
        if (val instanceof AuditPayload.PlayerKill kill) {
            out.writeByte(TAG_PLAYER_KILL);
            writeNullableString(out, kill.victim());
            return writeValue(out, kill.location(), depth + 1);
        }
        if (val instanceof AuditPayload.Sign sign) {
            writeSignPayload(out, sign);
            return true;
        }
        // Never erase the runtime array type. Unhandled typed arrays stay live.
        if (val instanceof Object[] arr && val.getClass() == Object[].class) {
            return writeObjectArray(out, arr, depth);
        }
        return false; // Live unserializable object -> keep in memory
    }

    private static boolean writeEmptyInventory(DataOutputStream out, ItemStack[] slots) throws IOException {
        if (slots.length > MAX_ELEMENTS) {
            return false;
        }
        for (ItemStack slot : slots) {
            if (slot != null) {
                return false;
            }
        }
        out.writeByte(TAG_EMPTY_INVENTORY);
        out.writeInt(slots.length);
        return true;
    }

    private static void writeSignPayload(DataOutputStream out, AuditPayload.Sign sign) throws IOException {
        out.writeByte(TAG_SIGN);
        out.writeInt(sign.secondaryColor());
        out.writeInt(sign.flags());
        out.writeBoolean(sign.waxed());
        out.writeBoolean(sign.front());
        for (String line : sign.lines()) {
            writeNullableString(out, line);
        }
    }

    private static boolean writeObjectArray(DataOutputStream out, Object[] arr, int depth) throws IOException {
        if (arr.length > MAX_ELEMENTS) {
            return false;
        }
        out.writeByte(TAG_OBJECT_ARRAY);
        out.writeInt(arr.length);
        for (Object e : arr) {
            if (!writeValue(out, e, depth + 1)) {
                return false;
            }
        }
        return true;
    }

    private static Object readValue(DataInputStream in, int depth) throws IOException {
        if (depth > 6) {
            throw new IOException("Excessive nesting depth in spill payload");
        }
        byte tag = in.readByte();
        switch (tag) {
            case TAG_NULL:
                return null;
            case TAG_STRING:
                return readLengthPrefixedString(in);
            case TAG_INT:
                return in.readInt();
            case TAG_LONG:
                return in.readLong();
            case TAG_BOOL:
                return in.readBoolean();
            case TAG_MATERIAL:
                return Material.getMaterial(in.readUTF());
            case TAG_UUID:
                return new UUID(in.readLong(), in.readLong());
            case TAG_LOCATION: {
                String worldName = readNullableString(in);
                int x = in.readInt();
                int y = in.readInt();
                int z = in.readInt();
                return new Location(resolveWorld(worldName), x, y, z);
            }
            case TAG_PAYLOAD: {
                Object primary = readValue(in, depth + 1);
                Object detail = readValue(in, depth + 1);
                return new QueuePayload(primary, detail);
            }
            case TAG_EMPTY_INVENTORY: {
                int size = in.readInt();
                if (size < 0 || size > MAX_ELEMENTS) throw new IOException("Invalid empty inventory");
                return new ItemStack[size];
            }
            case TAG_MESSAGE: {
                long time = in.readLong();
                return new AuditPayload.Message(time, readLocation(in, depth));
            }
            case TAG_PLAYER_KILL: {
                String victim = readNullableString(in);
                return new AuditPayload.PlayerKill(readLocation(in, depth), victim);
            }
            case TAG_SIGN: {
                int secondary = in.readInt(), flags = in.readInt();
                boolean waxed = in.readBoolean(), front = in.readBoolean();
                String[] lines = new String[8];
                for (int i = 0; i < lines.length; i++) lines[i] = readNullableString(in);
                return new AuditPayload.Sign(secondary, flags, waxed, front, lines);
            }
            case TAG_OBJECT_ARRAY: {
                int len = readArrayLength(in, false);
                Object[] arr = new Object[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = readValue(in, depth + 1);
                }
                return arr;
            }
            default:
                throw new IOException("Unknown spill value tag: " + tag);
        }
    }

    private static Location readLocation(DataInputStream in, int depth) throws IOException {
        Object value = readValue(in, depth + 1);
        if (value == null) return null;
        if (value instanceof Location location) return location;
        throw new IOException("Invalid event location");
    }

    private static int readArrayLength(DataInputStream in, boolean nullable) throws IOException {
        int length = in.readInt();
        if (length < (nullable ? -1 : 0) || length > MAX_ELEMENTS || length > in.available()) {
            throw new IOException("Invalid spill array length");
        }
        return length;
    }

    private static World resolveWorld(String worldName) {
        if (worldName == null || worldName.isEmpty()) {
            return null;
        }
        try {
            return Bukkit.getServer() != null ? Bukkit.getWorld(worldName) : null;
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeNullableString(DataOutputStream out, String value) throws IOException {
        if (value == null) {
            out.writeBoolean(false);
        }
        else {
            out.writeBoolean(true);
            writeLengthPrefixedString(out, value);
        }
    }

    private static String readNullableString(DataInputStream in) throws IOException {
        return in.readBoolean() ? readLengthPrefixedString(in) : null;
    }

    private static void writeLengthPrefixedString(DataOutputStream out, String value) throws IOException {
        if (value.length() > 1024 * 1024) throw new IOException("String exceeds spill budget");
        byte[] utf = value.getBytes(StandardCharsets.UTF_8);
        if (utf.length > 1024 * 1024) throw new IOException("String exceeds spill budget");
        out.writeInt(utf.length);
        out.write(utf);
    }

    private static String readLengthPrefixedString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > 1024 * 1024 || len > in.available()) {
            throw new IOException("Invalid string length: " + len);
        }
        byte[] utf = in.readNBytes(len);
        if (utf.length < len) {
            throw new EOFException("Truncated string payload");
        }
        return new String(utf, StandardCharsets.UTF_8);
    }
}
