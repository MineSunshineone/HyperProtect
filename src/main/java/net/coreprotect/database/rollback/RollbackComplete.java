package net.coreprotect.database.rollback;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;

import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.item.ItemTransactionActions;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;

public class RollbackComplete {

    public static void output(CommandSender user, Location location, List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList, String timeString, Integer chunkCount, Double seconds, Integer itemCount, Integer blockCount, Integer entityCount, int rollbackType, Integer[] radius, boolean verbose, boolean restrictWorld, int preview) {
        try {
            if (preview == 2) {
                sendLine(user, Phrase.build(Phrase.PREVIEW_CANCELLED));
                return;
            }

            Chat.sendMessage(user, "-----");
            String users = formatUsersLabel(checkUsers, restrictWorld, location);
            sendCompletionAndTimeLines(user, users, timeString, rollbackType, preview);
            sendScopeLines(user, location, radius, restrictWorld, actionList);
            sendFilterLines(user, restrictList, excludeList, excludeUserList, actionList);
            sendModifiedSummary(user, actionList, chunkCount, itemCount, blockCount, entityCount, verbose, preview);
            sendFooter(user, seconds, preview);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    private static void sendLine(CommandSender user, String message) {
        Chat.sendMessage(user, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + message);
    }

    private static String pluralSelector(int count) {
        return count == 1 ? Selector.FIRST : Selector.SECOND;
    }

    private static boolean isWorldPresent(Location location) {
        return location != null && location.getWorld() != null;
    }

    private static String formatUsersLabel(List<String> checkUsers, boolean restrictWorld, Location location) {
        StringBuilder usersBuilder = new StringBuilder();
        for (String value : checkUsers) {
            String displayValue = "#global".equalsIgnoreCase(value) ? value : LocalizedNames.formatActorPlain(value);
            if (usersBuilder.length() == 0) {
                usersBuilder.append(displayValue);
            }
            else {
                usersBuilder.append(", ").append(displayValue);
            }
        }
        String users = usersBuilder.toString();
        if (users.equals("#global") && restrictWorld && isWorldPresent(location)) {
            return "#" + location.getWorld().getName();
        }
        return users;
    }

    private static void sendCompletionAndTimeLines(CommandSender user, String users, String timeString, int rollbackType, int preview) {
        if (preview > 0) {
            sendLine(user, Phrase.build(Phrase.ROLLBACK_COMPLETED, users, Selector.THIRD));
        }
        else if (rollbackType == 0) {
            sendLine(user, Phrase.build(Phrase.ROLLBACK_COMPLETED, users, Selector.FIRST));
        }
        else if (rollbackType == 1) {
            sendLine(user, Phrase.build(Phrase.ROLLBACK_COMPLETED, users, Selector.SECOND));
        }

        if (preview == 1 || rollbackType == 0 || rollbackType == 1) {
            sendLine(user, Phrase.build(Phrase.ROLLBACK_TIME, timeString));
        }
    }

    private static void sendScopeLines(CommandSender user, Location location, Integer[] radius, boolean restrictWorld, List<Integer> actionList) {
        sendRadiusAndWorldLines(user, location, radius, restrictWorld);
        sendActionLines(user, actionList);
    }

    private static void sendRadiusAndWorldLines(CommandSender user, Location location, Integer[] radius, boolean restrictWorld) {
        if (radius != null) {
            if (radius[7] == 0) {
                Integer rollbackRadius = radius[0];
                sendLine(user, Phrase.build(Phrase.ROLLBACK_RADIUS, rollbackRadius.toString(), pluralSelector(rollbackRadius)));
            }
            else {
                sendLine(user, Phrase.build(Phrase.ROLLBACK_SELECTION, "#worldedit"));
            }
        }
        else if (restrictWorld && isWorldPresent(location)) {
            sendLine(user, Phrase.build(Phrase.ROLLBACK_WORLD_ACTION, location.getWorld().getName(), Selector.FIRST));
        }
    }

    private static void sendActionLines(CommandSender user, List<Integer> actionList) {
        String primaryKey = resolvePrimaryActionKey(actionList);
        if (primaryKey != null) {
            sendLine(user, Phrase.build(Phrase.ROLLBACK_WORLD_ACTION, localizeActionLabel(primaryKey), Selector.SECOND));
        }
        String entityKey = resolveEntityActionKey(actionList);
        if (entityKey != null) {
            sendLine(user, Phrase.build(Phrase.ROLLBACK_WORLD_ACTION, localizeActionLabel(entityKey), Selector.SECOND));
        }
    }

    private static String resolvePrimaryActionKey(List<Integer> actionList) {
        if (LookupActions.isInventoryLookup(actionList)) {
            return resolveTransactionActionKey(actionList, "+inventory", "-inventory", "inventory");
        }
        if (actionList.contains(LookupActions.CONTAINER)) {
            return resolveTransactionActionKey(actionList, "-container", "+container", "container");
        }
        if (actionList.contains(LookupActions.SIGN)) {
            return "sign";
        }
        return resolveBlockActionKey(actionList);
    }

    private static String resolveTransactionActionKey(List<Integer> actionList, String removeKey, String addKey, String defaultKey) {
        if (actionList.contains(ItemTransactionActions.REMOVE)) {
            return removeKey;
        }
        if (actionList.contains(ItemTransactionActions.ADD)) {
            return addKey;
        }
        return defaultKey;
    }

    private static String resolveBlockActionKey(List<Integer> actionList) {
        boolean hasBreak = actionList.contains(LookupActions.BLOCK_BREAK);
        boolean hasPlace = actionList.contains(LookupActions.BLOCK_PLACE);
        if (hasBreak && hasPlace) {
            return "block";
        }
        if (hasBreak) {
            return "-block";
        }
        if (hasPlace) {
            return "+block";
        }
        return null;
    }

    private static String resolveEntityActionKey(List<Integer> actionList) {
        boolean hasKill = actionList.contains(LookupActions.ENTITY_KILL);
        boolean hasSpawn = actionList.contains(LookupActions.ENTITY_SPAWN);
        if (hasKill && hasSpawn) {
            return "kill, spawn";
        }
        if (hasKill) {
            return "kill";
        }
        if (hasSpawn) {
            return "spawn";
        }
        return null;
    }

    private static void sendFilterLines(CommandSender user, List<Object> restrictList, Map<Object, Boolean> excludeList, List<String> excludeUserList, List<Integer> actionList) {
        sendIncludeTargetsLine(user, restrictList);
        sendExcludeTargetsLine(user, excludeList, actionList);
        sendExcludedUsersLine(user, excludeUserList, actionList);
    }

    private static void sendIncludeTargetsLine(CommandSender user, List<Object> restrictList) {
        if (restrictList.isEmpty()) {
            return;
        }
        TargetListSummary summary = new TargetListSummary();
        for (Object restrictTarget : restrictList) {
            summary.add(restrictTarget);
        }
        sendLine(user, Phrase.build(Phrase.ROLLBACK_INCLUDE, summary.names.toString(), Selector.FIRST, summary.targetTypeSelector(), pluralSelector(summary.count)));
    }

    private static void sendExcludeTargetsLine(CommandSender user, Map<Object, Boolean> excludeList, List<Integer> actionList) {
        if (excludeList.isEmpty()) {
            return;
        }
        boolean inventoryLookup = LookupActions.isInventoryLookup(actionList);
        TargetListSummary summary = new TargetListSummary();
        for (Map.Entry<Object, Boolean> entry : excludeList.entrySet()) {
            if (!shouldSkipExcludedTarget(entry, inventoryLookup)) {
                summary.add(entry.getKey());
            }
        }
        if (summary.count > 0) {
            sendLine(user, Phrase.build(Phrase.ROLLBACK_INCLUDE, summary.names.toString(), Selector.SECOND, summary.targetTypeSelector(), pluralSelector(summary.count)));
        }
    }

    private static boolean shouldSkipExcludedTarget(Map.Entry<Object, Boolean> entry, boolean inventoryLookup) {
        if (Boolean.TRUE.equals(entry.getValue())) {
            return true;
        }
        if (!inventoryLookup) {
            return false;
        }
        Object excludeTarget = entry.getKey();
        return excludeTarget.equals(Material.FIRE) || excludeTarget.equals(Material.WATER) || excludeTarget.equals(Material.FARMLAND);
    }

    private static void sendExcludedUsersLine(CommandSender user, List<String> excludeUserList, List<Integer> actionList) {
        if (excludeUserList.isEmpty()) {
            return;
        }
        boolean inventoryLookup = LookupActions.isInventoryLookup(actionList);
        StringBuilder excludeUsers = new StringBuilder();
        int excludeCount = 0;
        for (String excludeUser : excludeUserList) {
            if (inventoryLookup && excludeUser.equals("#hopper")) {
                continue;
            }
            if (excludeCount > 0) {
                excludeUsers.append(", ");
            }
            excludeUsers.append(LocalizedNames.formatActorPlain(excludeUser));
            excludeCount++;
        }
        if (excludeCount > 0) {
            sendLine(user, Phrase.build(Phrase.ROLLBACK_EXCLUDED_USERS, excludeUsers.toString(), pluralSelector(excludeCount)));
        }
    }

    private static void sendModifiedSummary(CommandSender user, List<Integer> actionList, Integer chunkCount, Integer itemCount, Integer blockCount, Integer entityCount, boolean verbose, int preview) {
        StringBuilder modifiedData = new StringBuilder();
        int modifyCount = buildPrimaryModifiedData(modifiedData, actionList, itemCount, blockCount, entityCount, preview);
        StringBuilder modifiedDataVerbose = new StringBuilder();
        if (verbose && preview == 0 && !actionList.contains(LookupActions.ITEM)) {
            appendVerboseChunkCount(modifiedData, modifiedDataVerbose, modifyCount, chunkCount);
        }
        String modeSelector = preview == 0 ? Selector.FIRST : Selector.SECOND;
        sendLine(user, Phrase.build(Phrase.ROLLBACK_MODIFIED, modifiedData.toString(), modeSelector));
        if (modifiedDataVerbose.length() > 0) {
            sendLine(user, Phrase.build(Phrase.ROLLBACK_MODIFIED, modifiedDataVerbose.toString(), modeSelector));
        }
    }

    private static int buildPrimaryModifiedData(StringBuilder modifiedData, List<Integer> actionList, Integer itemCount, Integer blockCount, Integer entityCount, int preview) {
        if (actionList.contains(LookupActions.INSPECT_CONTAINER)) {
            return appendAmount(modifiedData, 0, Phrase.AMOUNT_ITEM, itemCount);
        }
        int modifyCount = 0;
        if (itemCount > 0 || actionList.contains(LookupActions.CONTAINER)) {
            modifyCount = appendAmount(modifiedData, modifyCount, Phrase.AMOUNT_ITEM, itemCount);
        }
        if (entityCount > 0) {
            modifyCount = appendAmount(modifiedData, modifyCount, Phrase.AMOUNT_ENTITY, entityCount);
        }
        if (blockCount > 0 || !actionList.contains(LookupActions.CONTAINER) || preview > 0) {
            modifyCount = appendAmount(modifiedData, modifyCount, Phrase.AMOUNT_BLOCK, blockCount);
        }
        return modifyCount;
    }

    private static void appendVerboseChunkCount(StringBuilder modifiedData, StringBuilder modifiedDataVerbose, int modifyCount, Integer chunkCount) {
        if (chunkCount > -1 && modifyCount < 3) {
            appendAmount(modifiedData, modifyCount, Phrase.AMOUNT_CHUNK, chunkCount);
        }
        else if (chunkCount > 1) {
            appendAmount(modifiedDataVerbose, 0, Phrase.AMOUNT_CHUNK, chunkCount);
        }
    }

    private static int appendAmount(StringBuilder builder, int currentCount, Phrase phrase, Integer amount) {
        if (currentCount > 0) {
            builder.append(", ");
        }
        builder.append(Phrase.build(phrase, NumberFormat.getInstance().format(amount), pluralSelector(amount)));
        return currentCount + 1;
    }

    private static void sendFooter(CommandSender user, Double seconds, int preview) {
        if (preview == 0) {
            BigDecimal decimalSeconds = new BigDecimal(seconds).setScale(1, RoundingMode.HALF_EVEN);
            String unitSelector = decimalSeconds.doubleValue() == 1 ? Selector.FIRST : Selector.SECOND;
            sendLine(user, Phrase.build(Phrase.ROLLBACK_LENGTH, decimalSeconds.stripTrailingZeros().toPlainString(), unitSelector));
        }
        Chat.sendMessage(user, "-----");
        if (preview > 0) {
            String applyBtn = Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_COMMAND + "|/hp apply|" + Color.GREEN + "/hp apply" + Color.WHITE + Chat.COMPONENT_TAG_CLOSE;
            String cancelBtn = Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_COMMAND + "|/hp cancel|" + Color.RED + "/hp cancel" + Color.WHITE + Chat.COMPONENT_TAG_CLOSE;
            Chat.sendComponent(user, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PLEASE_SELECT, applyBtn, cancelBtn));
        }
    }

    private static final class TargetListSummary {
        private final StringBuilder names = new StringBuilder();
        private boolean material;
        private boolean item;
        private boolean entity;
        private int count;

        private void add(Object target) {
            String targetName = formatTarget(target);
            if (this.count > 0) {
                this.names.append(", ");
            }
            this.names.append(targetName);
            this.count++;
        }

        private String formatTarget(Object target) {
            if (target instanceof Material mat) {
                if (!mat.isBlock()) {
                    this.item = true;
                }
                this.material = true;
                return LocalizedNames.formatMaterialPlain(mat.name().toLowerCase(Locale.ROOT));
            }
            if (target instanceof String str) {
                this.material = true;
                return LocalizedNames.formatMaterialPlain(str.toLowerCase(Locale.ROOT));
            }
            if (target instanceof EntityType entityType) {
                this.entity = true;
                return LocalizedNames.formatEntityPlain(entityType.name().toLowerCase(Locale.ROOT));
            }
            return "";
        }

        private String targetTypeSelector() {
            if (this.material && !this.item && !this.entity) {
                return Selector.FIRST;
            }
            if (this.entity && !this.material) {
                return Selector.SECOND;
            }
            return Selector.THIRD;
        }
    }

    private static String localizeActionLabel(String key) {
        return switch (key) {
            case "block" -> Phrase.build(Phrase.ROLLBACK_ACTION_BLOCK);
            case "+block" -> Phrase.build(Phrase.ROLLBACK_ACTION_BLOCK_PLACE);
            case "-block" -> Phrase.build(Phrase.ROLLBACK_ACTION_BLOCK_BREAK);
            case "container" -> Phrase.build(Phrase.ROLLBACK_ACTION_CONTAINER);
            case "+container" -> Phrase.build(Phrase.ROLLBACK_ACTION_CONTAINER_ADD);
            case "-container" -> Phrase.build(Phrase.ROLLBACK_ACTION_CONTAINER_REMOVE);
            case "inventory" -> Phrase.build(Phrase.ROLLBACK_ACTION_INVENTORY);
            case "+inventory" -> Phrase.build(Phrase.ROLLBACK_ACTION_INVENTORY_ADD);
            case "-inventory" -> Phrase.build(Phrase.ROLLBACK_ACTION_INVENTORY_REMOVE);
            case "sign" -> Phrase.build(Phrase.ROLLBACK_ACTION_SIGN);
            case "kill" -> Phrase.build(Phrase.ROLLBACK_ACTION_KILL);
            case "spawn" -> Phrase.build(Phrase.ROLLBACK_ACTION_SPAWN);
            case "kill, spawn" -> Phrase.build(Phrase.ROLLBACK_ACTION_KILL_SPAWN);
            default -> key;
        };
    }

}
