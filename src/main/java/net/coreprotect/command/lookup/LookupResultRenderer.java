package net.coreprotect.command.lookup;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.text.NumberFormat;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.command.GiveCommand;
import net.coreprotect.command.TeleportCommand;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.lookup.EntityInteractionLookup;
import net.coreprotect.database.lookup.SignMessageLookup;
import net.coreprotect.database.rollback.RollbackUtil;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.channel.PluginChannelHandshakeListener;
import net.coreprotect.listener.channel.PluginChannelListener;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.action.SessionActions;
import net.coreprotect.model.entity.EntitySpawnRecord;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.model.item.ItemTransactionActions;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupSummaryRow;
import net.coreprotect.model.lookup.StandardLookupRequest;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.StringUtils;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.WorldUtils;

/** Renders one request. Does not acquire connections, change throttles, or publish sessions. */
final class LookupResultRenderer {
    private final CommandSender player;
    private final Command command;
    private final StandardLookupRequest request;
    private final Util.SenderConnection senderConnection;

    LookupResultRenderer(CommandSender player, Command command, StandardLookupRequest request, Util.SenderConnection senderConnection) {
        this.player = player;
        this.command = command;
        this.request = request;
        this.senderConnection = senderConnection;
    }

    void outputDetail(Connection connection, List<String[]> rows, Map<String[], EntityDisplayLocation> locations,
            long total, boolean lowerBound, LookupCursor cursor, long pageStart, int now) throws Exception {
        sendDetailHeader(total, lowerBound);
        DetailRenderOutcome outcome = renderDetailRowsByAction(connection, rows, locations, now);
        if (outcome.completed()) {
            sendDetailPaginationFooter(total, lowerBound, cursor, pageStart + rows.size(), outcome.singleLineResults(), now);
        }
    }

    private record DetailRenderOutcome(boolean completed, boolean singleLineResults) {
    }

    private record ItemTargetDisplay(byte[] metadata, String targetComponent) {
    }

    private record StandardDetailRow(
            String[] rawData,
            int time,
            String dplayer,
            int dataX,
            int dataY,
            int dataZ,
            int wid,
            int dtype,
            int ddata,
            int daction,
            int amount,
            String rbd,
            boolean entityInteraction,
            EntityDisplayLocation entityLocation) {
    }

    private record ResolvedDetailTarget(String dname, boolean isPlayer, boolean entityEvent) {
    }

    private record DetailActionDescriptor(Phrase phrase, String selector, String tag, String action) {
    }

    static Map<String[], EntityDisplayLocation> resolveEntityDisplayLocations(Connection connection,
            List<String[]> lookupList) throws SQLException {
        Set<Integer> entitySpawnRowIds = collectTrackingRowIds(lookupList);
        Map<Integer, EntitySpawnRecord> entitySpawnRecords = Collections.emptyMap();
        Map<UUID, Location> loadedEntityLocations = Collections.emptyMap();
        if (!entitySpawnRowIds.isEmpty()) {
            entitySpawnRecords = EntitySpawnStatement.loadLocationRecords(connection, entitySpawnRowIds);
            loadedEntityLocations = loadTrackedEntityLocations(entitySpawnRecords);
        }
        Map<String[], EntityDisplayLocation> entityDisplayLocations = new IdentityHashMap<>();
        for (String[] data : lookupList) {
            EntityDisplayLocation displayLocation = resolveEntityDisplayLocation(
                    data, entitySpawnRecords, loadedEntityLocations);
            if (displayLocation != null) {
                entityDisplayLocations.put(data, displayLocation);
            }
        }
        return entityDisplayLocations;
    }

    private static Set<Integer> collectTrackingRowIds(List<String[]> lookupList) {
        Set<Integer> entitySpawnRowIds = new HashSet<>();
        for (String[] data : lookupList) {
            int trackingRowId = trackingRowId(data);
            if (trackingRowId != 0) {
                entitySpawnRowIds.add(trackingRowId);
            }
        }
        return entitySpawnRowIds;
    }

    private static Map<UUID, Location> loadTrackedEntityLocations(Map<Integer, EntitySpawnRecord> entitySpawnRecords) {
        Set<UUID> entitySpawnUuids = new HashSet<>();
        for (EntitySpawnRecord record : entitySpawnRecords.values()) {
            entitySpawnUuids.add(record.getUuid());
        }
        try {
            return EntitySpawnTracking.findLoadedLocations(entitySpawnUuids);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return Collections.emptyMap();
        }
    }

    private void sendDetailHeader(long rows, boolean totalRowsLowerBound) {
        String totalText = totalRowsLowerBound
                ? Phrase.build(Phrase.LOOKUP_TOTAL_LOWER_BOUND, formatCountLowerBound(rows))
                : Phrase.build(Phrase.LOOKUP_TOTAL_EXACT, formatCount(rows));
        String totalBadge = Color.GREY + " (" + totalText + ")";
        String headerPrefix = Color.WHITE + "----- " + Color.DARK_AQUA
                + Phrase.build(Phrase.LOOKUP_HEADER, "HyperProtect" + Color.WHITE + " | " + Color.DARK_AQUA);
        if (totalRowsLowerBound) {
            String guidedBadge = top.minesunshineone.hyperprotect.lookup.LookupPaginationGuidance
                    .formatLowerBoundTotalBadge(totalBadge, rows);
            Chat.sendComponent(player, headerPrefix + guidedBadge + Color.WHITE + " -----");
        }
        else {
            Chat.sendMessage(player, headerPrefix + totalBadge + Color.WHITE + " -----");
        }
    }

