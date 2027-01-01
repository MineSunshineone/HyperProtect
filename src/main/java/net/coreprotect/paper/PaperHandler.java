package net.coreprotect.paper;

import java.lang.reflect.Method;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bukkit.Bukkit;
import org.bukkit.DyeColor;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.Skull;
import org.bukkit.block.sign.Side;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Firework;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.plugin.Plugin;
import org.bukkit.profile.PlayerTextures;

import com.destroystokyo.paper.entity.villager.Reputation;
import com.destroystokyo.paper.entity.villager.ReputationType;
import com.destroystokyo.paper.profile.PlayerProfile;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.model.entity.VillagerReputationData;
import net.coreprotect.utility.AdapterMethods;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.SkullProfileUtils;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

public class PaperHandler extends PaperAdapter {

    private static final String HEX_DARK_AQUA = "§x§3§1§b§0§e§8";
    private volatile boolean missingSignInteractableSide;
    private volatile boolean supportsAdventure = true;
    private final AtomicBoolean loggedAdventureFallback = new AtomicBoolean(false);

    public PaperHandler() {
        Color.DARK_AQUA = HEX_DARK_AQUA;
    }

    @Override
    public LivingEntity getFireworkRider(Firework firework) {
        LivingEntity rider = super.getFireworkRider(firework);
        return rider == null ? firework.getBoostedEntity() : rider;
    }

    @Override
    public boolean isStopping(Server server) {
        return server.isStopping();
    }

    @Override
    public double getAverageTickTime(Server server) {
        try {
            return server.getAverageTickTime();
        }
        catch (UnsupportedOperationException ignored) {
            return -1.0D;
        }
    }

    @Override
    public CompletableFuture<Boolean> teleportAsync(Entity entity, Location location) {
        return entity.teleportAsync(location);
    }

    @Override
    public void prefetchChunk(World world, int chunkX, int chunkZ) {
        if (!isOwnedByCurrentRegion(world, chunkX, chunkZ) || !world.isChunkLoaded(chunkX, chunkZ)) {
            world.getChunkAtAsync(chunkX, chunkZ);
        }
    }

    @Override
    public CompletableFuture<org.bukkit.Chunk> prefetchChunkAsync(World world, int chunkX, int chunkZ) {
        if (isOwnedByCurrentRegion(world, chunkX, chunkZ) && world.isChunkLoaded(chunkX, chunkZ)) {
            return CompletableFuture.completedFuture(world.getChunkAt(chunkX, chunkZ));
        }
        return world.getChunkAtAsync(chunkX, chunkZ);
    }

    @Override
    public InventoryHolder getHolder(Inventory holder, boolean useSnapshot) {
        return holder.getHolder(useSnapshot);
    }

    @Override
    public BlockState getBlockState(Block block, boolean useSnapshot) {
        return block.getState(useSnapshot);
    }

    @Override
    public boolean isReplaceable(Block block) {
        return block != null && block.isReplaceable();
    }

    @Override
    public List<Object> getVillagerReputations(Villager villager) {
        List<Object> reputations = new ArrayList<>();
        for (Map.Entry<UUID, Reputation> entry : villager.getReputations().entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            List<Object> values = new ArrayList<>();
            for (ReputationType type : ReputationType.values()) {
                if (entry.getValue().hasReputationSet(type)) {
                    values.add(List.of(type.name(), entry.getValue().getReputation(type)));
                }
            }
            if (!values.isEmpty()) {
                reputations.add(List.of(entry.getKey().toString(), values));
            }
        }
        return reputations;
    }

    @Override
    public boolean setVillagerReputations(Villager villager, List<?> reputations) {
        Map<UUID, Reputation> result = new HashMap<>();
        for (Object reputationObject : reputations) {
            VillagerReputationData data = VillagerReputationData.parse(reputationObject);
            if (data == null) {
                continue;
            }

            Reputation reputation = new Reputation();
            for (VillagerReputationData.Value value : data.values()) {
                ReputationType type = (ReputationType) BukkitAdapter.getLegacyEnumValue(ReputationType.class, value.type());
                if (type != null) {
                    reputation.setReputation(type, value.amount());
                }
            }
            result.put(data.uuid(), reputation);
        }

        villager.setReputations(result);
        return true;
    }

