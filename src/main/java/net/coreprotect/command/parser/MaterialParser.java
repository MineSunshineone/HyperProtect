package net.coreprotect.command.parser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;

import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.utility.BlockTypeUtils;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.MaterialUtils;

/**
 * Parser for material and entity related command arguments
 */
public class MaterialParser {

    /** H5: Hard ceiling on deduplicated material/entity targets in {@code i:} / {@code e:}. */
    public static final int MAX_MATERIALS = 64;

    private static final String[] INCLUDE_PREFIXES = {
            "include:",
            "blocks:",
            "block:",
            "items:",
            "item:",
            "type:",
            "i:",
            "b:"
    };

    private static final String[] EXCLUDE_PREFIXES = {
            "exclude:",
            "e:"
    };

    private static final Map<String, Supplier<Set<Material>>> TAGS = Map.of(
            "#button", () -> BlockGroup.BUTTONS,
            "#sign", () -> BlockGroup.SIGNS,
            "#container", () -> BlockGroup.CONTAINERS,
            "#door", () -> BlockGroup.DOORS,
            "#natural", () -> BlockGroup.NATURAL_BLOCKS,
            "#pressure_plate", () -> BlockGroup.PRESSURE_PLATES,
            "#shulker_box", () -> BlockGroup.SHULKER_BOXES,
            "#bundle", () -> BlockGroup.BUNDLES.isEmpty() ? null : BlockGroup.BUNDLES);

    public static String stripIncludePrefix(String normalizedArgument) {
        return ParserUtils.stripPrefix(normalizedArgument, INCLUDE_PREFIXES);
    }

    public static String stripExcludePrefix(String normalizedArgument) {
        return ParserUtils.stripPrefix(normalizedArgument, EXCLUDE_PREFIXES);
    }

    /**
     * Parse restricted materials and entities from command arguments
     * 
     * @param player
     *            The command sender
     * @param inputArguments
     *            The command arguments
     * @param argAction
     *            The list of actions to include
     * @return A list of restricted materials and entities
     */
    public static List<Object> parseRestricted(CommandSender player, String[] inputArguments, List<Integer> argAction) {
        Set<Object> restrictedSet = new LinkedHashSet<>();
        boolean valid = scanMaterialArguments(player, inputArguments, INCLUDE_PREFIXES,
                candidate -> addRestrictedTarget(player, candidate, argAction, restrictedSet));
        return valid ? new ArrayList<>(restrictedSet) : null;
    }

    /**
     * Parse excluded materials and entities from command arguments
     * 
     * @param player
     *            The command sender
     * @param inputArguments
     *            The command arguments
     * @param argAction
     *            The list of actions to include
     * @return A map of excluded materials and entities
     */
    public static Map<Object, Boolean> parseExcluded(CommandSender player, String[] inputArguments, List<Integer> argAction) {
        Map<Object, Boolean> excluded = new LinkedHashMap<>();
        boolean valid = scanMaterialArguments(player, inputArguments, EXCLUDE_PREFIXES,
                candidate -> addExcludedTarget(player, candidate, argAction, excluded));
        return valid ? excluded : null;
    }

    private static final class MaterialScanState {

        private int explicitTokens;
        private boolean expectingValue;
        private String activePrefix;
        private boolean hasCandidate;

        private boolean hasDanglingPrefix() {
            return activePrefix != null && !hasCandidate;
        }

        private void beginPrefix(String prefix) {
            activePrefix = prefix;
            hasCandidate = false;
            expectingValue = true;
        }

        private void reset() {
            activePrefix = null;
            hasCandidate = false;
            expectingValue = false;
        }
    }

    private static boolean scanMaterialArguments(CommandSender player, String[] inputArguments, String[] prefixes, Predicate<String> targetConsumer) {
        MaterialScanState state = new MaterialScanState();
        for (int index = 1; index < inputArguments.length; index++) {
            String argument = ParserUtils.normalize(inputArguments[index]);
            if (!processMaterialArgument(player, argument, prefixes, state, targetConsumer)) {
                return false;
            }
        }
        if (state.hasDanglingPrefix()) {
            return rejectTarget(player, state.activePrefix);
        }
        return true;
    }