    private DetailRenderOutcome renderDetailRowsByAction(Connection connection, List<String[]> lookupList,
            Map<String[], EntityDisplayLocation> entityDisplayLocations, int unixtimestamp) throws Exception {
        List<Integer> actions = request.filters.actions;
        boolean defaultSingleLine = actions.contains(LookupActions.USERNAME);
        if (actions.contains(LookupActions.CHAT) || actions.contains(LookupActions.COMMAND)) {
            return renderChatOrCommandRows(lookupList, unixtimestamp);
        }
        if (actions.contains(LookupActions.SESSION)) {
            return new DetailRenderOutcome(renderSessionRows(lookupList, unixtimestamp), defaultSingleLine);
        }
        if (actions.contains(LookupActions.USERNAME)) {
            return new DetailRenderOutcome(renderUsernameRows(connection, lookupList, unixtimestamp), defaultSingleLine);
        }
        if (actions.contains(LookupActions.SIGN)) {
            return new DetailRenderOutcome(renderSignRows(lookupList, unixtimestamp), defaultSingleLine);
        }
        if (LookupActions.isInventoryLookup(actions)) {
            return new DetailRenderOutcome(
                    renderInventoryRows(lookupList, entityDisplayLocations, unixtimestamp), defaultSingleLine);
        }
        return new DetailRenderOutcome(
                renderStandardDetailRows(connection, lookupList, entityDisplayLocations, unixtimestamp),
                defaultSingleLine);
    }

    private DetailRenderOutcome renderChatOrCommandRows(List<String[]> lookupList, int unixtimestamp) throws Exception {
        boolean singleLineResults = true;
        PluginChannelHandshakeListener handshake = PluginChannelHandshakeListener.getInstance();
        for (String[] data : lookupList) {
            if (!senderConnection.isConnected()) {
                return new DetailRenderOutcome(false, singleLineResults);
            }
            int time = Integer.parseInt(data[0]);
            String dplayer = data[1];
            String message = data[2];
            String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
            String actorDisplay = LocalizedNames.formatActorComponent(dplayer, command.getName());
            Chat.sendComponent(player, timeago + " " + Color.WHITE + "- " + Color.DARK_AQUA + actorDisplay + Color.WHITE + ": ", message);
            if (data.length >= 7 && handshake != null && handshake.verifyNetworkingPermission(player)) {
                int wid = Integer.parseInt(data[3]);
                int dataX = Integer.parseInt(data[4]);
                int dataY = Integer.parseInt(data[5]);
                int dataZ = Integer.parseInt(data[6]);
                sendLookupCoordinates(computeLeftPadding(time, unixtimestamp), wid, dataX, dataY, dataZ, "", null);
                singleLineResults = false;
                PluginChannelListener.getInstance().sendMessageData(player, time, dplayer, message, false, dataX, dataY, dataZ, wid);
            }
        }
        return new DetailRenderOutcome(true, singleLineResults);
    }

    private boolean renderSessionRows(List<String[]> lookupList, int unixtimestamp) throws Exception {
        for (String[] data : lookupList) {
            if (!senderConnection.isConnected()) {
                return false;
            }
            int time = Integer.parseInt(data[0]);
            String dplayer = data[1];
            int wid = Integer.parseInt(data[2]);
            int dataX = Integer.parseInt(data[3]);
            int dataY = Integer.parseInt(data[4]);
            int dataZ = Integer.parseInt(data[5]);
            int action = Integer.parseInt(data[6]);
            String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
            String leftPadding = computeLeftPadding(time, unixtimestamp);
            boolean login = action != SessionActions.LOGOUT;
            String tag = login ? Color.GREEN + "+" : Color.RED + "-";
            String selector = login ? Selector.FIRST : Selector.SECOND;
            String actorDisplay = LocalizedNames.formatActorComponent(dplayer, command.getName());
            Chat.sendComponent(player, timeago + " " + tag + " " + Color.DARK_AQUA
                    + Phrase.build(Phrase.LOOKUP_LOGIN, Color.DARK_AQUA + actorDisplay + Color.WHITE, selector));
            sendLookupCoordinates(leftPadding, wid, dataX, dataY, dataZ, "", null);
            PluginChannelListener.getInstance().sendInfoData(
                    player, time, Phrase.LOOKUP_LOGIN, selector, dplayer, -1, dataX, dataY, dataZ, wid);
        }
        return true;
    }

