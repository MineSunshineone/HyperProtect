package net.coreprotect.utility.serialize;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import org.bukkit.DyeColor;
import org.bukkit.FireworkEffect;
import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.configuration.serialization.ConfigurationSerializable;
import org.bukkit.potion.PotionEffectType;

/**
 * Compact, bounded, NUL-safe binary codec for item and container metadata ({@code co_container.metadata},
 * {@code co_entity_container.metadata}, {@code co_item.data}).
 *
 * <p>Uses magic header {@code "CI"} + version {@code 1}, an item-metadata focused static dictionary + local string
 * back-references, enforces strict bounds ({@link BinaryCodecSupport#MAX_DEPTH},
 * {@link BinaryCodecSupport#MAX_CONTAINER_LENGTH}, {@link BinaryCodecSupport#MAX_ENCODED_LENGTH}), strips NUL bytes
 * for PostgreSQL safety, and transparently applies LZ4 compression via {@link BinaryCodecSupport#compressIfBeneficial}
 * for payloads exceeding {@link BinaryCodecSupport#LZ4_COMPRESS_THRESHOLD}.
 */
public final class ItemMetaCodec {

    private static final String DESCRIPTION = "Item metadata";
    private static final int MAGIC_FIRST = 'C';
    private static final int MAGIC_SECOND = 'I';
    private static final int VERSION = 1;

    private static final int NULL = 0;
    private static final int FALSE = 1;
    private static final int TRUE = 2;
    private static final int INTEGER = 3;
    private static final int STRING = 4;
    private static final int LIST = 5;
    private static final int MAP = 6;
    private static final int BYTE = 7;
    private static final int SHORT = 8;
    private static final int LONG = 9;
    private static final int FLOAT = 10;
    private static final int DOUBLE = 11;
    private static final int SPECIAL_DOUBLE = 12;
    private static final int UUID_VALUE = 13;
    private static final int BYTE_ARRAY = 14;
    private static final int INT_ARRAY = 15;
    private static final int LONG_ARRAY = 16;
    private static final int SET = 17;
    private static final int DYE_COLOR = 18;
    private static final int FIREWORK_TYPE = 19;
    private static final int CONFIGURATION = 20;
    private static final int ENUM = 21;
    private static final int DOUBLE_ZERO = 22;
    private static final int DOUBLE_ONE = 23;
    private static final int DOUBLE_INTEGER = 24;
    private static final int DOUBLE_FLOAT = 25;

    private static final int STRING_LITERAL = 0;
    private static final int STRING_DICTIONARY_VALUE = 1;
    private static final int STRING_MINECRAFT = 2;
    private static final int STRING_REFERENCE = 3;
    private static final String MINECRAFT_PREFIX = "minecraft:";

