package net.coreprotect.utility.serialize;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import io.airlift.compress.MalformedInputException;
import io.airlift.compress.lz4.Lz4Compressor;
import io.airlift.compress.lz4.Lz4Decompressor;
import org.bukkit.DyeColor;
import org.bukkit.FireworkEffect;
import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.configuration.serialization.ConfigurationSerializable;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.bukkit.potion.PotionEffectType;

import net.coreprotect.bukkit.BukkitAdapter;

public final class BinaryCodecSupport {

    enum CompactDoubleType {
        ZERO,
        ONE,
        INTEGER,
        FLOAT,
        RAW
    }

    public static final int MAX_ENCODED_LENGTH = 256 * 1024;
    static final int MAX_RAW_LENGTH = 2 * 1024 * 1024;
    public static final int MAX_CONTAINER_LENGTH = 4096;
    public static final int MAX_DEPTH = 16;
    public static final int LZ4_COMPRESS_THRESHOLD = 128;
    public static final byte HEADER_UNCOMPRESSED = 0x00;
    public static final byte HEADER_LZ4 = 0x01;
    public static final int DEFAULT_MAX_TEXT_UTF8_BYTES = 1024;

    static final int CODEC_VERSION = 1;
    static final int TAG_NULL = 0;
    static final int TAG_FALSE = 1;
    static final int TAG_TRUE = 2;
    static final int TAG_INTEGER = 3;
    static final int TAG_STRING = 4;
    static final int TAG_LIST = 5;
    static final int TAG_MAP = 6;
    static final int TAG_BYTE = 7;
    static final int TAG_SHORT = 8;
    static final int TAG_LONG = 9;
    static final int TAG_FLOAT = 10;
    static final int TAG_DOUBLE = 11;
    static final int TAG_SPECIAL_DOUBLE = 12;
    static final int TAG_UUID = 13;
    static final int TAG_BYTE_ARRAY = 14;
    static final int TAG_INT_ARRAY = 15;
    static final int TAG_LONG_ARRAY = 16;
    static final int TAG_SET = 17;
    static final int TAG_DYE_COLOR = 18;
    static final int TAG_FIREWORK_TYPE = 19;
    static final int TAG_CONFIGURATION = 20;
    static final int TAG_ENUM = 21;
    static final int TAG_DOUBLE_ZERO = 22;
    static final int TAG_DOUBLE_ONE = 23;
    static final int TAG_DOUBLE_INTEGER = 24;
    static final int TAG_DOUBLE_FLOAT = 25;

    static final int STRING_LITERAL = 0;
    static final int STRING_DICTIONARY_VALUE = 1;
    static final int STRING_MINECRAFT = 2;
    static final int STRING_REFERENCE = 3;
    static final String MINECRAFT_PREFIX = "minecraft:";

    static final String[] DYE_COLORS = {
            "WHITE", "ORANGE", "MAGENTA", "LIGHT_BLUE", "YELLOW", "LIME", "PINK", "GRAY",
            "LIGHT_GRAY", "CYAN", "PURPLE", "BLUE", "BROWN", "GREEN", "RED", "BLACK"
    };
    static final String[] FIREWORK_TYPES = {
            "BALL", "BALL_LARGE", "STAR", "CREEPER", "BURST"
    };

    private static final ThreadLocal<Lz4Compressor> LZ4_COMPRESSOR = ThreadLocal.withInitial(Lz4Compressor::new);
    private static final ThreadLocal<Lz4Decompressor> LZ4_DECOMPRESSOR = ThreadLocal.withInitial(Lz4Decompressor::new);
    private static final String BUKKIT_PACKAGE = "org.bukkit.";
    private static final String PAPER_PACKAGE = "io.papermc.paper.";

    record ConfigurationValue(String alias, Map<String, Object> values) {
    }

    private BinaryCodecSupport() {
        throw new IllegalStateException("Support class");
    }

    static boolean isPlatformConfigurationType(Class<?> type) {
        String name = type.getName();
        return ConfigurationSerializable.class.isAssignableFrom(type)
                && type.getClassLoader() == ConfigurationSerializable.class.getClassLoader()
                && (name.startsWith("org.bukkit.") || name.startsWith("io.papermc.paper.") || name.startsWith("com.destroystokyo.paper."));
    }

    static ConfigurationValue configurationValue(ConfigurationSerializable value, String description) {
        Class<? extends ConfigurationSerializable> type = value.getClass();
        if (!isPlatformConfigurationType(type)) {
            throw new IllegalArgumentException("Disallowed configuration-serializable " + description + " type " + type.getName());
        }
        String alias = ConfigurationSerialization.getAlias(type);
        Map<String, Object> serialized = value.serialize();
        if (serialized == null) {
            throw new IllegalArgumentException("Configuration-serializable " + description + " value is null " + alias);
        }
        return new ConfigurationValue(alias, serialized);
    }

    static Object restoreConfiguration(String alias, Map<String, Object> serialized) {
        Class<? extends ConfigurationSerializable> type = ConfigurationSerialization.getClassByAlias(alias);
        if (type != null && isPlatformConfigurationType(type)) {
            try {
                Object value = ConfigurationSerialization.deserializeObject(serialized, type);
                if (value != null) {
                    return value;
                }
            }
            catch (RuntimeException | LinkageError ignored) {
            }
        }
        return serialized;
    }

    static EnumValue enumValue(Enum<?> value, String description) {
        Class<?> type = value.getDeclaringClass();
        if (!isPlatformEnumType(type)) {
            throw new IllegalArgumentException("Disallowed " + description + " enum " + type.getName());
        }
        String name = type.getName();
        return new EnumValue(name.startsWith(BUKKIT_PACKAGE) ? name.substring(BUKKIT_PACKAGE.length()) : name, value.name());
    }

    private static boolean isPlatformEnumType(Class<?> type) {
        String name = type.getName();
        return type.getClassLoader() == ConfigurationSerializable.class.getClassLoader()
                && (name.startsWith(PAPER_PACKAGE) || (name.startsWith(BUKKIT_PACKAGE) && !name.startsWith("org.bukkit.craftbukkit.")));
    }

    static final class EnumValue {
        final String typeName;
        final String constant;

        EnumValue(String typeName, String constant) {
            this.typeName = typeName;
            this.constant = constant;
            if (typeName.isEmpty() || constant.isEmpty() || qualifiedType().startsWith("org.bukkit.craftbukkit.")) {
                throw new IllegalArgumentException("Invalid metadata enum " + typeName + "." + constant);
            }
        }