    private boolean renderUsernameRows(Connection connection, List<String[]> lookupList, int unixtimestamp) throws Exception {
        Map<String, String> namesByUuid = new HashMap<>();
        for (String[] data : lookupList) {
            if (!senderConnection.isConnected()) {
                return false;
            }
            int time = Integer.parseInt(data[0]);
            String uuid = data[1];
            if (!namesByUuid.containsKey(uuid)) {
                namesByUuid.put(uuid, UserStatement.getNameByUuid(connection, uuid));
            }
            String user = namesByUuid.get(uuid);
            String username = data[2];
            String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
            Chat.sendComponent(player, timeago + " " + Color.WHITE + "- " + Phrase.build(
                    Phrase.LOOKUP_USERNAME, Color.DARK_AQUA + user + Color.WHITE, Color.DARK_AQUA + username + Color.WHITE));
            PluginChannelListener.getInstance().sendUsernameData(player, time, user, username);
        }
        return true;
    }

    private boolean renderSignRows(List<String[]> lookupList, int unixtimestamp) throws Exception {
        for (String[] data : lookupList) {
            if (!senderConnection.isConnected()) {
                return false;
            }
            int time = Integer.parseInt(data[0]);
            String dplayer = data[1];
            int wid = Integer.parseInt(data[2]);
            int dataX = Integer.parseInt(data[3]);
            int dataY = Integer.parseInt(data[4]);
            int dataZ = Integer.parseInt(data[5]);
            String message = data[6];
            String parsedMessage = SignMessageLookup.stripHexFormatting(message);
            String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
            String leftPadding = computeLeftPadding(time, unixtimestamp);
            String actorDisplay = LocalizedNames.formatActorComponent(dplayer, command.getName());
            Chat.sendComponent(player, timeago + " " + Color.WHITE + "- "
                    + SignMessageLookup.actorAndSeparator(actorDisplay, Integer.parseInt(data[7])), parsedMessage);
            sendLookupCoordinates(leftPadding, wid, dataX, dataY, dataZ, "", null);
            PluginChannelListener.getInstance().sendMessageData(player, time, dplayer, message, true, dataX, dataY, dataZ, wid);
        }
        return true;
    }

    private boolean renderInventoryRows(List<String[]> lookupList,
            Map<String[], EntityDisplayLocation> entityDisplayLocations, int unixtimestamp) throws Exception {
        for (String[] data : lookupList) {
            if (!senderConnection.isConnected()) {
                return false;
            }
            renderSingleInventoryRow(data, entityDisplayLocations.get(data), unixtimestamp);
        }
        return true;
    }

    private void renderSingleInventoryRow(String[] data, EntityDisplayLocation entityLocation, int unixtimestamp) throws Exception {
        int time = Integer.parseInt(data[0]);
        String dplayer = data[1];
        int dtype = Integer.parseInt(data[5]);
        int ddata = Integer.parseInt(data[6]);
        int daction = Integer.parseInt(data[7]);
        int amount = Integer.parseInt(data[10]);
        int wid = entityLocation != null ? entityLocation.worldId : Integer.parseInt(data[9]);
        int dataX = entityLocation != null ? entityLocation.x : Integer.parseInt(data[2]);
        int dataY = entityLocation != null ? entityLocation.y : Integer.parseInt(data[3]);
        int dataZ = entityLocation != null ? entityLocation.z : Integer.parseInt(data[4]);
        String rbd = MaterialUtils.rolledBack(Integer.parseInt(data[8]), true) == 1 ? Color.STRIKETHROUGH : "";
        String timeago = ChatUtils.getTimeSince(time, unixtimestamp, true);
        Material blockType = ItemUtils.itemFilter(MaterialUtils.getType(dtype), Integer.parseInt(data[13]) == 0);
        String dname = inventoryTypeName(blockType, dtype, ddata);
        ItemTargetDisplay itemTarget = buildItemTargetComponent(
                data[11], dtype, ddata, amount, dname, !rbd.isEmpty());
        String itemToken = makeGivableLookupToken(
                player, itemTarget.metadata(), dtype, amount, blockType,
                "inventory:" + wid + ":" + dataX + "," + dataY + "," + dataZ);
        boolean added = ItemTransactionActions.getInventoryActionId(daction) == ItemTransactionActions.ADD;
        String selector = added ? Selector.FIRST : Selector.SECOND;
        String tag = added ? Color.GREEN + "+" : Color.RED + "-";
        String actorDisplay = LocalizedNames.formatActorComponent(dplayer, command.getName());
        String giveButton = ChatUtils.filterComponent(
                player.hasPermission("coreprotect.give"),
                GiveCommand.createGiveTokenComponent(Color.GREY + "(↓)", command.getName(), itemToken));
        Chat.sendComponent(player, timeago + " " + tag + " " + Phrase.build(
                Phrase.LOOKUP_CONTAINER,
                Color.DARK_AQUA + rbd + actorDisplay + Color.WHITE + rbd,
                "x" + amount,
                Color.DARK_AQUA + rbd + itemTarget.targetComponent() + giveButton + Color.WHITE,
                selector));
        sendLookupCoordinates(computeLeftPadding(time, unixtimestamp), wid, dataX, dataY, dataZ, "", entityLocation);
        PluginChannelListener.getInstance().sendData(
                player, time, Phrase.LOOKUP_CONTAINER, selector, dplayer, dname, amount,
                dataX, dataY, dataZ, wid, rbd, true, tag.contains("+"));
    }

