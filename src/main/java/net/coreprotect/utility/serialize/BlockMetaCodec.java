package net.coreprotect.utility.serialize;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.bukkit.DyeColor;


public final class BlockMetaCodec {

    private enum Kind {
        COMMAND(1),
        BANNER(2),
        SHULKER(3),
        GENERIC(4);

        private final int code;

        Kind(int code) {
            this.code = code;
        }

        private static Kind fromCode(int code) {
            for (Kind kind : values()) {
                if (kind.code == code) {
                    return kind;
                }
            }
            return null;
        }
    }

    private static final String DESCRIPTION = "Block metadata";
    private static final int MAGIC_FIRST = 'C';
    private static final int MAGIC_SECOND = 'B';
    private static final int LEGACY_ITEM = 26;
    private static final int STRING_KEY_ITEM = 27;

    private static final int ITEM_DATA_VERSION = 1;
    private static final int ITEM_SCHEMA_VERSION = 1 << 1;
    private static final int ITEM_METADATA = 1 << 2;
    private static final int ITEM_BASE_EXTENSIONS = 1 << 3;
    private static final int ITEM_EXTENSIONS = 1 << 4;
    private static final int ITEM_FLAGS = ITEM_DATA_VERSION | ITEM_SCHEMA_VERSION | ITEM_METADATA | ITEM_BASE_EXTENSIONS | ITEM_EXTENSIONS;

    private static final String[] STRING_DICTIONARY = {
            "meta-type",
            "enchants",
            "repair-cost",
            "display-name",
            "Damage",
            "potion-type",
            "pattern",
            "stored-enchants",
            "color",
            "power",
            "material",
            "trim",
            "ALPHA",
            "BLUE",
            "GREEN",
            "RED",
            "flicker",
            "trail",
            "type",
            "map-id",
            "internal",
            "blockMaterial",
            "item-name",
            "unhandled",
            "pages",
            "author",
            "title",
            "generation",
            "lore",
            "custom-model-data",
            "unbreakable",
            "item-flags",
            "attribute-modifiers",
            "modifiers",
            "amount",
            "operation",
            "key",
            "slot",
            "facing",
            "base-color",
            "minecraft:unbreaking",
            "minecraft:mending",
            "minecraft:efficiency",
            "minecraft:silk_touch",
            "minecraft:protection",
            "minecraft:fortune",
            "minecraft:sharpness",
            "minecraft:looting",
            "minecraft:aqua_affinity",
            "minecraft:respiration",
            "minecraft:feather_falling",
            "minecraft:riptide",
            "minecraft:sweeping_edge",
            "minecraft:impaling",
            "minecraft:loyalty",
            "minecraft:power",
            "minecraft:channeling",
            "minecraft:smite",
            "minecraft:depth_strider",
            "minecraft:flame",
            "minecraft:luck_of_the_sea",
            "minecraft:lure",
            "minecraft:punch",
            "minecraft:thorns"
    };
    private static final Map<String, Integer> STRING_IDENTIFIERS = BinaryCodecSupport.stringIdentifiers(DESCRIPTION, STRING_DICTIONARY);

    private BlockMetaCodec() {
        throw new IllegalStateException("Codec class");
    }

    public static byte[] encode(List<Object> metadata) {
        Objects.requireNonNull(metadata, "metadata");
        Kind kind = kind(metadata);
        BinaryOutput output = new BinaryOutput();
        output.write(MAGIC_FIRST);
        output.write(MAGIC_SECOND);
        output.write(BinaryCodecSupport.CODEC_VERSION);
        output.write(kind.code);
        switch (kind) {
            case COMMAND:
                encodeCommand(output, metadata);
                break;
            case BANNER:
                encodeBanner(output, metadata);
                break;
            case SHULKER:
                encodeShulker(output, metadata);
                break;
            case GENERIC:
                output.writeValue(metadata, 1);
                break;
            default:
                throw new IllegalStateException("Unsupported block metadata kind " + kind);
        }
        return BinaryCodecSupport.compressIfBeneficial(output.toByteArray());
    }

    public static List<Object> decode(byte[] encoded) {
        return decode(encoded, true);
    }

    private static List<Object> decode(byte[] encoded, boolean resolveConfigurations) {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length > BinaryCodecSupport.MAX_ENCODED_LENGTH) {
            throw new IllegalArgumentException("Block metadata exceeds the maximum encoded size");
        }