    private static final String[] DYE_COLORS = {
            "WHITE", "ORANGE", "MAGENTA", "LIGHT_BLUE", "YELLOW", "LIME", "PINK", "GRAY",
            "LIGHT_GRAY", "CYAN", "PURPLE", "BLUE", "BROWN", "GREEN", "RED", "BLACK"
    };
    private static final String[] FIREWORK_TYPES = {
            "BALL", "BALL_LARGE", "STAR", "CREEPER", "BURST"
    };
    private static final String[] STRING_DICTIONARY = {
            "meta-type",
            "UNSPECIFIC",
            "BOOK",
            "BOOK_SIGNED",
            "ENCHANTED",
            "POTION",
            "LEATHER_ARMOR",
            "TILE_ENTITY",
            "FIREWORK",
            "FIREWORK_EFFECT",
            "SKULL",
            "BANNER",
            "CROSSBOW",
            "MAP",
            "enchants",
            "stored-enchants",
            "display-name",
            "item-name",
            "lore",
            "repair-cost",
            "Damage",
            "unbreakable",
            "custom-model-data",
            "item-flags",
            "attribute-modifiers",
            "modifiers",
            "amount",
            "operation",
            "key",
            "slot",
            "facing",
            "color",
            "ALPHA",
            "RED",
            "GREEN",
            "BLUE",
            "potion-type",
            "effect",
            "duration",
            "amplifier",
            "ambient",
            "has-particles",
            "has-icon",
            "pattern",
            "base-color",
            "trim",
            "material",
            "power",
            "flicker",
            "trail",
            "type",
            "pages",
            "author",
            "title",
            "generation",
            "internal",
            "unhandled",
            "blockMaterial",
            "map-id",
            "PublicBukkitValues",
            "minecraft:unbreaking",
            "minecraft:mending",
            "minecraft:efficiency",
            "minecraft:silk_touch",
            "minecraft:protection",
            "minecraft:fortune",
            "minecraft:sharpness",
            "minecraft:looting",
            "minecraft:feather_falling",
            "minecraft:respiration",
            "minecraft:aqua_affinity",
            "minecraft:depth_strider",
            "minecraft:fire_aspect",
            "minecraft:sweeping_edge",
            "minecraft:power",
            "minecraft:infinity",
            "minecraft:flame",
            "minecraft:punch",
            "minecraft:smite",
            "minecraft:thorns",
            "minecraft:loyalty",
            "minecraft:riptide",
            "minecraft:impaling",
            "minecraft:channeling",
            "hp:ce_id",
            "hp:base_mat",
            "hp:raw_item"
    };
    private static final Map<String, Integer> STRING_IDENTIFIERS = BinaryCodecSupport.stringIdentifiers(DESCRIPTION, STRING_DICTIONARY);

    private ItemMetaCodec() {
        throw new IllegalStateException("Codec class");
    }

    /**
     * Encodes arbitrary item/container metadata (typically {@code List<List<Map<String, Object>>>} from
     * {@link ItemMetaHandler#serialize}) into a compact, NUL-safe, LZ4-compressed binary payload.
     */
    @SuppressWarnings("unchecked")
    public static byte[] encode(Object metadata) {
        if (metadata == null) {
            return null;
        }
        List<Object> list;
        if (metadata instanceof List<?>) {
            list = (List<Object>) metadata;
        }
        else {
            list = Collections.singletonList(metadata);
        }
        return encodeList(list);
    }

    public static byte[] encodeList(List<Object> metadata) {
        Objects.requireNonNull(metadata, "metadata");
        BinaryOutput output = new BinaryOutput();
        output.write(MAGIC_FIRST);
        output.write(MAGIC_SECOND);
        output.write(VERSION);
        encodeValue(output, metadata, 1);
        return BinaryCodecSupport.compressIfBeneficial(output.toByteArray());
    }