    private boolean renderStandardDetailRows(Connection connection, List<String[]> lookupList,
            Map<String[], EntityDisplayLocation> entityDisplayLocations, int unixtimestamp) throws Exception {
        boolean itemAction = request.filters.actions.contains(LookupActions.ITEM);
        for (String[] data : lookupList) {
            if (!senderConnection.isConnected()) {
                return false;
            }
            StandardDetailRow row = parseStandardDetailRow(data, entityDisplayLocations.get(data), itemAction);
            renderSingleStandardDetailRow(connection, row, itemAction, unixtimestamp);
        }
        return true;
    }

    private static StandardDetailRow parseStandardDetailRow(String[] data,
            EntityDisplayLocation entityLocation, boolean itemAction) {
        int drb = Integer.parseInt(data[8]);
        String rbd = MaterialUtils.rolledBack(drb, itemAction) == 1 ? Color.STRIKETHROUGH : "";
        int time = Integer.parseInt(data[0]);
        String dplayer = data[1];
        int dataX = entityLocation != null ? entityLocation.x : Integer.parseInt(data[2]);
        int dataY = entityLocation != null ? entityLocation.y : Integer.parseInt(data[3]);
        int dataZ = entityLocation != null ? entityLocation.z : Integer.parseInt(data[4]);
        int wid = entityLocation != null ? entityLocation.worldId : Integer.parseInt(data[9]);
        int dtype = Integer.parseInt(data[5]);
        int ddata = Integer.parseInt(data[6]);
        int daction = Integer.parseInt(data[7]);
        int amount = Integer.parseInt(data[10]);
        boolean entityInteraction = data[13] != null
                && Integer.parseInt(data[13]) == InventorySources.ENTITY_INTERACTION;
        return new StandardDetailRow(data, time, dplayer, dataX, dataY, dataZ, wid,
                dtype, ddata, daction, amount, rbd, entityInteraction, entityLocation);
    }

    private void renderSingleStandardDetailRow(Connection connection, StandardDetailRow row,
            boolean itemAction, int unixtimestamp) throws Exception {
        List<Integer> actions = request.filters.actions;
        String timeago = ChatUtils.getTimeSince(row.time, unixtimestamp, true);
        String leftPadding = computeLeftPadding(row.time, unixtimestamp);
        ResolvedDetailTarget target = resolveStandardDetailTarget(connection, row, itemAction);
        DetailActionDescriptor descriptor;
        if (isContainerOrItemDetailRow(actions, row.amount)) {
            descriptor = sendItemOrContainerDetailRow(row, target, timeago);
        }
        else {
            descriptor = sendWorldDetailRow(row, target, timeago);
        }
        boolean added = descriptor.tag().contains("+");
        int packetAmount = row.amount >= 0 ? row.amount : (added ? 1 : -1);
        String actionLabel = actions.isEmpty() ? " (" + descriptor.action() + ")" : "";
        sendLookupCoordinates(leftPadding, row.wid, row.dataX, row.dataY, row.dataZ, actionLabel, row.entityLocation);
        PluginChannelListener.getInstance().sendData(
                player, row.time, descriptor.phrase(), descriptor.selector(), row.dplayer, target.dname(),
                packetAmount, row.dataX, row.dataY, row.dataZ, row.wid, row.rbd,
                descriptor.action().equals("a:container"), added);
    }

    private static ResolvedDetailTarget resolveStandardDetailTarget(Connection connection,
            StandardDetailRow row, boolean itemAction) {
        String dname;
        boolean isPlayer = false;
        boolean entityEvent = isNonItemEntityEvent(row.daction, itemAction, row.amount);
        if (row.entityInteraction) {
            dname = EntityInteractionLookup.entityName(row.dtype);
        }
        else if (entityEvent) {
            if (row.daction == LookupActions.ENTITY_KILL && row.dtype == 0) {
                dname = UserStatement.getName(connection, row.ddata);
                isPlayer = true;
            }
            else {
                dname = EntityUtils.getEntityType(row.dtype).name();
            }
        }
        else {
            dname = MaterialUtils.getBlockDisplayName(row.dtype, row.ddata);
        }
        if (!isPlayer && dname.indexOf(':') < 0) {
            dname = dname.toLowerCase(Locale.ROOT);
        }
        return new ResolvedDetailTarget(stripMinecraftNamespace(dname), isPlayer, entityEvent);
    }

    private static boolean isNonItemEntityEvent(int daction, boolean itemAction, int amount) {
        return (daction == LookupActions.ENTITY_KILL || daction == LookupActions.ENTITY_SPAWN)
                && !itemAction
                && amount == -1;
    }

    private static boolean isContainerOrItemDetailRow(List<Integer> actions, int amount) {
        return actions.contains(LookupActions.CONTAINER)
                || actions.contains(LookupActions.INSPECT_CONTAINER)
                || actions.contains(LookupActions.ITEM)
                || amount > -1;
    }