        private String qualifiedType() {
            return typeName.startsWith(PAPER_PACKAGE) ? typeName : BUKKIT_PACKAGE + typeName;
        }

        Object restore() {
            String qualifiedType = qualifiedType();
            try {
                Class<?> type = Class.forName(qualifiedType, false, ConfigurationSerializable.class.getClassLoader());
                if (isPlatformEnumType(type)) {
                    if (type.isEnum()) {
                        Object value = BukkitAdapter.getLegacyEnumValue(type, constant);
                        if (value != null) {
                            return value;
                        }
                    }
                    else if (Keyed.class.isAssignableFrom(type)) {
                        String key = "minecraft:" + constant.toLowerCase(Locale.ROOT);
                        Object value = BukkitAdapter.resolveRegistryValue(BukkitAdapter.ADAPTER, key, type);
                        if (value != null) {
                            return value;
                        }
                    }
                }
            }
            catch (ClassNotFoundException | RuntimeException | LinkageError ignored) {
            }
            return constant;
        }
    }

    static List<Object> restoreValues(List<Object> values) {
        return restoreValues(values, 0);
    }

    private static List<Object> restoreValues(List<Object> values, int depth) {
        requireDepth("Metadata", depth);
        List<Object> restored = new ArrayList<>(values.size());
        for (Object value : values) {
            restored.add(restoreValue(value, depth + 1));
        }
        return restored;
    }

    @SuppressWarnings("unchecked")
    private static Object restoreValue(Object value, int depth) {
        requireDepth("Metadata", depth);
        if (value instanceof EnumValue enumVal) {
            return enumVal.restore();
        }
        if (value instanceof ConfigurationValue configuration) {
            Map<String, Object> fields = new LinkedHashMap<>(configuration.values());
            fields.replaceAll((key, fieldValue) -> restoreValue(fieldValue, depth + 1));
            return restoreConfiguration(configuration.alias(), fields);
        }
        if (value instanceof List<?>) {
            return restoreValues((List<Object>) value, depth + 1);
        }
        if (value instanceof Map<?, ?> fields) {
            return restoreMapValues(fields, depth);
        }
        if (value instanceof Set<?> elements) {
            return restoreSetValues(elements, depth);
        }
        return value;
    }

    private static Map<Object, Object> restoreMapValues(Map<?, ?> fields, int depth) {
        Map<Object, Object> restored = new LinkedHashMap<>();
        fields.forEach((key, fieldValue) -> {
            Object resolved = restoreValue(key, depth + 1);
            if (resolved != key && (fields.containsKey(resolved) || restored.containsKey(resolved))) {
                resolved = key;
            }
            restored.put(resolved, restoreValue(fieldValue, depth + 1));
        });
        return restored;
    }

    private static Set<Object> restoreSetValues(Set<?> elements, int depth) {
        Set<Object> restored = new LinkedHashSet<>();
        for (Object element : elements) {
            Object resolved = restoreValue(element, depth + 1);
            if (resolved != element && (elements.contains(resolved) || restored.contains(resolved))) {
                resolved = element;
            }
            restored.add(resolved);
        }
        return restored;
    }

    static String mapKey(Object value, String description) {
        if (value instanceof String || value instanceof NamespacedKey) {
            return value.toString();
        }
        if (value instanceof Keyed || value instanceof Sound || value instanceof PotionEffectType) {
            return registryKey(value, description);
        }
        throw new IllegalArgumentException("Unsupported " + description + " map key " + (value == null ? "null" : value.getClass().getName()));
    }

    static String registryKey(Object value, String description) {
        try {
            Object key = BukkitAdapter.ADAPTER.getRegistryKey(value);
            if (key instanceof String) {
                return requireKey((String) key);
            }
        }
        catch (RuntimeException | LinkageError ignored) {
        }
        if (value instanceof Keyed) {
            NamespacedKey key = ((Keyed) value).getKey();
            if (key != null) {
                return key.toString();
            }
        }
        if (value instanceof Sound && value instanceof Enum<?>) {
            return requireKey("minecraft:" + ((Enum<?>) value).name().toLowerCase(Locale.ROOT).replace('_', '.'));
        }
        if (value instanceof PotionEffectType) {
            @SuppressWarnings({ "deprecation", "removal" })
            String name = ((PotionEffectType) value).getName();
            if (name != null && !name.isEmpty()) {
                return requireKey("minecraft:" + name.toLowerCase(Locale.ROOT));
            }
        }
        throw new IllegalArgumentException("Unable to determine registry key for " + description + " type " + value.getClass().getName());
    }

    @SuppressWarnings({ "deprecation", "removal" })
    static NamespacedKey parseNamespacedKey(String value) {
        int separator = value.indexOf(':');
        if (separator <= 0 || separator == value.length() - 1 || value.indexOf(':', separator + 1) >= 0) {
            throw new IllegalArgumentException("Invalid namespaced key " + value);
        }
        return new NamespacedKey(value.substring(0, separator), value.substring(separator + 1));
    }

    static String requireKey(String value) {
        parseNamespacedKey(value);
        return value;
    }

    static Map<String, Integer> stringIdentifiers(String description, String[] dictionary) {
        Map<String, Integer> identifiers = new HashMap<>();
        for (int index = 0; index < dictionary.length; index++) {
            if (identifiers.put(dictionary[index], index) != null) {
                throw new IllegalStateException("Duplicate " + description + " dictionary value " + dictionary[index]);
            }
        }
        return Collections.unmodifiableMap(identifiers);
    }

    static int compareBytes(byte[] first, byte[] second) {
        int length = Math.min(first.length, second.length);
        for (int index = 0; index < length; index++) {
            int difference = Byte.toUnsignedInt(first[index]) - Byte.toUnsignedInt(second[index]);
            if (difference != 0) {
                return difference;
            }
        }
        return Integer.compare(first.length, second.length);
    }

    static CompactDoubleType compactDoubleType(double value) {
        long bits = Double.doubleToLongBits(value);
        if (bits == Double.doubleToLongBits(0.0)) {
            return CompactDoubleType.ZERO;
        }
        if (bits == Double.doubleToLongBits(1.0)) {
            return CompactDoubleType.ONE;
        }
        if (value != 0.0 && value >= Long.MIN_VALUE && value <= Long.MAX_VALUE && (double) (long) value == value) {
            return CompactDoubleType.INTEGER;
        }
        if ((double) (float) value == value) {
            return CompactDoubleType.FLOAT;
        }
        return CompactDoubleType.RAW;
    }