    public static List<Object> decode(byte[] encoded) {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length > BinaryCodecSupport.MAX_ENCODED_LENGTH) {
            throw new IllegalArgumentException("Item metadata exceeds the maximum encoded size");
        }
        byte[] payload = BinaryCodecSupport.decompress(encoded);
        if (BlockMetaCodec.isDecompressedBlockMeta(payload)) {
            return BlockMetaCodec.decodeDecompressed(payload, true);
        }
        try {
            BinaryInput input = new BinaryInput(payload);
            input.readHeader();
            Object value = input.readValue(1);
            input.requireEnd();
            if (!(value instanceof List<?>)) {
                throw new IllegalArgumentException("Item metadata root is not a list");
            }
            @SuppressWarnings("unchecked")
            List<Object> list = (List<Object>) value;
            return BinaryCodecSupport.restoreValues(list);
        }
        catch (StackOverflowError error) {
            throw new IllegalArgumentException("Item metadata exceeds the maximum nesting depth", error);
        }
    }

    public static boolean isEncoded(byte[] data) {
        return BinaryCodecSupport.matchesEnvelopeMagic(data, MAGIC_FIRST, MAGIC_SECOND);
    }

    private static void encodeValue(BinaryOutput output, Object value, int depth) {
        BinaryCodecSupport.requireDepth(DESCRIPTION, depth);
        if (value == null) {
            output.write(NULL);
        }
        else if (value instanceof Boolean) {
            output.write((Boolean) value ? TRUE : FALSE);
        }
        else if (value instanceof String) {
            output.write(STRING);
            output.writeString((String) value);
        }
        else if (value instanceof Integer) {
            output.write(INTEGER);
            output.writeZigZag((Integer) value);
        }
        else if (value instanceof Double) {
            encodeDouble(output, (Double) value);
        }
        else if (value instanceof Byte) {
            output.write(BYTE);
            output.write((Byte) value);
        }
        else if (value instanceof Short) {
            output.write(SHORT);
            output.writeZigZag((Short) value);
        }
        else if (value instanceof Long) {
            output.write(LONG);
            output.writeZigZag((Long) value);
        }
        else if (value instanceof Float) {
            output.write(FLOAT);
            output.writeInt(Float.floatToIntBits((Float) value));
        }
        else if (value instanceof UUID) {
            UUID uuid = (UUID) value;
            output.write(UUID_VALUE);
            output.writeLong(uuid.getMostSignificantBits());
            output.writeLong(uuid.getLeastSignificantBits());
        }
        else if (value instanceof byte[]) {
            byte[] bytes = (byte[]) value;
            output.write(BYTE_ARRAY);
            output.writeByteLength(bytes.length);
            output.write(bytes, 0, bytes.length);
        }
        else if (value instanceof int[]) {
            int[] values = (int[]) value;
            output.write(INT_ARRAY);
            output.writeLength(values.length);
            for (int item : values) {
                output.writeZigZag(item);
            }
        }
        else if (value instanceof long[]) {
            long[] values = (long[]) value;
            output.write(LONG_ARRAY);
            output.writeLength(values.length);
            for (long item : values) {
                output.writeZigZag(item);
            }
        }
        else if (value instanceof DyeColor) {
            output.write(DYE_COLOR);
            output.write(BinaryCodecSupport.requireIdentifier(colorIdentifier(((DyeColor) value).name())));
        }
        else if (value instanceof FireworkEffect.Type) {
            output.write(FIREWORK_TYPE);
            output.write(BinaryCodecSupport.requireIdentifier(fireworkIdentifier(((FireworkEffect.Type) value).name())));
        }
        else if (value instanceof NamespacedKey) {
            output.write(STRING);
            output.writeString(value.toString());
        }
        else if (value instanceof BinaryCodecSupport.ConfigurationValue) {
            encodeConfigurationValue(output, (BinaryCodecSupport.ConfigurationValue) value, depth);
        }
        else if (value instanceof ConfigurationSerializable) {
            encodeConfigurationValue(output, BinaryCodecSupport.configurationValue((ConfigurationSerializable) value, DESCRIPTION), depth);
        }
        else if (value instanceof Keyed || value instanceof Sound || value instanceof PotionEffectType) {
            output.write(STRING);
            output.writeString(BinaryCodecSupport.registryKey(value, DESCRIPTION));
        }
        else if (value instanceof BinaryCodecSupport.EnumValue) {
            encodeEnum(output, (BinaryCodecSupport.EnumValue) value);
        }
        else if (value instanceof Enum<?>) {
            encodeEnum(output, BinaryCodecSupport.enumValue((Enum<?>) value, DESCRIPTION));
        }
        else if (value instanceof Set<?>) {
            encodeSet(output, (Set<?>) value, depth);
        }
        else if (value instanceof Collection<?>) {
            Collection<?> values = (Collection<?>) value;
            output.write(LIST);
            output.writeLength(values.size());
            for (Object item : values) {
                encodeValue(output, item, depth + 1);
            }
        }
        else if (value instanceof Map<?, ?>) {
            output.write(MAP);
            encodeMapBody(output, (Map<?, ?>) value, depth);
        }
        else {
            throw new IllegalArgumentException("Unsupported item metadata value " + value.getClass().getName());
        }
    }

    private static void encodeDouble(BinaryOutput output, double value) {
        if (!Double.isFinite(value)) {
            output.write(SPECIAL_DOUBLE);
            output.write(Double.isNaN(value) ? 0 : value > 0 ? 1 : 2);
            return;
        }
        switch (BinaryCodecSupport.compactDoubleType(value)) {
            case ZERO:
                output.write(DOUBLE_ZERO);
                break;
            case ONE:
                output.write(DOUBLE_ONE);
                break;
            case INTEGER:
                output.write(DOUBLE_INTEGER);
                output.writeZigZag((long) value);
                break;
            case FLOAT:
                output.write(DOUBLE_FLOAT);
                output.writeInt(Float.floatToIntBits((float) value));
                break;
            case RAW:
                output.write(DOUBLE);
                output.writeLong(Double.doubleToLongBits(value));
                break;
            default:
                throw new IllegalStateException("Unsupported compact double type");
        }
    }

    private static void encodeConfigurationValue(BinaryOutput output, BinaryCodecSupport.ConfigurationValue configuration, int depth) {
        output.write(CONFIGURATION);
        output.writeString(configuration.alias());
        encodeStringMapBody(output, configuration.values(), depth);
    }

    private static void encodeEnum(BinaryOutput output, BinaryCodecSupport.EnumValue value) {
        output.write(ENUM);
        output.writeString(value.typeName);
        output.writeString(value.constant);
    }

    private static void encodeSet(BinaryOutput output, Set<?> values, int depth) {
        List<EncodedValue> sorted = new ArrayList<>(values.size());
        for (Object value : values) {
            sorted.add(new EncodedValue(value, encodeIsolated(value, depth + 1)));
        }
        sorted.sort(Comparator.comparing(EncodedValue::encoded, BinaryCodecSupport::compareBytes));
        output.write(SET);
        output.writeLength(sorted.size());
        byte[] previous = null;
        for (EncodedValue entry : sorted) {
            if (previous != null && BinaryCodecSupport.compareBytes(previous, entry.encoded) == 0) {
                throw new IllegalArgumentException("Item metadata set contains duplicate encoded values");
            }
            encodeValue(output, entry.value, depth + 1);
            previous = entry.encoded;
        }
    }

    private static void encodeMapBody(BinaryOutput output, Map<?, ?> values, int depth) {
        List<EncodedEntry> entries = new ArrayList<>(values.size());
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            entries.add(new EncodedEntry(entry.getKey(), entry.getValue(), encodeIsolated(entry.getKey(), depth + 1)));
        }
        entries.sort(Comparator.comparing(EncodedEntry::encodedKey, BinaryCodecSupport::compareBytes));
        output.writeLength(entries.size());
        byte[] previous = null;
        for (EncodedEntry entry : entries) {
            if (previous != null && BinaryCodecSupport.compareBytes(previous, entry.encodedKey) == 0) {
                throw new IllegalArgumentException("Item metadata map contains duplicate encoded keys");
            }
            encodeValue(output, entry.key, depth + 1);
            encodeValue(output, entry.value, depth + 1);
            previous = entry.encodedKey;
        }
    }

    private static void encodeStringMapBody(BinaryOutput output, Map<?, ?> values, int depth) {
        Map<String, Object> sorted = new TreeMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            String key = BinaryCodecSupport.sanitizeMetadataText(BinaryCodecSupport.mapKey(entry.getKey(), DESCRIPTION));
            BinaryCodecSupport.validateUnicode(DESCRIPTION, key);
            if (sorted.containsKey(key)) {
                throw new IllegalArgumentException("Duplicate item metadata map key " + key);
            }
            sorted.put(key, entry.getValue());
        }
        output.writeLength(sorted.size());
        for (Map.Entry<String, Object> entry : sorted.entrySet()) {
            output.writeString(entry.getKey());
            encodeValue(output, entry.getValue(), depth + 1);
        }
    }

    private static byte[] encodeIsolated(Object value, int depth) {
        BinaryOutput output = new BinaryOutput();
        encodeValue(output, value, depth);
        return output.toByteArray();
    }

    private static int colorIdentifier(String value) {
        for (int index = 0; index < DYE_COLORS.length; index++) {
            if (DYE_COLORS[index].equals(value)) {
                return index;
            }
        }
        throw new IllegalArgumentException("Unknown dye color " + value);
    }

    private static int fireworkIdentifier(String value) {
        for (int index = 0; index < FIREWORK_TYPES.length; index++) {
            if (FIREWORK_TYPES[index].equals(value)) {
                return index;
            }
        }
        throw new IllegalArgumentException("Unknown firework type " + value);
    }

    private record EncodedValue(Object value, byte[] encoded) {
    }

    private record EncodedEntry(Object key, Object value, byte[] encodedKey) {
    }

    private static final class BinaryOutput extends BinaryCodecSupport.Output {
        private final Map<String, Integer> localStringIdentifiers = new HashMap<>();

        private BinaryOutput() {
            super(DESCRIPTION, 256);
        }

        private void writeString(String value) {
            value = BinaryCodecSupport.sanitizeMetadataText(value);
            BinaryCodecSupport.validateUnicode(DESCRIPTION, value);
            Integer dictionaryIdentifier = STRING_IDENTIFIERS.get(value);
            if (dictionaryIdentifier != null) {
                writeVarUnsigned(((long) dictionaryIdentifier << 2) | STRING_DICTIONARY_VALUE);
                return;
            }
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
            long literalCode = ((long) bytes.length << 2) | stringType;
            int literalSize = BinaryCodecSupport.unsignedVarSize(literalCode) + bytes.length;
            Integer localIdentifier = localStringIdentifiers.get(value);
            if (localIdentifier != null) {
                long referenceCode = ((long) localIdentifier << 2) | STRING_REFERENCE;
                if (BinaryCodecSupport.unsignedVarSize(referenceCode) < literalSize) {
                    writeVarUnsigned(referenceCode);
                    return;
                }
            }
            writeVarUnsigned(literalCode);
            write(bytes, 0, bytes.length);
            if (!value.isEmpty() && localIdentifier == null) {
                if (localStringIdentifiers.size() >= BinaryCodecSupport.MAX_CONTAINER_LENGTH) {
                    throw new IllegalArgumentException("Item metadata string table exceeds the maximum size");
                }
                localStringIdentifiers.put(value, localStringIdentifiers.size());
            }
        }
    }

    private static final class BinaryInput extends BinaryCodecSupport.Input {
        private final List<String> localStrings = new ArrayList<>();

        private BinaryInput(byte[] data) {
            super(data, DESCRIPTION);
        }

        private void readHeader() {
            if (readUnsignedByte() != MAGIC_FIRST || readUnsignedByte() != MAGIC_SECOND) {
                throw new IllegalArgumentException("Item metadata does not use the HyperProtect binary format");
            }
            int version = readUnsignedByte();
            if (version != VERSION) {
                throw new IllegalArgumentException("Unsupported item metadata format version " + version);
            }
        }

        private Object readValue(int depth) {
            BinaryCodecSupport.requireDepth(DESCRIPTION, depth);
            int type = readUnsignedByte();
            switch (type) {
                case NULL:
                    return null;
                case FALSE:
                    return false;
                case TRUE:
                    return true;
                case INTEGER:
                    return checkedInteger(readZigZag());
                case STRING:
                    return readString();
                case LIST:
                    return readList(depth);
                case MAP:
                    return readMap(depth);
                case BYTE:
                    return (byte) readUnsignedByte();
                case SHORT:
                    return checkedShort(readZigZag());
                case LONG:
                    return readZigZag();
                case FLOAT:
                    return readFloat();
                case DOUBLE:
                    return readRawDouble();
                case SPECIAL_DOUBLE:
                    return readSpecialDouble();
                case UUID_VALUE:
                    return new UUID(readLong(), readLong());
                case BYTE_ARRAY:
                    return readBytes(readByteLength());
                case INT_ARRAY:
                    return readIntArray();
                case LONG_ARRAY:
                    return readLongArray();
                case SET:
                    return readSet(depth);
                case DYE_COLOR:
                    return readDyeColor();
                case FIREWORK_TYPE:
                    return readFireworkType();
                case CONFIGURATION:
                    return new BinaryCodecSupport.ConfigurationValue(readString(), readStringMap(depth));
                case ENUM:
                    return new BinaryCodecSupport.EnumValue(readString(), readString());
                case DOUBLE_ZERO:
                    return 0.0D;
                case DOUBLE_ONE:
                    return 1.0D;
                case DOUBLE_INTEGER:
                    return readIntegralDouble();
                case DOUBLE_FLOAT:
                    return readFloatDouble();
                default:
                    throw new IllegalArgumentException("Unsupported item metadata value type " + type);
            }
        }

        private List<Object> readList(int depth) {
            int length = readLength("list");
            List<Object> values = new ArrayList<>(Math.min(length, 1024));
            for (int index = 0; index < length; index++) {
                values.add(readValue(depth + 1));
            }
            return values;
        }

        private Map<Object, Object> readMap(int depth) {
            int length = readLength("map");
            Map<Object, Object> values = new LinkedHashMap<>(Math.min(length, 1024));
            for (int index = 0; index < length; index++) {
                Object key = readValue(depth + 1);
                Object value = readValue(depth + 1);
                values.put(key, value);
            }
            return values;
        }

        private Map<String, Object> readStringMap(int depth) {
            int length = readLength("configuration map");
            Map<String, Object> values = new LinkedHashMap<>(Math.min(length, 1024));
            for (int index = 0; index < length; index++) {
                String key = readString();
                values.put(key, readValue(depth + 1));
            }
            return values;
        }

        private Set<Object> readSet(int depth) {
            int length = readLength("set");
            Set<Object> values = new LinkedHashSet<>(Math.min(length, 1024));
            for (int index = 0; index < length; index++) {
                values.add(readValue(depth + 1));
            }
            return values;
        }

        private DyeColor readDyeColor() {
            int id = readUnsignedByte();
            if (id >= DYE_COLORS.length) {
                throw new IllegalArgumentException("Invalid dye color identifier " + id);
            }
            return DyeColor.valueOf(DYE_COLORS[id]);
        }

        private FireworkEffect.Type readFireworkType() {
            int id = readUnsignedByte();
            if (id >= FIREWORK_TYPES.length) {
                throw new IllegalArgumentException("Invalid firework type identifier " + id);
            }
            return FireworkEffect.Type.valueOf(FIREWORK_TYPES[id]);
        }

        private String readString() {
            long code = readVarUnsigned();
            int kind = (int) (code & 0x3L);
            long value = code >>> 2;
            switch (kind) {
                case STRING_DICTIONARY_VALUE:
                    if (value >= STRING_DICTIONARY.length) {
                        throw new IllegalArgumentException("Unknown item metadata string dictionary index " + value);
                    }
                    return STRING_DICTIONARY[(int) value];
                case STRING_REFERENCE:
                    if (value >= localStrings.size()) {
                        throw new IllegalArgumentException("Unknown item metadata string reference " + value);
                    }
                    return localStrings.get((int) value);
                case STRING_MINECRAFT:
                case STRING_LITERAL:
                    if (value > Integer.MAX_VALUE || value > remaining()) {
                        throw new IllegalArgumentException("Item metadata string exceeds remaining input");
                    }
                    String text = readUtf8((int) value);
                    if (kind == STRING_MINECRAFT) {
                        text = MINECRAFT_PREFIX + text;
                    }
                    if (!text.isEmpty()) {
                        if (localStrings.size() >= BinaryCodecSupport.MAX_CONTAINER_LENGTH) {
                            throw new IllegalArgumentException("Item metadata string table exceeds the maximum size");
                        }
                        localStrings.add(text);
                    }
                    return text;
                default:
                    throw new IllegalArgumentException("Unsupported item metadata string kind " + kind);
            }
        }
    }
}