        byte[] payload = BinaryCodecSupport.decompress(encoded);
        return decodeDecompressed(payload, resolveConfigurations);
    }

    static boolean isDecompressedBlockMeta(byte[] payload) {
        return payload != null && payload.length >= 2
                && Byte.toUnsignedInt(payload[0]) == MAGIC_FIRST
                && Byte.toUnsignedInt(payload[1]) == MAGIC_SECOND;
    }

    static List<Object> decodeDecompressed(byte[] payload, boolean resolveConfigurations) {
        try {
            BinaryInput input = new BinaryInput(payload);
            Kind kind = input.readHeader();
            List<Object> metadata;
            switch (kind) {
                case COMMAND:
                    metadata = input.readCommand();
                    break;
                case BANNER:
                    metadata = input.readBanner();
                    break;
                case SHULKER:
                    metadata = input.readShulker();
                    break;
                case GENERIC:
                    Object value = input.readValue(1);
                    if (!(value instanceof List<?>)) {
                        throw new IllegalArgumentException("Block metadata root is not a list");
                    }
                    @SuppressWarnings("unchecked")
                    List<Object> values = (List<Object>) value;
                    metadata = values;
                    break;
                default:
                    throw new IllegalStateException("Unsupported block metadata kind " + kind);
            }
            input.requireEnd();
            return resolveConfigurations ? BinaryCodecSupport.restoreValues(metadata) : metadata;
        }
        catch (StackOverflowError error) {
            throw new IllegalArgumentException("Block metadata exceeds the maximum nesting depth", error);
        }
    }

    public static byte[] canonicalize(byte[] encoded) {
        return encode(decode(encoded, false));
    }

    public static boolean isEncoded(byte[] data) {
        return BinaryCodecSupport.matchesEnvelopeMagic(data, MAGIC_FIRST, MAGIC_SECOND);
    }

    private static Kind kind(List<Object> metadata) {
        if (!metadata.isEmpty()) {
            boolean command = true;
            for (Object value : metadata) {
                if (!(value instanceof String)) {
                    command = false;
                    break;
                }
            }
            if (command) {
                return Kind.COMMAND;
            }
            if (isBanner(metadata)) {
                return Kind.BANNER;
            }
            if (isShulker(metadata)) {
                return Kind.SHULKER;
            }
        }
        return Kind.GENERIC;
    }

    private static boolean isBanner(List<Object> metadata) {
        if (!(metadata.get(0) instanceof DyeColor color) || BinaryCodecSupport.colorIdentifier(color.name()) < 0) {
            return false;
        }
        for (int index = 1; index < metadata.size(); index++) {
            if (!(metadata.get(index) instanceof Map<?, ?> pattern)) {
                return false;
            }
            if (!(pattern.get("color") instanceof String colorName)
                    || BinaryCodecSupport.colorIdentifier(colorName) < 0
                    || !(pattern.get("pattern") instanceof String)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isShulker(List<Object> metadata) {
        for (Object value : metadata) {
            if (!(value instanceof Map<?, ?>) || itemKeyType((Map<?, ?>) value) != LEGACY_ITEM) {
                return false;
            }
        }
        return true;
    }

    private static void encodeCommand(BinaryOutput output, List<Object> metadata) {
        output.writeLength(metadata.size());
        for (Object value : metadata) {
            output.writeString((String) value);
        }
    }

    private static void encodeBanner(BinaryOutput output, List<Object> metadata) {
        output.write(BinaryCodecSupport.requireIdentifier(BinaryCodecSupport.colorIdentifier(((DyeColor) metadata.get(0)).name())));
        output.writeLength(metadata.size() - 1);
        for (int index = 1; index < metadata.size(); index++) {
            Map<?, ?> pattern = (Map<?, ?>) metadata.get(index);
            output.write(BinaryCodecSupport.requireIdentifier(BinaryCodecSupport.colorIdentifier((String) pattern.get("color"))));
            output.writeString((String) pattern.get("pattern"));
            Map<Object, Object> extensions = withoutKeys(pattern, "color", "pattern");
            output.write(extensions.isEmpty() ? 0 : 1);
            if (!extensions.isEmpty()) {
                output.writeValue(extensions, 2);
            }
        }
    }

    private static void encodeShulker(BinaryOutput output, List<Object> metadata) {
        output.writeLength(metadata.size());
        for (Object value : metadata) {
            encodeItem(output, (Map<?, ?>) value, LEGACY_ITEM, 1);
        }
    }

    private static byte[] encodeIsolated(Object value, int depth) {
        return new BinaryOutput().encodeIsolated(value, depth);
    }

    private static int itemKeyType(Map<?, ?> item) {
        boolean legacy = item.containsKey(0);
        boolean stringKey = item.containsKey("0");
        if (legacy == stringKey) {
            return 0;
        }
        Object baseValue = item.get(legacy ? 0 : "0");
        if (!(baseValue instanceof Map<?, ?> base)) {
            return 0;
        }
        if (!(base.get("id") instanceof String) || !(base.get("count") instanceof Integer)) {
            return 0;
        }
        if (base.containsKey("DataVersion") && !(base.get("DataVersion") instanceof Integer)) {
            return 0;
        }
        if (base.containsKey("schema_version") && !(base.get("schema_version") instanceof Integer)) {
            return 0;
        }
        return legacy ? LEGACY_ITEM : STRING_KEY_ITEM;
    }

    private static void encodeItem(BinaryOutput output, Map<?, ?> item, int itemType, int depth) {
        BinaryCodecSupport.requireDepth(DESCRIPTION, depth);
        Object baseKey = itemType == LEGACY_ITEM ? 0 : "0";
        Object metadataKey = itemType == LEGACY_ITEM ? 1 : "1";
        Map<?, ?> base = (Map<?, ?>) item.get(baseKey);
        Map<Object, Object> baseExtensions = withoutKeys(base, "id", "count", "DataVersion", "schema_version");
        Map<Object, Object> extensions = withoutKeys(item, baseKey, metadataKey);
        int flags = computeItemFlags(base, item, metadataKey, baseExtensions, extensions);

        output.writeString((String) base.get("id"));
        output.writeZigZag((Integer) base.get("count"));
        output.write(flags);
        if ((flags & ITEM_DATA_VERSION) != 0) {
            output.writeZigZag((Integer) base.get("DataVersion"));
        }
        if ((flags & ITEM_SCHEMA_VERSION) != 0) {
            output.writeZigZag((Integer) base.get("schema_version"));
        }
        if ((flags & ITEM_BASE_EXTENSIONS) != 0) {
            output.writeValue(baseExtensions, depth + 1);
        }
        if ((flags & ITEM_METADATA) != 0) {
            output.writeValue(item.get(metadataKey), depth + 1);
        }
        if ((flags & ITEM_EXTENSIONS) != 0) {
            output.writeValue(extensions, depth + 1);
        }
    }

    private static int computeItemFlags(Map<?, ?> base, Map<?, ?> item, Object metadataKey,
            Map<Object, Object> baseExtensions, Map<Object, Object> extensions) {
        int flags = 0;
        if (base.containsKey("DataVersion")) {
            flags |= ITEM_DATA_VERSION;
        }
        if (base.containsKey("schema_version")) {
            flags |= ITEM_SCHEMA_VERSION;
        }
        if (item.containsKey(metadataKey)) {
            flags |= ITEM_METADATA;
        }
        if (!baseExtensions.isEmpty()) {
            flags |= ITEM_BASE_EXTENSIONS;
        }
        if (!extensions.isEmpty()) {
            flags |= ITEM_EXTENSIONS;
        }
        return flags;
    }

    private static Map<Object, Object> withoutKeys(Map<?, ?> values, Object... excluded) {
        Set<Object> excludedKeys = new LinkedHashSet<>(Arrays.asList(excluded));
        Map<Object, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            if (!excludedKeys.contains(entry.getKey())) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    private static final class BinaryOutput extends BinaryCodecSupport.MetadataOutput {

        private BinaryOutput() {
            super(DESCRIPTION, 256, STRING_IDENTIFIERS);
        }

        @Override
        protected BinaryCodecSupport.MetadataOutput createIsolatedOutput() {
            return new BinaryOutput();
        }

        @Override
        protected boolean writeCustomMap(Map<?, ?> map, int depth) {
            int itemType = itemKeyType(map);
            if (itemType == 0) {
                return false;
            }
            write(itemType);
            encodeItem(this, map, itemType, depth);
            return true;
        }
    }

    private static final class BinaryInput extends BinaryCodecSupport.MetadataInput {

        private BinaryInput(byte[] data) {
            super(data, DESCRIPTION, STRING_DICTIONARY, STRING_IDENTIFIERS, true);
        }

        @Override
        protected byte[] encodeIsolatedForCanonicalCheck(Object value, int depth) {
            return encodeIsolated(value, depth);
        }

        @Override
        protected Object readCustomValue(int type, int depth) {
            if (type == LEGACY_ITEM || type == STRING_KEY_ITEM) {
                return readItem(type, depth);
            }
            throw new IllegalArgumentException("Unsupported block metadata type " + type);
        }

        private Kind readHeader() {
            if (readUnsignedByte() != MAGIC_FIRST || readUnsignedByte() != MAGIC_SECOND) {
                throw new IllegalArgumentException("Block metadata does not use the HyperProtect binary format");
            }
            int version = readUnsignedByte();
            if (version != BinaryCodecSupport.CODEC_VERSION) {
                throw new IllegalArgumentException("Unsupported block metadata format version " + version);
            }
            int kindCode = readUnsignedByte();
            Kind kind = Kind.fromCode(kindCode);
            if (kind == null) {
                throw new IllegalArgumentException("Unsupported block metadata kind " + kindCode);
            }
            return kind;
        }

        private List<Object> readCommand() {
            int length = readLength("command list");
            List<Object> values = new ArrayList<>(Math.min(length, 1024));
            for (int index = 0; index < length; index++) {
                values.add(readString());
            }
            return values;
        }

        private List<Object> readBanner() {
            List<Object> values = new ArrayList<>();
            values.add(readDyeColor());
            int length = readLength("banner pattern list");
            for (int index = 0; index < length; index++) {
                Map<Object, Object> pattern = new LinkedHashMap<>();
                pattern.put("color", readDyeColor().name());
                pattern.put("pattern", readString());
                int extensions = readUnsignedByte();
                if (extensions == 1) {
                    mergeUniqueExtensions(pattern, requireMap(readValue(2), "banner pattern extensions"),
                            "Block metadata banner pattern extension replaces a required value");
                }
                else if (extensions != 0) {
                    throw new IllegalArgumentException("Unsupported block metadata banner pattern flags " + extensions);
                }
                values.add(pattern);
            }
            return values;
        }

        private List<Object> readShulker() {
            int length = readLength("shulker item list");
            List<Object> values = new ArrayList<>(Math.min(length, 1024));
            for (int index = 0; index < length; index++) {
                values.add(readItem(LEGACY_ITEM, 1));
            }
            return values;
        }

        private Object readItem(int itemType, int depth) {
            BinaryCodecSupport.requireDepth(DESCRIPTION, depth);
            Map<Object, Object> base = new LinkedHashMap<>();
            base.put("id", readString());
            base.put("count", checkedInteger(readZigZag()));
            int flags = readUnsignedByte();
            if ((flags & ~ITEM_FLAGS) != 0) {
                throw new IllegalArgumentException("Unsupported block metadata item flags " + flags);
            }
            if ((flags & ITEM_DATA_VERSION) != 0) {
                base.put("DataVersion", checkedInteger(readZigZag()));
            }
            if ((flags & ITEM_SCHEMA_VERSION) != 0) {
                base.put("schema_version", checkedInteger(readZigZag()));
            }
            if ((flags & ITEM_BASE_EXTENSIONS) != 0) {
                mergeUniqueExtensions(base, requireMap(readValue(depth + 1), "item base extensions"),
                        "Block metadata item extension replaces a required value");
            }

            Object baseKey = itemType == LEGACY_ITEM ? 0 : "0";
            Object metadataKey = itemType == LEGACY_ITEM ? 1 : "1";
            Map<Object, Object> item = new LinkedHashMap<>();
            item.put(baseKey, base);
            if ((flags & ITEM_METADATA) != 0) {
                item.put(metadataKey, readValue(depth + 1));
            }
            if ((flags & ITEM_EXTENSIONS) != 0) {
                mergeUniqueExtensions(item, requireMap(readValue(depth + 1), "item extensions"),
                        "Block metadata item extension replaces a required value");
            }
            return item;
        }
    }

    private static void mergeUniqueExtensions(Map<Object, Object> target, Map<?, ?> extensions, String duplicateMessage) {
        for (Map.Entry<?, ?> entry : extensions.entrySet()) {
            if (target.containsKey(entry.getKey())) {
                throw new IllegalArgumentException(duplicateMessage);
            }
            target.put(entry.getKey(), entry.getValue());
        }
    }

    private static Map<?, ?> requireMap(Object value, String description) {
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Block metadata " + description + " is not a map");
        }
        return (Map<?, ?>) value;
    }
}