    @Override
    public Object getVillagerRestocksToday(Villager villager) {
        return villager.getRestocksToday();
    }

    @Override
    public void setVillagerRestocksToday(Villager villager, Object value) {
        if (value instanceof Number) {
            villager.setRestocksToday(((Number) value).intValue());
        }
    }

    @Override
    public void addMerchantRecipeMeta(MerchantRecipe recipe, List<Object> recipeData) {
        recipeData.add(recipe.shouldIgnoreDiscounts());
    }

    @Override
    public void setMerchantRecipeMeta(MerchantRecipe recipe, List<?> recipeData) {
        if (recipeData.size() <= 7) {
            return;
        }
        Object value = recipeData.size() > 8 && recipeData.get(8) instanceof Boolean ? recipeData.get(8) : recipeData.get(7);
        if (value instanceof Boolean) {
            recipe.setIgnoreDiscounts((Boolean) value);
        }
    }

    @Override
    public DyeColor getCushionColor(Entity entity) {
        try {
            Object handle = AdapterMethods.invokeNoArguments(entity, "getHandle");
            Object color = AdapterMethods.invokeNoArguments(handle, "getColor");
            Object id = AdapterMethods.invokeNoArguments(color, "getId");
            if (!(id instanceof Number)) {
                return null;
            }
            return DyeColor.getByWoolData(((Number) id).byteValue());
        }
        catch (ReflectiveOperationException | LinkageError e) {
            ErrorReporter.report(e);
            return null;
        }
    }

    @Override
    public void setCushionColor(Entity entity, DyeColor color) {
        if (color == null) {
            return;
        }
        try {
            Object handle = AdapterMethods.invokeNoArguments(entity, "getHandle");
            if (handle == null) {
                return;
            }
            Method getter = AdapterMethods.find(handle.getClass(), "getColor");
            if (getter == null) {
                return;
            }
            Class<?> colorClass = getter.getReturnType();
            Method resolveColor = AdapterMethods.find(colorClass, "byId", int.class);
            Method setColor = AdapterMethods.find(handle.getClass(), "setColor", colorClass);
            if (resolveColor != null && setColor != null) {
                Object value = resolveColor.invoke(null, (int) color.getWoolData());
                if (value != null) {
                    setColor.invoke(handle, value);
                }
            }
        }
        catch (ReflectiveOperationException | LinkageError e) {
            ErrorReporter.report(e);
        }
    }

    @Override
    public Object getVillagerGossipDecayTime(Villager villager) {
        try {
            return AdapterMethods.invokeNoArguments(villager, "getGossipDecayTime");
        }
        catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }

    @Override
    public void setVillagerGossipDecayTime(Villager villager, Object value) {
        if (value instanceof Number) {
            try {
                Method method = AdapterMethods.find(villager.getClass(), "setGossipDecayTime", long.class);
                if (method != null) {
                    method.invoke(villager, ((Number) value).longValue());
                }
            }
            catch (ReflectiveOperationException | LinkageError ignored) {
                // Villager gossip decay reflection is optional on older server builds.
            }
        }
    }

    boolean isAdventureSupported() {
        return supportsAdventure;
    }

    private void disableAdventure(LinkageError error) {
        supportsAdventure = false;
        if (loggedAdventureFallback.compareAndSet(false, true)) {
            String message = "[HyperProtect] Adventure component API linkage error (" + error.getClass().getSimpleName()
                    + (error.getMessage() != null ? ": " + error.getMessage() : "")
                    + "); falling back to plain legacy chat formatting.";
            if (Bukkit.getServer() != null) {
                Bukkit.getLogger().log(Level.WARNING, message, error);
            }
            else {
                Logger.getLogger(PaperHandler.class.getName()).log(Level.WARNING, message, error);
            }
        }
    }

