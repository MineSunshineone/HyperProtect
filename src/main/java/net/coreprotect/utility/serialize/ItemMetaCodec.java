package net.coreprotect.utility.serialize;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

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
        BinaryCodecSupport.MetadataOutput output = new BinaryCodecSupport.MetadataOutput(DESCRIPTION, 256, STRING_IDENTIFIERS);
        output.write(MAGIC_FIRST);
        output.write(MAGIC_SECOND);
        output.write(BinaryCodecSupport.CODEC_VERSION);
        output.writeValue(metadata, 1);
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
            BinaryCodecSupport.MetadataInput input = new BinaryCodecSupport.MetadataInput(
                    payload, DESCRIPTION, STRING_DICTIONARY, STRING_IDENTIFIERS, false);
            readHeader(input);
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

    private static void readHeader(BinaryCodecSupport.MetadataInput input) {
        if (input.readUnsignedByte() != MAGIC_FIRST || input.readUnsignedByte() != MAGIC_SECOND) {
            throw new IllegalArgumentException("Item metadata does not use the HyperProtect binary format");
        }
        int version = input.readUnsignedByte();
        if (version != BinaryCodecSupport.CODEC_VERSION) {
            throw new IllegalArgumentException("Unsupported item metadata format version " + version);
        }
    }
}