    private static boolean processMaterialArgument(CommandSender player, String argument, String[] prefixes, MaterialScanState state, Predicate<String> targetConsumer) {
        if (ParserUtils.equalsAny(argument, prefixes)) {
            if (state.hasDanglingPrefix()) {
                return rejectTarget(player, state.activePrefix);
            }
            state.beginPrefix(argument);
            return true;
        }

        String stripped = ParserUtils.stripPrefix(argument, prefixes);
        boolean startsParameter = isParameterTerminator(argument);
        if (state.hasDanglingPrefix() && (startsParameter || stripped != null)) {
            return rejectTarget(player, state.activePrefix);
        }
        if (stripped == null && state.expectingValue && startsParameter) {
            state.reset();
            return true;
        }
        if (!state.expectingValue && stripped == null) {
            return true;
        }
        return consumeMaterialSpec(player, argument, stripped, state, targetConsumer);
    }

    private static boolean isParameterTerminator(String argument) {
        return argument.indexOf(':') >= 0 && MessageFilterParser.isLookupTerminator(argument);
    }

    private static boolean consumeMaterialSpec(CommandSender player, String argument, String stripped, MaterialScanState state, Predicate<String> targetConsumer) {
        if (stripped != null) {
            state.activePrefix = argument.substring(0, argument.length() - stripped.length());
            state.hasCandidate = false;
        }
        String spec = stripped != null ? stripped : argument;
        boolean ok = spec.contains(",")
                ? consumeCommaSeparatedSpec(player, spec, state, targetConsumer)
                : consumeSingleSpec(player, spec, state, targetConsumer);
        if (!ok) {
            return false;
        }
        if (!state.expectingValue) {
            state.reset();
        }
        return true;
    }

    private static boolean consumeCommaSeparatedSpec(CommandSender player, String spec, MaterialScanState state, Predicate<String> targetConsumer) {
        for (String part : spec.split(",")) {
            String candidate = part.trim();
            if (!candidate.isEmpty() && !consumeCandidateToken(player, candidate, state, targetConsumer)) {
                return false;
            }
        }
        state.expectingValue = spec.endsWith(",");
        return true;
    }

    private static boolean consumeSingleSpec(CommandSender player, String spec, MaterialScanState state, Predicate<String> targetConsumer) {
        if (spec.isEmpty() && state.hasDanglingPrefix()) {
            return rejectTarget(player, state.activePrefix);
        }
        if (!consumeCandidateToken(player, spec, state, targetConsumer)) {
            return false;
        }
        state.expectingValue = false;
        return true;
    }

    private static boolean consumeCandidateToken(CommandSender player, String candidate, MaterialScanState state, Predicate<String> targetConsumer) {
        if (++state.explicitTokens > MAX_MATERIALS) {
            return rejectTarget(player, candidate);
        }
        if (!targetConsumer.test(candidate)) {
            return false;
        }
        state.hasCandidate = true;
        return true;
    }

    private static boolean addRestrictedTarget(CommandSender player, String token, List<Integer> argAction, Set<Object> restricted) {
        Set<Material> tagMaterials = resolveTagMaterials(token);
        if (tagMaterials != null) {
            restricted.addAll(tagMaterials);
            return true;
        }
        Object target = hasInvalidNamespace(token) ? null : resolveTarget(token, argAction);
        if (target != null) {
            if (!restricted.contains(target) && restricted.size() >= MAX_MATERIALS && !hasAnyTagExpansion(restricted)) {
                return rejectTarget(player, token);
            }
            restricted.add(target);
            return true;
        }
        return rejectTarget(player, token);
    }

    private static boolean hasAnyTagExpansion(Set<Object> targets) {
        return targets.size() > MAX_MATERIALS;
    }

    private static boolean addExcludedTarget(CommandSender player, String token, List<Integer> argAction, Map<Object, Boolean> excluded) {
        if (hasInvalidNamespace(token)) {
            return rejectTarget(player, token);
        }
        if (!checkTags(token, excluded)) {
            Object target = resolveTarget(token, argAction);
            if (target != null) {
                excluded.put(target, false);
            }
            else if (token.indexOf(':') >= 0) {
                return rejectTarget(player, token);
            }
        }
        return true;
    }