    static void requireDepth(String description, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException(description + " exceeds the maximum nesting depth");
        }
    }

    static int unsignedVarSize(long value) {
        int size = 1;
        while ((value & ~0x7fL) != 0) {
            size++;
            value >>>= 7;
        }
        return size;
    }

    static int requireIdentifier(int id) {
        if (id < 0) {
            throw new IllegalArgumentException("Unsupported metadata enum value");
        }
        return id;
    }

    static int colorIdentifier(String value) {
        for (int index = 0; index < DYE_COLORS.length; index++) {
            if (DYE_COLORS[index].equals(value)) {
                return index;
            }
        }
        return -1;
    }

    static int fireworkIdentifier(String value) {
        for (int index = 0; index < FIREWORK_TYPES.length; index++) {
            if (FIREWORK_TYPES[index].equals(value)) {
                return index;
            }
        }
        return -1;
    }

    static String sanitizeMetadataText(String raw) {
        String text = sanitizePostgresText(raw);
        StringBuilder repaired = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isSurrogate(c)) {
                continue;
            }
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
                continue;
            }
            if (repaired == null) {
                repaired = new StringBuilder(text);
            }
            repaired.setCharAt(i, '\uFFFD');
        }
        return repaired == null ? text : repaired.toString();
    }

    static void validateUnicode(String description, String value) {
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (Character.isHighSurrogate(character)) {
                if (++index >= value.length() || !Character.isLowSurrogate(value.charAt(index))) {
                    throw new IllegalArgumentException(description + " contains an unpaired Unicode surrogate");
                }
            }
            else if (Character.isLowSurrogate(character)) {
                throw new IllegalArgumentException(description + " contains an unpaired Unicode surrogate");
            }
        }
    }

    /**
     * Strips all NUL ({@code \u0000}) characters from text before PostgreSQL persistence or codec encoding.
     * PostgreSQL {@code TEXT}/{@code VARCHAR} rejects NUL bytes and aborts the entire transaction/COPY batch.
     */
    public static String sanitizePostgresText(String text) {
        if (text == null || text.indexOf('\0') < 0) {
            return text;
        }
        StringBuilder cleaned = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\0') {
                cleaned.append(c);
            }
        }
        return cleaned.toString();
    }

    /**
     * Strips NUL characters and enforces a UTF-8 byte length ceiling without splitting surrogate pairs or multi-byte
     * code points.
     */
    public static String sanitizePostgresText(String text, int maxUtf8Bytes) {
        String sanitized = sanitizePostgresText(text);
        if (sanitized == null || maxUtf8Bytes <= 0) {
            return sanitized;
        }
        if (sanitized.length() * 3 <= maxUtf8Bytes) {
            return sanitized;
        }
        int utf8Bytes = 0;
        int i = 0;
        while (i < sanitized.length()) {
            int cp = sanitized.codePointAt(i);
            int cpBytes = utf8Length(cp);
            if (utf8Bytes + cpBytes > maxUtf8Bytes) {
                return sanitized.substring(0, i);
            }
            utf8Bytes += cpBytes;
            i += Character.charCount(cp);
        }
        return sanitized;
    }

    private static int utf8Length(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }

    /**
     * Wraps a payload with a 1-byte header ({@link #HEADER_UNCOMPRESSED} or {@link #HEADER_LZ4}).
     * Payloads exceeding {@link #LZ4_COMPRESS_THRESHOLD} are LZ4-compressed whenever compression reduces size.
     */
    public static byte[] compress(byte[] payload) {
        if (payload == null) {
            return null;
        }
        if (payload.length > MAX_RAW_LENGTH) {
            throw new IllegalArgumentException("Payload exceeds maximum raw length of " + MAX_RAW_LENGTH + " bytes");
        }
        if (payload.length > LZ4_COMPRESS_THRESHOLD) {
            byte[] compressed = tryLz4Envelope(payload);
            if (compressed != null && compressed.length < payload.length + 1) {
                return compressed;
            }
        }
        if (payload.length >= MAX_ENCODED_LENGTH) throw new IllegalArgumentException("Metadata exceeds stored byte budget");
        byte[] wrapped = new byte[payload.length + 1];
        wrapped[0] = HEADER_UNCOMPRESSED;
        System.arraycopy(payload, 0, wrapped, 1, payload.length);
        return wrapped;
    }

    /**
     * Compresses a magic-prefixed codec payload into a 1-byte {@link #HEADER_LZ4} envelope only when
     * {@code payload.length > LZ4_COMPRESS_THRESHOLD} and the envelope is strictly smaller than {@code payload}.
     * Otherwise returns {@code payload} unchanged (zero overhead for small blobs).
     */
    public static byte[] compressIfBeneficial(byte[] payload) {
        if (payload == null) {
            return null;
        }
        if (payload.length > MAX_RAW_LENGTH) {
            throw new IllegalArgumentException("Payload exceeds maximum raw length of " + MAX_RAW_LENGTH + " bytes");
        }
        if (payload.length > LZ4_COMPRESS_THRESHOLD) {
            byte[] compressed = tryLz4Envelope(payload);
            if (compressed != null && compressed.length < payload.length) {
                return compressed;
            }
        }
        if (payload.length > MAX_ENCODED_LENGTH) throw new IllegalArgumentException("Metadata exceeds stored byte budget");
        return payload;
    }

    private static byte[] tryLz4Envelope(byte[] payload) {
        Lz4Compressor compressor = LZ4_COMPRESSOR.get();
        int maxCompressed = compressor.maxCompressedLength(payload.length);
        int lengthHeaderSize = unsignedVarSize(payload.length);
        byte[] buffer = new byte[1 + lengthHeaderSize + maxCompressed];
        buffer[0] = HEADER_LZ4;
        int offset = writeUnsignedVarInt(buffer, 1, payload.length);
        int compressedLength = compressor.compress(payload, 0, payload.length, buffer, offset, maxCompressed);
        int totalLength = offset + compressedLength;
        if (totalLength > MAX_ENCODED_LENGTH) {
            return null;
        }
        return Arrays.copyOf(buffer, totalLength);
    }

    /**
     * Transparently unwraps a 1-byte header payload ({@link #HEADER_UNCOMPRESSED} or {@link #HEADER_LZ4}) or returns
     * raw unprefixed codec bytes unchanged. Enforces {@link #MAX_ENCODED_LENGTH} before allocation to prevent LZ4
     * decompression bomb OOM attacks.
     */
    public static byte[] decompress(byte[] data) {
        if (data == null) {
            return null;
        }
        if (data.length > MAX_ENCODED_LENGTH) {
            throw new IllegalArgumentException("Compressed payload exceeds maximum size of " + MAX_ENCODED_LENGTH + " bytes");
        }
        if (data.length == 0) {
            return data;
        }
        byte flag = data[0];
        if (flag == HEADER_UNCOMPRESSED) {
            return Arrays.copyOfRange(data, 1, data.length);
        }
        if (flag == HEADER_LZ4) {
            return decompressLz4Envelope(data);
        }
        return data;
    }

    private static byte[] decompressLz4Envelope(byte[] data) {
        if (data.length < 3) {
            throw new IllegalArgumentException("Truncated LZ4 payload");
        }
        int position = 1;
        long uncompressedLengthLong = 0;
        int shift = 0;
        int bytesRead = 0;
        boolean done = false;
        while (position < data.length && bytesRead < 5) {
            int current = Byte.toUnsignedInt(data[position++]);
            uncompressedLengthLong |= (long) (current & 0x7F) << shift;
            bytesRead++;
            if ((current & 0x80) == 0) {
                done = true;
                break;
            }
            shift += 7;
        }
        if (!done || uncompressedLengthLong <= 0 || uncompressedLengthLong > MAX_RAW_LENGTH) {
            throw new IllegalArgumentException("Invalid or oversized LZ4 uncompressed length: " + uncompressedLengthLong);
        }
        if (unsignedVarSize(uncompressedLengthLong) != bytesRead) {
            throw new IllegalArgumentException("Non-canonical LZ4 uncompressed length header");
        }
        int uncompressedLength = (int) uncompressedLengthLong;
        int compressedLength = data.length - position;
        if (compressedLength <= 0) {
            throw new IllegalArgumentException("Missing LZ4 compressed body");
        }
        byte[] output = new byte[uncompressedLength];
        try {
            int actual = LZ4_DECOMPRESSOR.get().decompress(data, position, compressedLength, output, 0, uncompressedLength);
            if (actual != uncompressedLength) {
                throw new IllegalArgumentException("LZ4 decompressed length mismatch: expected " + uncompressedLength + ", got " + actual);
            }
            return output;
        }
        catch (MalformedInputException exception) {
            throw new IllegalArgumentException("Malformed LZ4 payload", exception);
        }
    }

    static boolean matchesEnvelopeMagic(byte[] data, int magicFirst, int magicSecond) {
        if (data == null || data.length < 2 || data.length > MAX_ENCODED_LENGTH) {
            return false;
        }
        if (Byte.toUnsignedInt(data[0]) == magicFirst && Byte.toUnsignedInt(data[1]) == magicSecond) {
            return true;
        }
        if (data[0] == HEADER_UNCOMPRESSED) {
            return data.length >= 3
                    && Byte.toUnsignedInt(data[1]) == magicFirst
                    && Byte.toUnsignedInt(data[2]) == magicSecond;
        }
        if (data[0] == HEADER_LZ4) {
            try {
                byte[] raw = decompressLz4Envelope(data);
                return raw.length >= 2
                        && Byte.toUnsignedInt(raw[0]) == magicFirst
                        && Byte.toUnsignedInt(raw[1]) == magicSecond;
            }
            catch (IllegalArgumentException ignored) {
                return false;
            }
        }
        return false;
    }

    private static int writeUnsignedVarInt(byte[] target, int offset, int value) {
        long v = value & 0xFFFFFFFFL;
        while ((v & ~0x7FL) != 0) {
            target[offset++] = (byte) (((int) v & 0x7F) | 0x80);
            v >>>= 7;
        }
        target[offset++] = (byte) v;
        return offset;
    }

    static class Output {

        private final String description;
        private byte[] data;
        private int size;

        Output(String description) {
            this(description, 128);
        }

        Output(String description, int initialCapacity) {
            this.description = description;
            this.data = new byte[initialCapacity];
        }

        final void write(int value) {
            requireCapacity(1);
            data[size++] = (byte) value;
        }

        final void write(byte[] value, int offset, int length) {
            Objects.checkFromIndexSize(offset, length, value.length);
            requireCapacity(length);
            System.arraycopy(value, offset, data, size, length);
            size += length;
        }

        final byte[] toByteArray() {
            return Arrays.copyOf(data, size);
        }

        final void writeInt(int value) {
            write(value >>> 24);
            write(value >>> 16);
            write(value >>> 8);
            write(value);
        }

        final void writeLong(long value) {
            write((int) (value >>> 56));
            write((int) (value >>> 48));
            write((int) (value >>> 40));
            write((int) (value >>> 32));
            write((int) (value >>> 24));
            write((int) (value >>> 16));
            write((int) (value >>> 8));
            write((int) value);
        }

        final void writeLength(int value) {
            if (value < 0 || value > MAX_CONTAINER_LENGTH) {
                throw new IllegalArgumentException(description + " collection exceeds the maximum size");
            }
            writeVarUnsigned(value);
        }

        final void writeByteLength(int value) {
            if (value < 0 || value > MAX_RAW_LENGTH) {
                throw new IllegalArgumentException(description + " binary value exceeds the maximum size");
            }
            writeVarUnsigned(value);
        }

        final void writeZigZag(long value) {
            writeVarUnsigned((value << 1) ^ (value >> 63));
        }

        final void writeVarUnsigned(long value) {
            while ((value & ~0x7fL) != 0) {
                write(((int) value & 0x7f) | 0x80);
                value >>>= 7;
            }
            write((int) value);
        }

        private void requireCapacity(int additional) {
            if (additional < 0 || size > MAX_RAW_LENGTH - additional) {
                throw new IllegalArgumentException(description + " exceeds the maximum encoded size");
            }
            int required = size + additional;
            if (required > data.length) {
                data = Arrays.copyOf(data, Math.max(required, Math.min(MAX_RAW_LENGTH, data.length << 1)));
            }
        }
    }

    static class Input {

        private final byte[] data;
        private final String description;
        private final String valueDescription;
        private int position;

        Input(byte[] data, String description) {
            this.data = data;
            this.description = description;
            this.valueDescription = description.toLowerCase(Locale.ROOT);
        }

        final int[] readIntArray() {
            int length = readLength("integer array");
            int[] values = new int[length];
            for (int index = 0; index < length; index++) {
                values[index] = checkedInteger(readZigZag());
            }
            return values;
        }

        final long[] readLongArray() {
            int length = readLength("long array");
            long[] values = new long[length];
            for (int index = 0; index < length; index++) {
                values[index] = readZigZag();
            }
            return values;
        }

        final float readFloat() {
            int bits = readInt();
            float value = Float.intBitsToFloat(bits);
            if (Float.floatToIntBits(value) != bits) {
                throw new IllegalArgumentException(description + " contains a noncanonical float");
            }
            return value;
        }

        final double readRawDouble() {
            long bits = readLong();
            double value = Double.longBitsToDouble(bits);
            if (!Double.isFinite(value) || compactDoubleType(value) != CompactDoubleType.RAW) {
                throw new IllegalArgumentException(description + " contains a noncanonical double");
            }
            return value;
        }

        final double readIntegralDouble() {
            long integer = readZigZag();
            double value = integer;
            if ((long) value != integer || compactDoubleType(value) != CompactDoubleType.INTEGER) {
                throw new IllegalArgumentException(description + " contains a noncanonical integral double");
            }
            return value;
        }

        final double readFloatDouble() {
            float value = readFloat();
            double result = value;
            if (!Double.isFinite(result) || compactDoubleType(result) != CompactDoubleType.FLOAT) {
                throw new IllegalArgumentException(description + " contains a noncanonical float-backed double");
            }
            return result;
        }

        final double readSpecialDouble() {
            switch (readUnsignedByte()) {
                case 0:
                    return Double.NaN;
                case 1:
                    return Double.POSITIVE_INFINITY;
                case 2:
                    return Double.NEGATIVE_INFINITY;
                default:
                    throw new IllegalArgumentException("Invalid special double " + valueDescription + " value");
            }
        }

        final int readLength(String valueType) {
            long value = readVarUnsigned();
            if (value < 0 || value > MAX_CONTAINER_LENGTH) {
                throw new IllegalArgumentException(description + " " + valueType + " exceeds the maximum size");
            }
            return (int) value;
        }

        final int readByteLength() {
            long value = readVarUnsigned();
            if (value < 0 || value > MAX_RAW_LENGTH) {
                throw new IllegalArgumentException(description + " binary value exceeds the maximum size");
            }
            return (int) value;
        }

        final byte[] readBytes(int length) {
            if (length > remaining()) {
                throw new IllegalArgumentException(description + " value exceeds the remaining input");
            }
            byte[] value = new byte[length];
            System.arraycopy(data, position, value, 0, length);
            position += length;
            return value;
        }

        final String readUtf8(int length) {
            if (length > remaining()) {
                throw new IllegalArgumentException(description + " string exceeds the remaining input");
            }
            try {
                String value = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(data, position, length))
                        .toString();
                position += length;
                return value;
            }
            catch (CharacterCodingException exception) {
                throw new IllegalArgumentException(description + " string is not valid UTF-8", exception);
            }
        }

        final int readUnsignedByte() {
            if (position >= data.length) {
                throw new IllegalArgumentException(description + " ended unexpectedly");
            }
            return Byte.toUnsignedInt(data[position++]);
        }

        final int readInt() {
            return readUnsignedByte() << 24
                    | readUnsignedByte() << 16
                    | readUnsignedByte() << 8
                    | readUnsignedByte();
        }

        final long readLong() {
            return (long) readUnsignedByte() << 56
                    | (long) readUnsignedByte() << 48
                    | (long) readUnsignedByte() << 40
                    | (long) readUnsignedByte() << 32
                    | (long) readUnsignedByte() << 24
                    | (long) readUnsignedByte() << 16
                    | (long) readUnsignedByte() << 8
                    | readUnsignedByte();
        }

        final long readZigZag() {
            long value = readVarUnsigned();
            return (value >>> 1) ^ -(value & 1);
        }

        final long readVarUnsigned() {
            long value = 0;
            for (int index = 0, shift = 0; index < 10; index++, shift += 7) {
                int current = readUnsignedByte();
                if (index == 9 && (current & 0xfe) != 0) {
                    throw new IllegalArgumentException(description + " variable integer is out of range");
                }
                value |= (long) (current & 0x7f) << shift;
                if ((current & 0x80) == 0) {
                    if (unsignedVarSize(value) != index + 1) {
                        throw new IllegalArgumentException(description + " variable integer is not canonical");
                    }
                    return value;
                }
            }
            throw new IllegalArgumentException(description + " variable integer is too long");
        }

        final int remaining() {
            return data.length - position;
        }

        final int position() {
            return position;
        }

        final byte[] bytesSince(int start) {
            if (start < 0 || start > position) {
                throw new IllegalArgumentException("Invalid binary input range");
            }
            return Arrays.copyOfRange(data, start, position);
        }

        final short checkedShort(long value) {
            if (value < Short.MIN_VALUE || value > Short.MAX_VALUE) {
                throw new IllegalArgumentException(description + " short is out of range");
            }
            return (short) value;
        }

        final int checkedInteger(long value) {
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(description + " integer is out of range");
            }
            return (int) value;
        }

        final void requireEnd() {
            if (position != data.length) {
                throw new IllegalArgumentException(description + " contains trailing bytes");
            }
        }
    }

    private record EncodedValue(Object value, byte[] encoded) {
    }

    private record EncodedEntry(Object key, Object value, byte[] encodedKey) {
    }

    static class MetadataOutput extends Output {

        private final String metadataDescription;
        private final String lowerDescription;
        private final Map<String, Integer> stringIdentifiers;
        private final Map<String, Integer> localStringIdentifiers = new HashMap<>();

        MetadataOutput(String description, int initialCapacity, Map<String, Integer> stringIdentifiers) {
            super(description, initialCapacity);
            this.metadataDescription = description;
            this.lowerDescription = description.toLowerCase(Locale.ROOT);
            this.stringIdentifiers = stringIdentifiers;
        }

        protected MetadataOutput createIsolatedOutput() {
            return new MetadataOutput(metadataDescription, 256, stringIdentifiers);
        }

        protected boolean writeCustomMap(Map<?, ?> map, int depth) {
            return false;
        }

        final byte[] encodeIsolated(Object value, int depth) {
            MetadataOutput isolated = createIsolatedOutput();
            isolated.writeValue(value, depth);
            return isolated.toByteArray();
        }

        final void writeString(String value) {
            String sanitized = sanitizeMetadataText(value);
            validateUnicode(metadataDescription, sanitized);
            Integer dictionaryIdentifier = stringIdentifiers.get(sanitized);
            if (dictionaryIdentifier != null) {
                writeVarUnsigned(((long) dictionaryIdentifier << 2) | STRING_DICTIONARY_VALUE);
                return;
            }

            byte[] bytes;
            int stringType;
            if (sanitized.startsWith(MINECRAFT_PREFIX) && sanitized.length() > MINECRAFT_PREFIX.length()) {
                bytes = sanitized.substring(MINECRAFT_PREFIX.length()).getBytes(StandardCharsets.UTF_8);
                stringType = STRING_MINECRAFT;
            }
            else {
                bytes = sanitized.getBytes(StandardCharsets.UTF_8);
                stringType = STRING_LITERAL;
            }
            long literalCode = ((long) bytes.length << 2) | stringType;
            int literalSize = unsignedVarSize(literalCode) + bytes.length;
            Integer localIdentifier = localStringIdentifiers.get(sanitized);
            if (localIdentifier != null) {
                long referenceCode = ((long) localIdentifier << 2) | STRING_REFERENCE;
                if (unsignedVarSize(referenceCode) < literalSize) {
                    writeVarUnsigned(referenceCode);
                    return;
                }
            }

            writeVarUnsigned(literalCode);
            write(bytes, 0, bytes.length);
            if (!sanitized.isEmpty() && localIdentifier == null) {
                if (localStringIdentifiers.size() >= MAX_CONTAINER_LENGTH) {
                    throw new IllegalArgumentException(metadataDescription + " string table exceeds the maximum size");
                }
                localStringIdentifiers.put(sanitized, localStringIdentifiers.size());
            }
        }

        final void writeValue(Object value, int depth) {
            requireDepth(metadataDescription, depth);
            if (value == null) {
                write(TAG_NULL);
            }
            else if (value instanceof Boolean boolValue) {
                write(boolValue ? TAG_TRUE : TAG_FALSE);
            }
            else if (value instanceof String || value instanceof NamespacedKey) {
                write(TAG_STRING);
                writeString(value.toString());
            }
            else if (!writeNumericOrUuidValue(value) && !writePrimitiveArrayValue(value)) {
                writeStructuredValue(value, depth);
            }
        }

        private boolean writeNumericOrUuidValue(Object value) {
            if (value instanceof Integer intVal) {
                write(TAG_INTEGER);
                writeZigZag(intVal);
                return true;
            }
            if (value instanceof Double doubleVal) {
                writeCompactDouble(doubleVal);
                return true;
            }
            if (value instanceof Byte byteVal) {
                write(TAG_BYTE);
                write(byteVal);
                return true;
            }
            if (value instanceof Short shortVal) {
                write(TAG_SHORT);
                writeZigZag(shortVal);
                return true;
            }
            if (value instanceof Long longVal) {
                write(TAG_LONG);
                writeZigZag(longVal);
                return true;
            }
            if (value instanceof Float floatVal) {
                write(TAG_FLOAT);
                writeInt(Float.floatToIntBits(floatVal));
                return true;
            }
            if (value instanceof UUID uuid) {
                write(TAG_UUID);
                writeLong(uuid.getMostSignificantBits());
                writeLong(uuid.getLeastSignificantBits());
                return true;
            }
            return false;
        }

        private boolean writePrimitiveArrayValue(Object value) {
            if (value instanceof byte[] bytes) {
                write(TAG_BYTE_ARRAY);
                writeByteLength(bytes.length);
                write(bytes, 0, bytes.length);
                return true;
            }
            if (value instanceof int[] values) {
                write(TAG_INT_ARRAY);
                writeLength(values.length);
                for (int item : values) {
                    writeZigZag(item);
                }
                return true;
            }
            if (value instanceof long[] values) {
                write(TAG_LONG_ARRAY);
                writeLength(values.length);
                for (long item : values) {
                    writeZigZag(item);
                }
                return true;
            }
            return false;
        }

        private void writeStructuredValue(Object value, int depth) {
            if (writePlatformValue(value, depth)) {
                return;
            }
            if (value instanceof Set<?> setValues) {
                writeSet(setValues, depth);
            }
            else if (value instanceof Collection<?> values) {
                write(TAG_LIST);
                writeLength(values.size());
                for (Object item : values) {
                    writeValue(item, depth + 1);
                }
            }
            else if (value instanceof Map<?, ?> map) {
                if (!writeCustomMap(map, depth)) {
                    write(TAG_MAP);
                    writeMapBody(map, depth);
                }
            }
            else {
                throw new IllegalArgumentException("Unsupported " + lowerDescription + " value " + value.getClass().getName());
            }
        }

        private boolean writePlatformValue(Object value, int depth) {
            if (value instanceof DyeColor dye) {
                write(TAG_DYE_COLOR);
                write(requireIdentifier(colorIdentifier(dye.name())));
                return true;
            }
            if (value instanceof FireworkEffect.Type fireworkType) {
                write(TAG_FIREWORK_TYPE);
                write(requireIdentifier(fireworkIdentifier(fireworkType.name())));
                return true;
            }
            if (value instanceof ConfigurationValue configVal) {
                writeConfigurationValue(configVal, depth);
                return true;
            }
            if (value instanceof ConfigurationSerializable serializable) {
                writeConfigurationValue(configurationValue(serializable, metadataDescription), depth);
                return true;
            }
            if (value instanceof Keyed || value instanceof Sound || value instanceof PotionEffectType) {
                write(TAG_STRING);
                writeString(registryKey(value, metadataDescription));
                return true;
            }
            if (value instanceof EnumValue enumVal) {
                writeEnum(enumVal);
                return true;
            }
            if (value instanceof Enum<?> rawEnum) {
                writeEnum(enumValue(rawEnum, metadataDescription));
                return true;
            }
            return false;
        }

        final void writeCompactDouble(double value) {
            if (!Double.isFinite(value)) {
                write(TAG_SPECIAL_DOUBLE);
                write(Double.isNaN(value) ? 0 : (value > 0 ? 1 : 2));
                return;
            }
            switch (compactDoubleType(value)) {
                case ZERO:
                    write(TAG_DOUBLE_ZERO);
                    break;
                case ONE:
                    write(TAG_DOUBLE_ONE);
                    break;
                case INTEGER:
                    write(TAG_DOUBLE_INTEGER);
                    writeZigZag((long) value);
                    break;
                case FLOAT:
                    write(TAG_DOUBLE_FLOAT);
                    writeInt(Float.floatToIntBits((float) value));
                    break;
                case RAW:
                    write(TAG_DOUBLE);
                    writeLong(Double.doubleToLongBits(value));
                    break;
                default:
                    throw new IllegalStateException("Unsupported compact double type");
            }
        }

        private void writeConfigurationValue(ConfigurationValue configuration, int depth) {
            write(TAG_CONFIGURATION);
            writeString(configuration.alias());
            writeStringMapBody(configuration.values(), depth);
        }

        private void writeEnum(EnumValue value) {
            write(TAG_ENUM);
            writeString(value.typeName);
            writeString(value.constant);
        }

        private void writeSet(Set<?> values, int depth) {
            List<EncodedValue> sorted = new ArrayList<>(values.size());
            for (Object element : values) {
                sorted.add(new EncodedValue(element, encodeIsolated(element, depth + 1)));
            }
            sorted.sort(Comparator.comparing(EncodedValue::encoded, BinaryCodecSupport::compareBytes));
            write(TAG_SET);
            writeLength(sorted.size());
            byte[] previous = null;
            for (EncodedValue entry : sorted) {
                if (previous != null && compareBytes(previous, entry.encoded()) == 0) {
                    throw new IllegalArgumentException(metadataDescription + " set contains duplicate encoded values");
                }
                writeValue(entry.value(), depth + 1);
                previous = entry.encoded();
            }
        }

        private void writeMapBody(Map<?, ?> values, int depth) {
            List<EncodedEntry> entries = new ArrayList<>(values.size());
            for (Map.Entry<?, ?> entry : values.entrySet()) {
                entries.add(new EncodedEntry(entry.getKey(), entry.getValue(), encodeIsolated(entry.getKey(), depth + 1)));
            }
            entries.sort(Comparator.comparing(EncodedEntry::encodedKey, BinaryCodecSupport::compareBytes));
            writeLength(entries.size());
            byte[] previous = null;
            for (EncodedEntry entry : entries) {
                if (previous != null && compareBytes(previous, entry.encodedKey()) == 0) {
                    throw new IllegalArgumentException(metadataDescription + " map contains duplicate encoded keys");
                }
                writeValue(entry.key(), depth + 1);
                writeValue(entry.value(), depth + 1);
                previous = entry.encodedKey();
            }
        }

        private void writeStringMapBody(Map<?, ?> values, int depth) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : values.entrySet()) {
                String key = sanitizeMetadataText(mapKey(entry.getKey(), metadataDescription));
                validateUnicode(metadataDescription, key);
                if (sorted.containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate " + lowerDescription + " map key " + key);
                }
                sorted.put(key, entry.getValue());
            }
            writeLength(sorted.size());
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                writeString(entry.getKey());
                writeValue(entry.getValue(), depth + 1);
            }
        }
    }

    static class MetadataInput extends Input {

        private final String metadataDescription;
        private final String lowerDescription;
        private final String[] stringDictionary;
        private final Map<String, Integer> stringIdentifiers;
        private final boolean strictCanonical;
        private final List<String> localStrings = new ArrayList<>();
        private final Map<String, Integer> localStringIdentifiers = new HashMap<>();

        MetadataInput(byte[] data, String description, String[] stringDictionary,
                Map<String, Integer> stringIdentifiers, boolean strictCanonical) {
            super(data, description);
            this.metadataDescription = description;
            this.lowerDescription = description.toLowerCase(Locale.ROOT);
            this.stringDictionary = stringDictionary;
            this.stringIdentifiers = stringIdentifiers;
            this.strictCanonical = strictCanonical;
        }

        protected byte[] encodeIsolatedForCanonicalCheck(Object value, int depth) {
            throw new UnsupportedOperationException("Canonical re-encoding is not configured");
        }

        protected Object readCustomValue(int type, int depth) {
            throw new IllegalArgumentException("Unsupported " + lowerDescription + " value type " + type);
        }

        final Object readValue(int depth) {
            requireDepth(metadataDescription, depth);
            int type = readUnsignedByte();
            if (type == TAG_NULL) {
                return null;
            }
            if (type <= TAG_SPECIAL_DOUBLE) {
                return readBasicTag(type, depth);
            }
            return readExtendedTag(type, depth);
        }

        private Object readBasicTag(int type, int depth) {
            switch (type) {
                case TAG_FALSE:
                    return false;
                case TAG_TRUE:
                    return true;
                case TAG_INTEGER:
                    return checkedInteger(readZigZag());
                case TAG_STRING:
                    return readString();
                case TAG_LIST:
                    return readList(depth);
                case TAG_MAP:
                    return readMap(depth);
                case TAG_BYTE:
                    return (byte) readUnsignedByte();
                case TAG_SHORT:
                    return checkedShort(readZigZag());
                case TAG_LONG:
                    return readZigZag();
                case TAG_FLOAT:
                    return readFloat();
                case TAG_DOUBLE:
                    return readRawDouble();
                case TAG_SPECIAL_DOUBLE:
                    return readSpecialDouble();
                default:
                    return readCustomValue(type, depth);
            }
        }

        private Object readExtendedTag(int type, int depth) {
            switch (type) {
                case TAG_UUID:
                    return new UUID(readLong(), readLong());
                case TAG_BYTE_ARRAY:
                    return readBytes(readByteLength());
                case TAG_INT_ARRAY:
                    return readIntArray();
                case TAG_LONG_ARRAY:
                    return readLongArray();
                case TAG_SET:
                    return readSet(depth);
                case TAG_DYE_COLOR:
                    return readDyeColor();
                case TAG_FIREWORK_TYPE:
                    return readFireworkType();
                case TAG_CONFIGURATION:
                    return new ConfigurationValue(readString(), readStringMap(depth));
                case TAG_ENUM:
                    return new EnumValue(readString(), readString());
                case TAG_DOUBLE_ZERO:
                    return 0.0D;
                case TAG_DOUBLE_ONE:
                    return 1.0D;
                case TAG_DOUBLE_INTEGER:
                    return readIntegralDouble();
                case TAG_DOUBLE_FLOAT:
                    return readFloatDouble();
                default:
                    return readCustomValue(type, depth);
            }
        }

        final List<Object> readList(int depth) {
            int length = readLength("list");
            List<Object> values = new ArrayList<>(Math.min(length, 1024));
            for (int index = 0; index < length; index++) {
                values.add(readValue(depth + 1));
            }
            return values;
        }

        final Map<Object, Object> readMap(int depth) {
            int length = readLength("map");
            Map<Object, Object> values = new LinkedHashMap<>(Math.min(length, 1024));
            byte[] previous = null;
            for (int index = 0; index < length; index++) {
                Object key = readValue(depth + 1);
                if (strictCanonical) {
                    previous = requireCanonicalMapKey(values, previous, key, depth + 1);
                }
                values.put(key, readValue(depth + 1));
            }
            return values;
        }

        private byte[] requireCanonicalMapKey(Map<Object, Object> values, byte[] previous, Object key, int depth) {
            byte[] encodedKey = encodeIsolatedForCanonicalCheck(key, depth);
            if (previous != null && compareBytes(previous, encodedKey) >= 0) {
                throw new IllegalArgumentException(metadataDescription + " map keys are not canonical");
            }
            if (values.containsKey(key)) {
                throw new IllegalArgumentException(metadataDescription + " map contains duplicate keys");
            }
            return encodedKey;
        }

        final Map<String, Object> readStringMap(int depth) {
            int length = readLength(strictCanonical ? "map" : "configuration map");
            Map<String, Object> values = new LinkedHashMap<>(Math.min(length, 1024));
            String previous = null;
            for (int index = 0; index < length; index++) {
                String key = readString();
                if (strictCanonical && previous != null && previous.compareTo(key) >= 0) {
                    throw new IllegalArgumentException(metadataDescription + " map keys are not canonical");
                }
                values.put(key, readValue(depth + 1));
                previous = key;
            }
            return values;
        }

        final Set<Object> readSet(int depth) {
            int length = readLength("set");
            Set<Object> values = new LinkedHashSet<>(Math.min(length, 1024));
            byte[] previous = null;
            for (int index = 0; index < length; index++) {
                Object value = readValue(depth + 1);
                if (strictCanonical) {
                    previous = requireCanonicalSetElement(values, previous, value, depth + 1);
                }
                else {
                    values.add(value);
                }
            }
            return values;
        }

        private byte[] requireCanonicalSetElement(Set<Object> values, byte[] previous, Object value, int depth) {
            byte[] encoded = encodeIsolatedForCanonicalCheck(value, depth);
            if (previous != null && compareBytes(previous, encoded) >= 0) {
                throw new IllegalArgumentException(metadataDescription + " set values are not canonical");
            }
            if (!values.add(value)) {
                throw new IllegalArgumentException(metadataDescription + " set contains duplicate values");
            }
            return encoded;
        }

        final DyeColor readDyeColor() {
            int identifier = readUnsignedByte();
            if (identifier >= DYE_COLORS.length) {
                throw new IllegalArgumentException("Unknown " + lowerDescription + " dye color " + identifier);
            }
            return DyeColor.valueOf(DYE_COLORS[identifier]);
        }

        final FireworkEffect.Type readFireworkType() {
            int identifier = readUnsignedByte();
            if (identifier >= FIREWORK_TYPES.length) {
                throw new IllegalArgumentException("Unknown " + lowerDescription + " firework type " + identifier);
            }
            return FireworkEffect.Type.valueOf(FIREWORK_TYPES[identifier]);
        }

        final String readString() {
            long code = readVarUnsigned();
            int kind = (int) (code & 0x3L);
            long value = code >>> 2;
            if (kind == STRING_DICTIONARY_VALUE) {
                if (value >= stringDictionary.length) {
                    throw new IllegalArgumentException("Unknown " + lowerDescription + " string dictionary index " + value);
                }
                return stringDictionary[(int) value];
            }
            if (kind == STRING_REFERENCE) {
                return readReferencedString(code, value);
            }
            if (kind != STRING_MINECRAFT && kind != STRING_LITERAL) {
                throw new IllegalArgumentException("Unsupported " + lowerDescription + " string kind " + kind);
            }
            if (value > Integer.MAX_VALUE || value > remaining()) {
                throw new IllegalArgumentException(metadataDescription + " string exceeds the remaining input");
            }
            String decoded = readUtf8((int) value);
            String result = (kind == STRING_MINECRAFT) ? MINECRAFT_PREFIX + decoded : decoded;
            if (strictCanonical) {
                recordCanonicalString(result, kind, code, (int) value);
            }
            else if (!result.isEmpty()) {
                recordLocalString(result, false);
            }
            return result;
        }

        private String readReferencedString(long code, long value) {
            if (value >= localStrings.size()) {
                throw new IllegalArgumentException("Unknown " + lowerDescription + " string reference " + value);
            }
            String result = localStrings.get((int) value);
            if (strictCanonical && unsignedVarSize(code) >= literalSize(result)) {
                throw new IllegalArgumentException(metadataDescription + " string reference is not canonical");
            }
            return result;
        }

        private void recordCanonicalString(String result, int kind, long code, int byteLength) {
            boolean minecraft = result.startsWith(MINECRAFT_PREFIX) && result.length() > MINECRAFT_PREFIX.length();
            if ((kind == STRING_MINECRAFT) != minecraft) {
                throw new IllegalArgumentException(metadataDescription + " string prefix is not canonical");
            }
            if (stringIdentifiers.containsKey(result)) {
                throw new IllegalArgumentException(metadataDescription + " dictionary string is not canonical");
            }
            int encodedSize = unsignedVarSize(code) + byteLength;
            Integer identifier = localStringIdentifiers.get(result);
            if (identifier != null) {
                long reference = ((long) identifier << 2) | STRING_REFERENCE;
                if (unsignedVarSize(reference) < encodedSize) {
                    throw new IllegalArgumentException(metadataDescription + " repeated string is not canonical");
                }
            }
            else if (!result.isEmpty()) {
                recordLocalString(result, true);
            }
        }

        private void recordLocalString(String result, boolean trackIndexMap) {
            if (localStrings.size() >= MAX_CONTAINER_LENGTH) {
                throw new IllegalArgumentException(metadataDescription + " string table exceeds the maximum size");
            }
            if (trackIndexMap) {
                localStringIdentifiers.put(result, localStrings.size());
            }
            localStrings.add(result);
        }

        private static int literalSize(String value) {
            byte[] bytes;
            int stringType;
            if (value.startsWith(MINECRAFT_PREFIX) && value.length() > MINECRAFT_PREFIX.length()) {
                bytes = value.substring(MINECRAFT_PREFIX.length()).getBytes(StandardCharsets.UTF_8);
                stringType = STRING_MINECRAFT;
            }
            else {
                bytes = value.getBytes(StandardCharsets.UTF_8);
                stringType = STRING_LITERAL;
            }
            return unsignedVarSize(((long) bytes.length << 2) | stringType) + bytes.length;
        }
    }
}