    @Override
    public boolean sendComponent(CommandSender sender, String string, String bypass) {
        if (!supportsAdventure || sender == null || string == null) {
            return false;
        }
        try {
            return PaperComponentChat.sendComponent(sender, string, bypass);
        }
        catch (LinkageError e) {
            disableAdventure(e);
            return false;
        }
    }

    @Override
    public boolean sendMessage(CommandSender sender, String message) {
        if (!supportsAdventure || sender == null || message == null) {
            return false;
        }
        try {
            return PaperComponentChat.sendMessage(sender, message);
        }
        catch (LinkageError e) {
            disableAdventure(e);
            return false;
        }
    }

    @Override
    public boolean sendInspectorActionBar(Player player, String prefix, String suffix) {
        if (!supportsAdventure || player == null) {
            return false;
        }
        try {
            return PaperComponentChat.sendInspectorActionBar(player, prefix, suffix);
        }
        catch (LinkageError e) {
            disableAdventure(e);
            return false;
        }
    }

    @Override
    public boolean isOwnedByCurrentRegion(Entity entity) {
        return !ConfigHandler.isFolia || Bukkit.isOwnedByCurrentRegion(entity);
    }

    @Override
    public boolean isOwnedByCurrentRegion(World world, int chunkX, int chunkZ) {
        return !ConfigHandler.isFolia || Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ);
    }

    @Override
    public boolean executeEntityTask(Plugin plugin, Entity entity, Runnable task, Runnable retiredTask) {
        return executeEntityTask(plugin, entity, task, retiredTask, 0L);
    }

    @Override
    public boolean executeEntityTask(Plugin plugin, Entity entity, Runnable task, Runnable retiredTask, long delayTicks) {
        if (!ConfigHandler.isFolia) {
            return false;
        }
        return entity.getScheduler().execute(plugin, task, retiredTask, Math.max(0L, delayTicks));
    }

    @Override
    public void scheduleSyncDelayedTask(Plugin plugin, Runnable task, Runnable retiredTask, Object regionData, long delayTicks) {
        if (regionData instanceof Location location) {
            if (location.getWorld() == null) {
                throw new java.util.concurrent.RejectedExecutionException("Region world unavailable");
            }
            if (delayTicks <= 0L) {
                plugin.getServer().getRegionScheduler().run(plugin, location, value -> task.run());
            }
            else {
                plugin.getServer().getRegionScheduler().runDelayed(plugin, location, value -> task.run(), delayTicks);
            }
        }
        else if (regionData instanceof Entity entity) {
            var scheduled = delayTicks <= 0L ? entity.getScheduler().run(plugin, value -> task.run(), retiredTask)
                    : entity.getScheduler().runDelayed(plugin, value -> task.run(), retiredTask, delayTicks);
            if (scheduled == null) {
                throw new java.util.concurrent.RejectedExecutionException("Entity already retired");
            }
        }
        else {
            if (delayTicks <= 0L) {
                plugin.getServer().getGlobalRegionScheduler().run(plugin, value -> task.run());
            }
            else {
                plugin.getServer().getGlobalRegionScheduler().runDelayed(plugin, value -> task.run(), delayTicks);
            }
        }
    }

    @Override
    public Object scheduleSyncRepeatingTask(Plugin plugin, Runnable task, Object regionData, long delayTicks, long periodTicks) {
        return scheduleSyncRepeatingTask(plugin, task, null, regionData, delayTicks, periodTicks);
    }

    @Override
    public Object scheduleSyncRepeatingTask(Plugin plugin, Runnable task, Runnable retiredTask, Object regionData, long delayTicks, long periodTicks) {
        long initialDelay = Math.max(1L, delayTicks);
        long period = Math.max(1L, periodTicks);
        if (regionData instanceof Location location) {
            if (location.getWorld() == null) {
                return null;
            }
            return plugin.getServer().getRegionScheduler().runAtFixedRate(plugin, location, value -> task.run(), initialDelay, period);
        }
        else if (regionData instanceof Entity entity) {
            return entity.getScheduler().runAtFixedRate(plugin, value -> task.run(), retiredTask, initialDelay, period);
        }
        else {
            return plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, value -> task.run(), initialDelay, period);
        }
    }

    @Override
    public void scheduleAsyncDelayedTask(Plugin plugin, Runnable task, long delayTicks) {
        if (delayTicks <= 0L) {
            plugin.getServer().getAsyncScheduler().runNow(plugin, value -> task.run());
        }
        else {
            plugin.getServer().getAsyncScheduler().runDelayed(plugin, value -> task.run(), delayTicks * 50L, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public boolean cancelScheduledTask(Object task) {
        if (task instanceof ScheduledTask scheduledTask) {
            scheduledTask.cancel();
            return true;
        }
        return false;
    }

    @Override
    public Boolean getSignInteractionSide(Sign sign, Player player) {
        Boolean front = super.getSignInteractionSide(sign, player);
        if (front != null) {
            return front;
        }

        if (missingSignInteractableSide) {
            return null;
        }

        Side side;
        try {
            side = sign.getInteractableSideFor(player);
        }
        catch (LinkageError e) {
            missingSignInteractableSide = true;
            return null;
        }
        return side == null ? null : side == Side.FRONT;
    }

    @Override
    public String getLine(Sign sign, int line) {
        if (line < 0 || line >= 8) {
            return "";
        }
        if (!supportsAdventure) {
            return super.getLine(sign, line);
        }
        try {
            if (line < 4) {
                return LegacyComponentSerializer.legacySection().serialize(sign.getSide(Side.FRONT).line(line));
            }
            return LegacyComponentSerializer.legacySection().serialize(sign.getSide(Side.BACK).line(line - 4));
        }
        catch (LinkageError e) {
            disableAdventure(e);
            return super.getLine(sign, line);
        }
    }

    @Override
    public String getSkullOwner(Skull skull) {
        PlayerProfile playerProfile = skull.getPlayerProfile();
        if (playerProfile == null) {
            return null;
        }

        String owner = playerProfile.getName();
        if (playerProfile.getId() != null) {
            owner = playerProfile.getId().toString();
        }
        else if (Config.getGlobal().MYSQL && owner != null && owner.length() > 255) {
            return owner.substring(0, 255);
        }

        return owner;
    }

    @Override
    public void setSkullOwner(Skull skull, String owner) {
        UUID uuid = SkullProfileUtils.parseOwnerUuid(owner);
        if (uuid == null && !SkullProfileUtils.isOwnerName(owner)) {
            return;
        }

        try {
            PlayerProfile profile = uuid == null ? Bukkit.createProfile(owner) : Bukkit.createProfile(uuid);
            skull.setPlayerProfile(profile);
        }
        catch (IllegalArgumentException ignored) {
        }
    }

    @Override
    public String getSkullSkin(Skull skull) {
        PlayerProfile playerProfile = skull.getPlayerProfile();
        if (playerProfile == null) {
            return null;
        }

        URL skin = playerProfile.getTextures().getSkin();
        return skin == null ? null : skin.toString();
    }

    @Override
    public void setSkullSkin(Skull skull, String skin) {
        try {
            URL skinUrl = SkullProfileUtils.getSkinUrl(skin);
            if (skinUrl == null) {
                return;
            }

            PlayerProfile playerProfile = skull.getPlayerProfile();
            if (playerProfile == null) {
                playerProfile = Bukkit.createProfile(UUID.randomUUID());
            }

            PlayerTextures textures = playerProfile.getTextures();
            textures.setSkin(skinUrl);
            playerProfile.setTextures(textures);
            skull.setPlayerProfile(playerProfile);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    @Override
    public boolean sendLink(CommandSender sender, String label, String display, String suffix, String url) {
        if (!supportsAdventure || sender == null) {
            return false;
        }
        try {
            return PaperComponentChat.sendLink(sender, label, display, suffix, url);
        }
        catch (LinkageError e) {
            disableAdventure(e);
            return false;
        }
    }
}