    private static boolean rejectTarget(CommandSender player, String token) {
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_INCLUDE, token));
        return false;
    }

    private static boolean hasInvalidNamespace(String token) {
        int separator = token.indexOf(':');
        return separator >= 0 && (separator == token.length() - 1 || token.indexOf(':', separator + 1) >= 0);
    }

    private static String normalizeDefaultNamespace(String token) {
        return token.startsWith(":") ? token.substring(1) : token;
    }

    private static Object resolveTarget(String token, List<Integer> argAction) {
        String normalizedToken = normalizeDefaultNamespace(token);
        String materialToken = LocalizedNames.resolveMaterialAlias(normalizedToken);
        String entityToken = LocalizedNames.resolveEntityAlias(normalizedToken);
        boolean materialAction = isMaterialAction(argAction);
        boolean entityAction = isEntityOnlyAction(argAction);
        if (entityAction) {
            EntityType entityType = EntityUtils.getEntityType(entityToken);
            if (entityType != null) {
                return entityType;
            }
        }
        Material material = MaterialUtils.getType(materialToken);
        if (isSelectableMaterial(material, materialAction)) {
            return material;
        }
        if (!materialAction && !entityAction && BlockTypeUtils.hasBlockType(materialToken)) {
            return BlockTypeUtils.normalizeKey(materialToken);
        }
        if (!entityAction && CraftEngineBridge.isKnownId(materialToken)) {
            return materialToken.trim().toLowerCase(Locale.ROOT);
        }
        EntityType entityType = EntityUtils.getEntityType(entityToken);
        return entityType != null ? entityType : material;
    }

    private static boolean isMaterialAction(List<Integer> argAction) {
        return argAction != null && (argAction.contains(LookupActions.CONTAINER) || argAction.contains(LookupActions.ITEM));
    }

    private static boolean isEntityOnlyAction(List<Integer> argAction) {
        return argAction != null && !argAction.isEmpty()
                && argAction.stream().allMatch(action -> action == LookupActions.ENTITY_KILL || action == LookupActions.ENTITY_SPAWN);
    }

    private static boolean isSelectableMaterial(Material material, boolean materialAction) {
        return material != null && (materialAction || isBlockLoggedMaterial(material) || material.isBlock());
    }

    private static boolean isBlockLoggedMaterial(Material material) {
        return material == Material.ARMOR_STAND
                || material == Material.END_CRYSTAL
                || material == Material.PAINTING
                || material == Material.ITEM_FRAME
                || material == Material.GLOW_ITEM_FRAME;
    }

    /**
     * Get a map of block tags and their associated materials
     * 
     * @return A map of block tags and their associated materials
     */
    public static Map<String, Set<Material>> getTags() {
        Map<String, Set<Material>> tagMap = new HashMap<>();
        TAGS.forEach((tag, supplier) -> {
            Set<Material> materials = supplier.get();
            if (materials != null) {
                tagMap.put(tag, materials);
            }
        });
        return tagMap;
    }

    private static Set<Material> resolveTagMaterials(String argument) {
        Supplier<Set<Material>> supplier = argument == null ? null : TAGS.get(argument);
        return supplier == null ? null : supplier.get();
    }

    /**
     * Check if an argument matches a block tag
     * 
     * @param argument
     *            The argument to check
     * @return true if the argument matches a block tag
     */
    public static boolean checkTags(String argument) {
        return resolveTagMaterials(argument) != null;
    }

    /**
     * Check if an argument matches a block tag and add the associated materials to the list
     * 
     * @param argument
     *            The argument to check
     * @param list
     *            The list to add the associated materials to
     * @return true if the argument matches a block tag
     */
    public static boolean checkTags(String argument, Map<Object, Boolean> list) {
        Set<Material> materials = resolveTagMaterials(argument);
        if (materials == null) {
            return false;
        }
        for (Material block : materials) {
            list.put(block, false);
        }
        return true;
    }

    /**
     * Check if an argument matches a block tag and add the associated materials to the list
     * 
     * @param argument
     *            The argument to check
     * @param list
     *            The list to add the associated materials to
     * @return true if the argument matches a block tag
     */
    public static boolean checkTags(String argument, List<Object> list) {
        Set<Material> materials = resolveTagMaterials(argument);
        if (materials == null) {
            return false;
        }
        list.addAll(materials);
        return true;
    }

    /**
     * Check if a string represents a block or entity
     * 
     * @param argument
     *            The string to check
     * @return true if the string represents a block or entity
     */
    public static boolean isBlockOrEntity(String argument) {
        if (argument == null || hasInvalidNamespace(argument)) {
            return false;
        }
        String target = normalizeDefaultNamespace(argument);
        String materialTarget = LocalizedNames.resolveMaterialAlias(target);
        String entityTarget = LocalizedNames.resolveEntityAlias(target);
        return checkTags(argument)
                || MaterialUtils.getType(materialTarget) != null
                || BlockTypeUtils.hasBlockType(materialTarget)
                || CraftEngineBridge.isKnownId(materialTarget)
                || EntityUtils.getEntityType(entityTarget) != null;
    }
}
