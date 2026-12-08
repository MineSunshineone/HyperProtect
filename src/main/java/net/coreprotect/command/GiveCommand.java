package net.coreprotect.command;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import net.coreprotect.CoreProtect;
import net.coreprotect.command.parser.GivableItemIdParser;
import net.coreprotect.command.ui.UiContext;
import net.coreprotect.command.ui.UiFlag;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatMessage;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.Util;

/**
 * Hardened {@code /co give} command (H3):
 * <ul>
 *   <li>Eliminates global sequential IDOR pool ({@code ItemUtils.GIVABLE_ITEMS})</li>
 *   <li>Isolates givable items per {@code (PlayerUUID, random short token)} with 5-minute TTL</li>
 *   <li>Enforces strict owner verification, per-player cooldown, and structured audit logging</li>
 * </ul>
 */
public class GiveCommand {

    public enum GiveResult {
        GIVEN,
        INVENTORY_FULL,
        INVALID_ITEM,
        NO_PERMISSION,
        THROTTLED,
        UNAVAILABLE
    }

    public static final long GIVE_COOLDOWN_MILLIS = 1_000L;
    public static final long TOKEN_TTL_MINUTES = 5L;

    private static final Logger AUDIT_LOGGER = Logger.getLogger("HyperProtect");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] TOKEN_ALPHABET = "0123456789abcdefghjkmnpqrstvwxyz".toCharArray();
    private static final int TOKEN_LENGTH = 10;

    private static final Cache<TokenKey, TokenEntry> TOKEN_STORE = Caffeine.newBuilder()
            .expireAfterWrite(TOKEN_TTL_MINUTES, TimeUnit.MINUTES)
            .maximumSize(4096)
            .build();

    private static final ConcurrentHashMap<UUID, Long> LAST_GIVE_NANOS = new ConcurrentHashMap<>();

    public static final class TokenKey {
        private final UUID ownerUuid;
        private final String token;

        public TokenKey(UUID ownerUuid, String token) {
            this.ownerUuid = Objects.requireNonNull(ownerUuid, "ownerUuid");
            this.token = Objects.requireNonNull(token, "token");
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof TokenKey)) {
                return false;
            }
            TokenKey other = (TokenKey) o;
            return ownerUuid.equals(other.ownerUuid) && token.equals(other.token);
        }

        @Override
        public int hashCode() {
            return Objects.hash(ownerUuid, token);
        }
    }

    public static final class TokenEntry {
        private final UUID ownerUuid;
        private final String ownerName;
        private final ItemStack itemSnapshot;
        private final String sourceInfo;
        private final long createdAtMillis;

        TokenEntry(UUID ownerUuid, String ownerName, ItemStack itemSnapshot, String sourceInfo, long createdAtMillis) {
            this.ownerUuid = ownerUuid;
            this.ownerName = ownerName;
            this.itemSnapshot = itemSnapshot;
            this.sourceInfo = sourceInfo;
            this.createdAtMillis = createdAtMillis;
        }

        public UUID ownerUuid() {
            return ownerUuid;
        }

        public String ownerName() {
            return ownerName;
        }

        public ItemStack itemSnapshot() {
            return itemSnapshot;
        }

        public String sourceInfo() {
            return sourceInfo;
        }

        public long createdAtMillis() {
            return createdAtMillis;
        }
    }

    /**
     * Registers a givable item strictly scoped to the viewing player with a random short token
     * and 5-minute TTL.
     */
    public static String registerGivableItem(CommandSender viewer, ItemStack item, String sourceInfo) {
        if (!(viewer instanceof Player) || item == null) {
            return null;
        }
        Player player = (Player) viewer;
        return registerGivableItem(player.getUniqueId(), player.getName(), item, sourceInfo);
    }

    public static String registerGivableItem(UUID ownerUuid, String ownerName, ItemStack item, String sourceInfo) {
        if (ownerUuid == null || item == null) {
            return null;
        }
        String token = generateToken();
        ItemStack snapshot = item.clone();
        TokenEntry entry = new TokenEntry(ownerUuid, ownerName != null ? ownerName : ownerUuid.toString(),
                snapshot, sourceInfo != null ? sourceInfo : "lookup", System.currentTimeMillis());
        TOKEN_STORE.put(new TokenKey(ownerUuid, token), entry);
        return token;
    }

    /**
     * Resolves a givable item ONLY if the requester UUID matches the token owner.
     */
    public static TokenEntry resolveOwnedEntry(UUID requesterUuid, String token) {
        if (requesterUuid == null || token == null || token.isEmpty()) {
            return null;
        }
        TokenEntry entry = TOKEN_STORE.getIfPresent(new TokenKey(requesterUuid, token));
        if (entry == null || !requesterUuid.equals(entry.ownerUuid)) {
            return null;
        }
        return entry;
    }

    public static ItemStack resolveOwnedItem(UUID requesterUuid, String token) {
        TokenEntry entry = resolveOwnedEntry(requesterUuid, token);
        return entry == null ? null : entry.itemSnapshot.clone();
    }

    public static void clearTokensForTesting() {
        TOKEN_STORE.invalidateAll();
        LAST_GIVE_NANOS.clear();
    }

    public static String createGiveTokenComponent(String phrase, String command, String token) {
        if (token == null || token.isEmpty()) {
            return "";
        }
        return Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_COMMAND + "|"
                + Chat.escapeComponent("/" + command + " give #" + token) + "|"
                + Chat.escapeComponentTags(phrase) + Chat.COMPONENT_TAG_CLOSE;
    }

    public static void runCommand(CommandSender sender, Command command, boolean permission, String[] args) {
        String fallback = (command != null && command.getName() != null && !command.getName().trim().isEmpty()) ? command.getName().trim() : "hp";
        runCommand(sender, command, fallback, permission, args);
    }

    public static void runCommand(CommandSender sender, Command command, String label, boolean permission, String[] args) {
        if (UiContext.current() == UiFlag.DEFAULT && args != null) {
            CommandArguments.UiFlagResult flagResult = CommandArguments.extractUiFlags(args);
            if (flagResult.flag != UiFlag.DEFAULT) {
                try (UiContext.Scope ignored = UiContext.push(flagResult.flag)) {
                    runCommand(sender, command, label, permission, flagResult.args);
                }
                return;
            }
            args = flagResult.args;
        }
        String safeLabel = (label != null && !label.trim().isEmpty())
                ? label.trim()
                : ((command != null && command.getName() != null && !command.getName().trim().isEmpty()) ? command.getName().trim() : "hp");
        if (!permission) {
            Chat.sendMessage(sender, new ChatMessage(Phrase.build(Phrase.NO_PERMISSION)).build());
            return;
        }

        String token = GivableItemIdParser.parseStrictGivableToken(args);
        if (token == null) {
            String usage = Phrase.build(Phrase.USAGE_GIVE, "/" + safeLabel);
            Chat.sendMessage(sender, new ChatMessage(Phrase.build(Phrase.MISSING_PARAMETERS, Color.WHITE, usage)).build());
            return;
        }

        if (!(sender instanceof Player)) {
            Chat.sendMessage(sender, new ChatMessage(Phrase.build(Phrase.COMMAND_PLAYERS)).build());
            return;
        }

        Player player = (Player) sender;
        if (!isLivePlayer(player)) {
            return;
        }
        TokenEntry previewEntry = resolveOwnedEntry(player.getUniqueId(), token);
        Util.SenderConnection connection = Util.captureSenderConnection(player);
        giveItem(player, token, false, true, true).whenComplete((result, error) -> {
            if (error != null || result == null || !connection.isConnected()) {
                return;
            }
            switch (result) {
                case GIVEN:
                    if (previewEntry != null && previewEntry.itemSnapshot() != null) {
                        String matName = previewEntry.itemSnapshot().getType() != null
                                ? LocalizedNames.formatMaterialPlain(previewEntry.itemSnapshot().getType().name().toLowerCase(java.util.Locale.ROOT))
                                : "item";
                        Chat.sendMessage(sender, new ChatMessage(Phrase.build(Phrase.GIVE_SUCCESS, Color.DARK_AQUA + matName + Color.WHITE, Integer.toString(previewEntry.itemSnapshot().getAmount()))).build());
                    }
                    break;
                case INVENTORY_FULL:
                    Chat.sendMessage(sender, new ChatMessage(Phrase.build(Phrase.INVENTORY_FULL)).build());
                    break;
                case INVALID_ITEM:
                    Chat.sendMessage(sender, new ChatMessage(Phrase.build(Phrase.INVALID_ITEM_ID)).build());
                    break;
                case NO_PERMISSION:
                    Chat.sendMessage(sender, new ChatMessage(Phrase.build(Phrase.NO_PERMISSION)).build());
                    break;
                case THROTTLED:
                    Chat.sendMessage(sender, new ChatMessage(Phrase.build(Phrase.COMMAND_THROTTLED)).build());
                    break;
                case UNAVAILABLE:
                    Chat.sendMessage(sender, new ChatMessage(Phrase.build(Phrase.ACTION_NOT_SUPPORTED)).build());
                    break;
            }
        });
    }

    public static CompletableFuture<GiveResult> giveItem(Player player, String token) {
        return giveItem(player, token, true, true, true);
    }

    /**
     * Backward-compatible numeric overload; strictly routes through the per-player isolated
     * token store (never reads the legacy global {@code ItemUtils.GIVABLE_ITEMS} pool).
     */
    public static CompletableFuture<GiveResult> giveItem(Player player, long itemId) {
        return giveItem(player, Long.toString(itemId), true, true, true);
    }

    private static CompletableFuture<GiveResult> giveItem(Player player, String token, boolean checkPermissionInline, boolean checkPermissionDeferred, boolean enforceLivePlayer) {
        if (player == null) {
            return CompletableFuture.completedFuture(GiveResult.UNAVAILABLE);
        }

        if (isOwningThread(player)) {
            return CompletableFuture.completedFuture(giveItemOnOwningThread(player, token, checkPermissionInline, enforceLivePlayer));
        }

        if (enforceLivePlayer && !isLivePlayer(player)) {
            return CompletableFuture.completedFuture(GiveResult.UNAVAILABLE);
        }

        Util.SenderConnection connection = Util.captureSenderConnection(player);
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin == null || !plugin.isEnabled()) {
            return CompletableFuture.completedFuture(GiveResult.UNAVAILABLE);
        }

        CompletableFuture<GiveResult> future = new CompletableFuture<>();
        Scheduler.executeEntityTask(
                plugin,
                player,
                () -> {
                    try {
                        if (!connection.isConnected()) {
                            future.complete(GiveResult.UNAVAILABLE);
                            return;
                        }
                        future.complete(giveItemOnOwningThread(player, token, checkPermissionDeferred, enforceLivePlayer));
                    }
                    catch (Throwable failure) {
                        future.completeExceptionally(failure);
                        if (failure instanceof Error) {
                            throw (Error) failure;
                        }
                    }
                },
                () -> future.complete(GiveResult.UNAVAILABLE));
        return future;
    }

    private static boolean isLivePlayer(Player player) {
        if (player == null) {
            return false;
        }
        Server server = Bukkit.getServer();
        if (server == null) {
            return true;
        }
        if (!player.isOnline()) {
            return false;
        }
        UUID uuid = player.getUniqueId();
        return uuid == null || server.getPlayer(uuid) == player;
    }

    private static boolean isOwningThread(Player player) {
        if (ConfigHandler.isFolia) {
            return PaperAdapter.ADAPTER == null || PaperAdapter.ADAPTER.isOwnedByCurrentRegion(player);
        }
        return Bukkit.getServer() == null || Bukkit.isPrimaryThread();
    }

    private static boolean tryAcquireGiveCooldown(UUID playerUuid) {
        long nowNanos = System.nanoTime();
        long cooldownNanos = TimeUnit.MILLISECONDS.toNanos(GIVE_COOLDOWN_MILLIS);
        boolean[] allowed = new boolean[] { false };
        LAST_GIVE_NANOS.compute(playerUuid, (key, previous) -> {
            if (previous != null && (nowNanos - previous.longValue()) < cooldownNanos) {
                return previous;
            }
            allowed[0] = true;
            return Long.valueOf(nowNanos);
        });
        return allowed[0];
    }

    private static GiveResult giveItemOnOwningThread(Player player, String token, boolean checkPermission, boolean enforceLivePlayer) {
        if (enforceLivePlayer && !isLivePlayer(player)) {
            return GiveResult.UNAVAILABLE;
        }
        if (checkPermission && !player.hasPermission("coreprotect.give")) {
            return GiveResult.NO_PERMISSION;
        }
        UUID playerUuid = player.getUniqueId();
        if (playerUuid == null) {
            return GiveResult.UNAVAILABLE;
        }

        TokenEntry entry = resolveOwnedEntry(playerUuid, token);
        if (entry == null) {
            return GiveResult.INVALID_ITEM;
        }

        if (!tryAcquireGiveCooldown(playerUuid)) {
            return GiveResult.THROTTLED;
        }

        ItemStack item = entry.itemSnapshot.clone();
        PlayerInventory inventory = player.getInventory();
        if (inventory == null) {
            return GiveResult.UNAVAILABLE;
        }

        ItemStack[] storageContents = inventory.getStorageContents();
        if (storageContents != null && storageContents.length > 0) {
            ItemStack[] snapshot = ItemUtils.getContainerState(storageContents);
            long remaining = ItemUtils.insertIntoContainerSnapshot(snapshot, item, item.getAmount(), inventory.getMaxStackSize());
            if (remaining > 0) {
                return GiveResult.INVENTORY_FULL;
            }
        }

        Map<Integer, ItemStack> leftover = inventory.addItem(item);
        if (leftover != null && !leftover.isEmpty()) {
            return GiveResult.INVENTORY_FULL;
        }

        // Structured audit log for /co give issuance (H3).
        logAuditEvent(player, token, item, entry.sourceInfo);
        return GiveResult.GIVEN;
    }

    private static void logAuditEvent(Player player, String token, ItemStack item, String sourceInfo) {
        String material = item.getType() != null ? item.getType().name() : "UNKNOWN";
        int amount = item.getAmount();
        String metaHash = computeItemHash(item);
        AUDIT_LOGGER.info("[AUDIT][give] player=" + player.getName()
                + " uuid=" + player.getUniqueId()
                + " token=" + token
                + " material=" + material
                + " amount=" + amount
                + " metaHash=" + metaHash
                + " source=" + sourceInfo);
    }

    private static String computeItemHash(ItemStack item) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String summary = (item.getType() != null ? item.getType().name() : "") + ":" + item.getAmount()
                    + ":" + (item.hasItemMeta() && item.getItemMeta() != null ? item.getItemMeta().toString() : "");
            byte[] digest = md.digest(summary.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8 && i < digest.length; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        }
        catch (Exception e) {
            return "unknown";
        }
    }

    private static String generateToken() {
        char[] chars = new char[TOKEN_LENGTH];
        for (int i = 0; i < TOKEN_LENGTH; i++) {
            chars[i] = TOKEN_ALPHABET[RANDOM.nextInt(TOKEN_ALPHABET.length)];
        }
        return new String(chars);
    }
}