    private DetailActionDescriptor sendItemOrContainerDetailRow(StandardDetailRow row,
            ResolvedDetailTarget target, String timeago) {
        ItemTargetDisplay itemTarget = buildItemTargetComponent(
                row.rawData[11], row.dtype, row.ddata, row.amount, target.dname(), !row.rbd.isEmpty());
        String itemToken = makeGivableLookupToken(
                player, itemTarget.metadata(), row.dtype, row.amount,
                ItemUtils.itemFilter(MaterialUtils.getType(row.dtype), true),
                "lookup:" + row.wid + ":" + row.dataX + "," + row.dataY + "," + row.dataZ);
        DetailActionDescriptor descriptor = resolveItemDetailAction(row.daction);
        String actorDisplay = LocalizedNames.formatActorComponent(row.dplayer, command.getName());
        String giveButton = ChatUtils.filterComponent(
                player.hasPermission("coreprotect.give"),
                GiveCommand.createGiveTokenComponent(Color.GREY + "(↓)", command.getName(), itemToken));
        Chat.sendComponent(player, timeago + " " + descriptor.tag() + " " + Phrase.build(
                descriptor.phrase(),
                Color.DARK_AQUA + row.rbd + actorDisplay + Color.WHITE + row.rbd,
                "x" + row.amount,
                Color.DARK_AQUA + row.rbd + itemTarget.targetComponent() + giveButton + Color.WHITE,
                descriptor.selector()));
        return descriptor;
    }

    private static DetailActionDescriptor resolveItemDetailAction(int daction) {
        DetailActionDescriptor nonContainer = resolveNonContainerItemAction(daction);
        if (nonContainer != null) {
            return nonContainer;
        }
        boolean added = isContainerAddAction(daction);
        return new DetailActionDescriptor(
                Phrase.LOOKUP_CONTAINER,
                added ? Selector.FIRST : Selector.SECOND,
                added ? Color.GREEN + "+" : Color.RED + "-",
                "a:container");
    }

    private static DetailActionDescriptor resolveNonContainerItemAction(int daction) {
        if (daction == ItemTransactionActions.DROP || daction == ItemTransactionActions.PICKUP) {
            boolean pickup = daction != ItemTransactionActions.DROP;
            return new DetailActionDescriptor(
                    Phrase.LOOKUP_ITEM,
                    pickup ? Selector.FIRST : Selector.SECOND,
                    pickup ? Color.GREEN + "+" : Color.RED + "-",
                    "a:item");
        }
        if (daction == ItemTransactionActions.REMOVE_ENDER || daction == ItemTransactionActions.ADD_ENDER) {
            return resolveEnderStorageAction(daction);
        }
        if (daction == ItemTransactionActions.THROW || daction == ItemTransactionActions.SHOOT) {
            boolean threw = daction != ItemTransactionActions.SHOOT;
            return new DetailActionDescriptor(
                    Phrase.LOOKUP_PROJECTILE,
                    threw ? Selector.FIRST : Selector.SECOND,
                    Color.RED + "-",
                    "a:item");
        }
        return null;
    }

    private static DetailActionDescriptor resolveEnderStorageAction(int daction) {
        boolean deposit = daction != ItemTransactionActions.REMOVE_ENDER;
        return new DetailActionDescriptor(
                Phrase.LOOKUP_STORAGE,
                deposit ? Selector.FIRST : Selector.SECOND,
                deposit ? Color.RED + "-" : Color.GREEN + "+",
                "a:item");
    }

    private static boolean isContainerAddAction(int daction) {
        return daction == ItemTransactionActions.ADD
                || (daction != ItemTransactionActions.REMOVE
                        && ItemTransactionActions.getInventoryActionId(daction) == ItemTransactionActions.ADD);
    }

    private DetailActionDescriptor sendWorldDetailRow(StandardDetailRow row,
            ResolvedDetailTarget target, String timeago) {
        DetailActionDescriptor descriptor = resolveWorldDetailAction(row);
        String actorDisplay = LocalizedNames.formatActorComponent(row.dplayer, command.getName());
        String targetDisplay = formatWorldTargetDisplay(row, target);
        Chat.sendComponent(player, timeago + " " + descriptor.tag() + " " + Phrase.build(
                descriptor.phrase(),
                Color.DARK_AQUA + row.rbd + actorDisplay + Color.WHITE + row.rbd,
                targetDisplay + Color.WHITE,
                descriptor.selector()));
        return descriptor;
    }

    private static DetailActionDescriptor resolveWorldDetailAction(StandardDetailRow row) {
        if (row.entityInteraction) {
            return new DetailActionDescriptor(
                    Phrase.LOOKUP_ENTITY_INTERACTION,
                    EntityInteractionLookup.actionSelector(row.ddata),
                    Color.WHITE + "-",
                    "a:click");
        }
        if (row.daction == LookupActions.ENTITY_SPAWN) {
            boolean placed = EntitySpawnTracking.isPlacedEntityType(EntityUtils.getEntityType(row.dtype));
            return new DetailActionDescriptor(
                    placed ? Phrase.LOOKUP_BLOCK : Phrase.LOOKUP_ENTITY_SPAWN,
                    Selector.FIRST,
                    Color.GREEN + "+",
                    placed ? "a:block" : "a:spawn");
        }
        if (row.daction == LookupActions.INTERACTION || row.daction == LookupActions.ENTITY_KILL) {
            return resolveInteractionOrKillAction(row.daction, row.dtype);
        }
        boolean notBreak = row.daction != LookupActions.BLOCK_BREAK;
        return new DetailActionDescriptor(
                Phrase.LOOKUP_BLOCK,
                notBreak ? Selector.FIRST : Selector.SECOND,
                notBreak ? Color.GREEN + "+" : Color.RED + "-",
                "a:block");
    }

    private static DetailActionDescriptor resolveInteractionOrKillAction(int daction, int dtype) {
        if (daction == LookupActions.ENTITY_KILL
                && EntitySpawnTracking.isPlacedEntityType(EntityUtils.getEntityType(dtype))) {
            return new DetailActionDescriptor(Phrase.LOOKUP_BLOCK, Selector.SECOND, Color.RED + "-", "a:block");
        }
        boolean notKill = daction != LookupActions.ENTITY_KILL;
        return new DetailActionDescriptor(
                Phrase.LOOKUP_INTERACTION,
                notKill ? Selector.FIRST : Selector.SECOND,
                notKill ? Color.WHITE + "-" : Color.RED + "-",
                daction == LookupActions.INTERACTION ? "a:click" : "a:kill");
    }

    private static String formatWorldTargetDisplay(StandardDetailRow row, ResolvedDetailTarget target) {
        boolean entityTarget = row.entityInteraction || target.entityEvent();
        String tooltipType = resolveWorldTooltipType(row.dtype, target, entityTarget);
        String dataText = resolveWorldBlockDataText(row);
        String tooltip = ChatUtils.buildDetailsTooltip(null, tooltipType, null, dataText, !row.rbd.isEmpty());
        if (target.isPlayer()) {
            return ChatUtils.createTooltip(Color.DARK_AQUA + row.rbd + target.dname(), tooltip);
        }
        String targetIdentifier = resolveTargetIdentifier(tooltipType, target.dname());
        String formatted = entityTarget
                ? LocalizedNames.formatEntityComponent(targetIdentifier, tooltip)
                : LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip);
        return Color.DARK_AQUA + row.rbd + formatted;
    }

    private static String resolveWorldTooltipType(int dtype, ResolvedDetailTarget target, boolean entityTarget) {
        if (target.isPlayer()) {
            return "minecraft:player";
        }
        if (entityTarget) {
            return EntityInteractionLookup.entityTooltipType(dtype);
        }
        return resolveBlockOrFallbackTooltipType(dtype, target.dname());
    }

    private static String resolveWorldBlockDataText(StandardDetailRow row) {
        String[] data = row.rawData;
        if (data.length > 12 && data[12] != null && !data[12].isEmpty()) {
            return data[12];
        }
        boolean nonEntityBlock = !row.entityInteraction
                && row.daction != LookupActions.ENTITY_KILL
                && row.daction != LookupActions.ENTITY_SPAWN;
        return (nonEntityBlock && row.ddata > 0) ? Integer.toString(row.ddata) : null;
    }

    private static ItemTargetDisplay buildItemTargetComponent(String rawMetadata, int dtype, int ddata,
            int amount, String fallbackName, boolean rolledBack) {
        byte[] metadata = rawMetadata == null ? null : rawMetadata.getBytes(StandardCharsets.ISO_8859_1);
        String itemTooltip = ItemUtils.getEnchantments(metadata, dtype, amount);
        RollbackUtil.ContainerItem containerItem = ItemUtils.decodeContainerItem(metadata, dtype, amount);
        Integer slot = resolveArmorStandSlot(containerItem);
        String dataText = resolveItemDataText(containerItem, ddata);
        String tooltipType = resolveBlockOrFallbackTooltipType(dtype, fallbackName);
        String tooltip = ChatUtils.buildDetailsTooltip(itemTooltip, tooltipType, slot, dataText, rolledBack);
        String targetIdentifier = resolveTargetIdentifier(tooltipType, fallbackName);
        String targetComponent = LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip, true);
        return new ItemTargetDisplay(metadata, targetComponent);
    }

    private static Integer resolveArmorStandSlot(RollbackUtil.ContainerItem containerItem) {
        if (containerItem != null && containerItem.armorStand() && containerItem.slot() >= 0) {
            return Integer.valueOf(containerItem.slot());
        }
        return null;
    }

    private static String resolveItemDataText(RollbackUtil.ContainerItem containerItem, int ddata) {
        String faceData = containerItem != null ? containerItem.faceData() : null;
        if (faceData != null && !faceData.isEmpty()) {
            return faceData;
        }
        return ddata != 0 ? Integer.toString(ddata) : null;
    }

    private static String resolveBlockOrFallbackTooltipType(int dtype, String fallbackName) {
        String storedBlockName = MaterialUtils.getBlockName(dtype);
        String raw = (storedBlockName != null && !storedBlockName.isEmpty()) ? storedBlockName : fallbackName;
        return ChatUtils.normalizeTooltipType(raw);
    }

    private static String resolveTargetIdentifier(String tooltipType, String fallbackName) {
        if (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) {
            return tooltipType;
        }
        return fallbackName;
    }

    private void sendDetailPaginationFooter(long rows, boolean lowerBound, LookupCursor cursor, long pageEnd,
            boolean singleLineResults, int unixtimestamp) {
        if (rows <= request.pageSize || !senderConnection.isConnected()) {
            return;
        }
        int totalPages = (int) Math.ceil(rows / (request.pageSize + 0.0));
        if (singleLineResults) {
            Chat.sendMessage(player, "-----");
        }
        Chat.sendComponent(player, ChatUtils.getPageNavigation(
                command.getName(), request.page, totalPages, lowerBound));
        if (top.minesunshineone.hyperprotect.lookup.LookupPaginationGuidance.shouldShowOlderWindowHint(
                request.outputMode, lowerBound, cursor, pageEnd)) {
            Chat.sendComponent(player, top.minesunshineone.hyperprotect.lookup.LookupPaginationGuidance
                    .formatOlderWindowHint(command.getName(), LookupRaw.MAX_OFFSET_ROWS,
                            cursor.getTime(), unixtimestamp));
        }
    }

    static String inventoryTypeName(Material filteredType, int typeId, int data) {
        return filteredType == null ? MaterialUtils.getBlockName(typeId)
                : StringUtils.nameFilter(filteredType.name().toLowerCase(Locale.ROOT), data);
    }

    static String makeGivableLookupToken(CommandSender viewer, byte[] metadata, int dtype, int amount, Material fallbackMaterial, String sourceInfo) {
        if (viewer == null || !viewer.hasPermission("coreprotect.give")) return null;
        ItemStack item = ItemUtils.getItemStack(metadata, dtype, amount);
        if (item == null && fallbackMaterial != null && !BlockUtils.isAir(fallbackMaterial) && fallbackMaterial.isItem() && amount > 0) {
            item = new ItemStack(fallbackMaterial, amount);
        }
        return GiveCommand.registerGivableItem(viewer, item, sourceInfo);
    }

    static Integer makeGivableLookupItem(byte[] metadata, int dtype, int amount, Material fallbackMaterial) {
        ItemStack item = ItemUtils.getItemStack(metadata, dtype, amount);
        if (item == null && fallbackMaterial != null && !BlockUtils.isAir(fallbackMaterial) && fallbackMaterial.isItem() && amount > 0) {
            item = new ItemStack(fallbackMaterial, amount);
        }
        return ItemUtils.makeGivableItem(item);
    }

    static String formatCount(long rows) {
        return NumberFormat.getInstance().format(Math.max(0L, rows));
    }

    static String formatCountLowerBound(long rows) {
        return NumberFormat.getInstance().format(Math.max(0L, rows)) + "+";
    }

    private void outputRowCount(long rows) {
        outputRowCount(rows, false);
    }

    void outputRowCount(long rows, boolean lowerBound) {
        String formattedRows = lowerBound ? formatCountLowerBound(rows) : formatCount(rows);
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.LOOKUP_ROWS_FOUND, formattedRows, rows == 1 && !lowerBound ? Selector.FIRST : Selector.SECOND));
    }

    void outputSummary(Connection connection, List<LookupSummaryRow> summaryRows, long totalRows, long recordRows) {
        if (summaryRows.isEmpty()) {
            if (request.page == 1 && recordRows > 0) {
                outputRowCount(recordRows);
            }
            else {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.FIRST));
            }
            return;
        }

        NumberFormat numberFormat = NumberFormat.getInstance();
        String rowsFound = Phrase.build(Phrase.LOOKUP_ROWS_FOUND, formatCount(recordRows), recordRows == 1 ? Selector.FIRST : Selector.SECOND);
        Chat.sendMessage(player, Color.WHITE + "----- " + Color.DARK_AQUA + "HyperProtect" + Color.WHITE + " | " + Color.DARK_AQUA + rowsFound + Color.WHITE + " -----");
        for (LookupSummaryRow row : summaryRows) {
            if (!senderConnection.isConnected()) {
                return;
            }
            sendSummaryRow(connection, row, numberFormat);
        }

        if (totalRows > request.pageSize && senderConnection.isConnected()) {
            int totalPages = (int) Math.ceil(totalRows / (request.pageSize + 0.0));
            Chat.sendComponent(player, ChatUtils.getPageNavigation(command.getName(), request.page, totalPages));
        }
    }

    private void sendSummaryRow(Connection connection, LookupSummaryRow row, NumberFormat numberFormat) {
        String userName = UserStatement.getName(connection, row.getUserId());
        if (userName == null || userName.isEmpty()) {
            userName = Phrase.build(Phrase.LOOKUP_UNKNOWN_USER);
        }
        String materialName = resolveSummaryMaterialName(row.getMaterialId());
        long removedAmount = row.getRemovedAmount();
        long placedAmount = row.getPlacedAmount();
        long netAmount = row.getAmount();
        String formattedNetAmount = (netAmount >= 0 ? "+" : "") + numberFormat.format(netAmount);
        String actorDisplay = LocalizedNames.formatActorComponent(userName, command.getName());
        String materialDisplay = LocalizedNames.formatMaterialComponent(materialName, null);
        Chat.sendComponent(player, Color.DARK_AQUA + actorDisplay + Color.WHITE + ": " + Color.RED + "-" + numberFormat.format(removedAmount)
                + Color.GREY + " / " + Color.GREEN + "+" + numberFormat.format(placedAmount) + Color.WHITE + " = " + formattedNetAmount
                + Color.WHITE + " " + Color.DARK_AQUA + materialDisplay + Color.WHITE);
    }

    private static String resolveSummaryMaterialName(int materialId) {
        String materialName = MaterialUtils.getBlockDisplayName(materialId, 0);
        if (materialName == null || materialName.isEmpty()) {
            materialName = MaterialUtils.getBlockNameShort(materialId);
        }
        if (materialName == null || materialName.isEmpty()) {
            materialName = "#" + materialId;
        }
        return stripMinecraftNamespace(materialName);
    }

    static String stripMinecraftNamespace(String name) {
        return name.startsWith("minecraft:") ? name.substring("minecraft:".length()) : name;
    }

    private void sendLookupCoordinates(String leftPadding, int worldId, int x, int y, int z, String action, EntityDisplayLocation entityLocation) {
        TeleportCommand.recordLookupCoordinate(player, worldId, x, y, z);
        String coordinates = ChatUtils.getCoordinates(command.getName(), worldId, x, y, z, true, true);
        String coordinateInfo = entityLocation == null ? "" : entityLocation.getOriginTooltip();
        Chat.sendComponent(player, Color.WHITE + leftPadding + Color.GREY + "^ " + coordinates + Color.GREY + Color.ITALIC + action + coordinateInfo);
    }

    private static String computeLeftPadding(int time, int now) {
        String formatted = ChatUtils.getTimeSince(time, now, false);
        int digits = 0;
        for (int i = 0; i < formatted.length(); i++) {
            char character = formatted.charAt(i);
            if (character >= '0' && character <= '9') {
                digits++;
            }
        }
        int width = 50 + digits * 6;
        return width % 4 == 0 ? " ".repeat(width / 4) : Color.BOLD + " ".repeat(10) + Color.WHITE + " ".repeat((width - 50) / 4);
    }

    private static int trackingRowId(String[] data) {
        if (data.length > 14 && data[13] != null && data[14] != null) {
            int source = Integer.parseInt(data[13]);
            if (source == InventorySources.ENTITY_CONTAINER || source == InventorySources.ENTITY_INTERACTION) {
                return Integer.parseInt(data[14]);
            }
        }
        if (data.length > 7 && data[6] != null && data[7] != null && Integer.parseInt(data[7]) == LookupActions.ENTITY_SPAWN) {
            return Integer.parseInt(data[6]);
        }
        return 0;
    }

    private static EntityDisplayLocation resolveEntityDisplayLocation(String[] data, Map<Integer, EntitySpawnRecord> records, Map<UUID, Location> loadedLocations) {
        int trackingRowId = trackingRowId(data);
        if (trackingRowId == 0 || data.length <= 14) {
            return null;
        }

        EntitySpawnRecord record = records.get(trackingRowId);
        if (record == null) {
            return null;
        }

        int currentWorldId = record.getWorldId();
        int currentX = (int) Math.floor(record.getX());
        int currentY = (int) Math.floor(record.getY());
        int currentZ = (int) Math.floor(record.getZ());
        Location loadedLocation = loadedLocations.get(record.getUuid());
        if (loadedLocation != null && loadedLocation.getWorld() != null) {
            currentWorldId = WorldUtils.getWorldId(loadedLocation.getWorld().getName());
            currentX = loadedLocation.getBlockX();
            currentY = loadedLocation.getBlockY();
            currentZ = loadedLocation.getBlockZ();
        }

        boolean interactionOrigin = data[13] != null && Integer.parseInt(data[13]) == InventorySources.ENTITY_INTERACTION;
        return new EntityDisplayLocation(currentWorldId, currentX, currentY, currentZ, Integer.parseInt(data[9]), Integer.parseInt(data[2]), Integer.parseInt(data[3]), Integer.parseInt(data[4]), interactionOrigin);
    }

    static final class EntityDisplayLocation {
        private final int worldId;
        private final int x;
        private final int y;
        private final int z;
        private final int originWorldId;
        private final int originX;
        private final int originY;
        private final int originZ;
        private final boolean interactionOrigin;

        private EntityDisplayLocation(int worldId, int x, int y, int z, int originWorldId, int originX, int originY, int originZ, boolean interactionOrigin) {
            this.worldId = worldId;
            this.x = x;
            this.y = y;
            this.z = z;
            this.originWorldId = originWorldId;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.interactionOrigin = interactionOrigin;
        }

        private String getOriginTooltip() {
            if (worldId == originWorldId && x == originX && y == originY && z == originZ) {
                return "";
            }
            Phrase originPhrase = interactionOrigin ? Phrase.LOOKUP_ENTITY_INTERACTION_ORIGIN : Phrase.LOOKUP_ENTITY_ORIGIN;
            return ChatUtils.getCoordinateTooltip(originWorldId, originX, originY, originZ, Phrase.build(originPhrase), true);
        }
    }
}
