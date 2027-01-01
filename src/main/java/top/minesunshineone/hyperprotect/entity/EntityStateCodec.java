package top.minesunshineone.hyperprotect.entity;

import static net.coreprotect.utility.EntitySpawnTracking.isCushion;
import static net.coreprotect.utility.EntitySpawnTracking.isPlacedEntity;
import static net.coreprotect.utility.EntitySpawnTracking.isTracked;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.bukkit.DyeColor;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.material.Colorable;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.HorseContainerUtils;
import net.coreprotect.utility.entity.LivingEntityDetails;

/** Stable legacy entity, equipment and inventory layout; tracking state remains with the registry. */
public final class EntityStateCodec {
    private EntityStateCodec() {}

    private static final int KILL_LOCATION_INDEX = 8;

    public static List<Object> serializeState(Entity entity) {
        List<Object> state = new ArrayList<>();
        state.add(entity.getCustomName());
        state.add(entity.isCustomNameVisible());

        String variant = null;
        if (entity instanceof Boat) {
            variant = BukkitAdapter.ADAPTER.getBoatVariant((Boat) entity);
        }
        else if (isCushion(entity)) {
            DyeColor color = entity instanceof Colorable ? ((Colorable) entity).getColor() : PaperAdapter.ADAPTER.getCushionColor(entity);
            variant = color == null ? null : color.name();
        }
        state.add(variant);

        List<Object> inventoryData = null;
        if (entity instanceof InventoryHolder) {
            Inventory inventory = ((InventoryHolder) entity).getInventory();
            inventoryData = new ArrayList<>(inventory.getSize());
            for (ItemStack item : HorseContainerUtils.getContents(entity, inventory.getContents())) {
                inventoryData.add(serializeItem(item));
            }
        }
        state.add(inventoryData);

        List<Object> equipmentData = null;
        Object bodyEquipment = null;
        if (entity instanceof LivingEntity) {
            EntityEquipment equipment = ((LivingEntity) entity).getEquipment();
            if (equipment != null) {
                equipmentData = new ArrayList<>(6);
                equipmentData.add(serializeItem(equipment.getItemInMainHand()));
                equipmentData.add(serializeItem(equipment.getItemInOffHand()));
                equipmentData.add(serializeItem(equipment.getBoots()));
                equipmentData.add(serializeItem(equipment.getLeggings()));
                equipmentData.add(serializeItem(equipment.getChestplate()));
                equipmentData.add(serializeItem(equipment.getHelmet()));
                LivingEntityDetails.trimTrailingNulls(equipmentData);
                bodyEquipment = LivingEntityDetails.serializeBody(equipment);
            }
        }
        state.add(equipmentData);
        if (isCushion(entity)) {
            Location location = entity.getLocation();
            state.add(Arrays.asList(location.getYaw(), location.getPitch()));
        }
        else if (bodyEquipment != null) {
            state.add(bodyEquipment);
        }
        LivingEntityDetails.trimTrailingNulls(state);
        return state;
    }

    public static List<Object> serializeKillData(Entity entity) {
        List<Object> data = new ArrayList<>();
        data.add(new ArrayList<>());
        data.add(new ArrayList<>());
        data.add(serializeState(entity));
        data.add(entity.isCustomNameVisible());
        data.add(entity.getCustomName());
        data.add(new ArrayList<>());
        data.add(new ArrayList<>());
        data.add(isTracked(entity) ? entity.getUniqueId().toString() : null);

        Location location = entity.getLocation();
        List<Object> serializedLocation = new ArrayList<>();
        serializedLocation.add(location.getX());
        serializedLocation.add(location.getY());
        serializedLocation.add(location.getZ());
        serializedLocation.add(location.getYaw());
        serializedLocation.add(location.getPitch());
        data.add(serializedLocation);
        return data;
    }

    public static EntityType resolveSpawnType(int typeId, List<?> state) {
        String variant = state != null && state.size() > 2 && state.get(2) instanceof String ? (String) state.get(2) : null;
        return EntityUtils.getEntityType(typeId, variant);
    }

    public static EntityType resolveKillType(int typeId, List<?> data) {
        List<?> state = data != null && data.size() > 2 && data.get(2) instanceof List<?> ? (List<?>) data.get(2) : null;
        return resolveSpawnType(typeId, state);
    }

    public static Location getKillRestoreLocation(World world, List<Object> data) {
        if (world == null || data == null || data.size() <= KILL_LOCATION_INDEX || !(data.get(KILL_LOCATION_INDEX) instanceof List<?>)) {
            return null;
        }

        List<?> serializedLocation = (List<?>) data.get(KILL_LOCATION_INDEX);
        if (serializedLocation.size() < 5 || !(serializedLocation.get(0) instanceof Number) || !(serializedLocation.get(1) instanceof Number) || !(serializedLocation.get(2) instanceof Number) || !(serializedLocation.get(3) instanceof Number) || !(serializedLocation.get(4) instanceof Number)) {
            return null;
        }

        return new Location(world, ((Number) serializedLocation.get(0)).doubleValue(), ((Number) serializedLocation.get(1)).doubleValue(), ((Number) serializedLocation.get(2)).doubleValue(), ((Number) serializedLocation.get(3)).floatValue(), ((Number) serializedLocation.get(4)).floatValue());
    }

    public static void restoreKillState(Entity entity, List<Object> data) {
        if (!isPlacedEntity(entity) || data == null || data.size() <= 2 || !(data.get(2) instanceof List<?>)) {
            return;
        }

        @SuppressWarnings("unchecked")
        List<Object> state = (List<Object>) data.get(2);
        restoreState(entity, state);
    }

    public static ItemStack[] deserializeInventoryState(List<Object> state) {
        if (state == null || state.size() <= 3 || !(state.get(3) instanceof List<?>)) {
            return null;
        }

        List<?> inventoryData = (List<?>) state.get(3);
        ItemStack[] contents = new ItemStack[inventoryData.size()];
        for (int slot = 0; slot < contents.length; slot++) {
            contents[slot] = deserializeItem(inventoryData.get(slot));
        }
        return contents;
    }

    public static void restoreState(Entity entity, List<Object> state) {
        if (state == null || state.isEmpty()) {
            return;
        }
        restoreCustomName(entity, state);
        restoreVariant(entity, state);
        restoreInventory(entity, state);
        restoreEquipment(entity, state);
        restoreExtraState(entity, state);
    }

    private static void restoreCustomName(Entity entity, List<Object> state) {
        Object nameObj = state.get(0);
        if (nameObj == null || nameObj instanceof String) {
            entity.setCustomName((String) nameObj);
        }
        if (state.size() > 1 && state.get(1) instanceof Boolean) {
            entity.setCustomNameVisible((Boolean) state.get(1));
        }
    }

    private static void restoreVariant(Entity entity, List<Object> state) {
        if (state.size() <= 2 || !(state.get(2) instanceof String variant)) {
            return;
        }
        if (entity instanceof Boat boat) {
            BukkitAdapter.ADAPTER.setBoatVariant(boat, variant);
        }
        else if (isCushion(entity)) {
            restoreCushionColor(entity, variant);
        }
    }

    private static void restoreCushionColor(Entity entity, String variant) {
        try {
            DyeColor color = DyeColor.valueOf(variant);
            if (entity instanceof Colorable colorable) {
                colorable.setColor(color);
            }
            else {
                PaperAdapter.ADAPTER.setCushionColor(entity, color);
            }
        }
        catch (IllegalArgumentException ignored) {
            // Ignore unknown legacy dye color names
        }
    }

    private static void restoreInventory(Entity entity, List<Object> state) {
        if (!(entity instanceof InventoryHolder holder) || state.size() <= 3 || !(state.get(3) instanceof List<?>)) {
            return;
        }
        Inventory inventory = holder.getInventory();
        ItemStack[] contents = deserializeInventoryState(state);
        if (HorseContainerUtils.isHorseContainer(entity.getType())) {
            HorseContainerUtils.setContents(entity, HorseContainerUtils.normalizeContents(entity.getType(), contents));
        }
        else {
            inventory.setContents(Arrays.copyOf(contents, inventory.getSize()));
        }
    }

    private static void restoreEquipment(Entity entity, List<Object> state) {
        if (!(entity instanceof LivingEntity living) || state.size() <= 4 || !(state.get(4) instanceof List<?> equipmentData)) {
            return;
        }
        EntityEquipment equipment = living.getEquipment();
        if (equipment != null) {
            equipment.setItemInMainHand(getItem(equipmentData, 0));
            equipment.setItemInOffHand(getItem(equipmentData, 1));
            equipment.setBoots(getItem(equipmentData, 2));
            equipment.setLeggings(getItem(equipmentData, 3));
            equipment.setChestplate(getItem(equipmentData, 4));
            equipment.setHelmet(getItem(equipmentData, 5));
        }
    }

    private static void restoreExtraState(Entity entity, List<Object> state) {
        if (state.size() <= 5) {
            return;
        }
        Object extra = state.get(5);
        if (isCushion(entity) && extra instanceof List<?> rotation) {
            if (rotation.size() == 2 && rotation.get(0) instanceof Number yaw && rotation.get(1) instanceof Number pitch) {
                entity.setRotation(yaw.floatValue(), pitch.floatValue());
            }
        }
        else if (entity instanceof LivingEntity living) {
            LivingEntityDetails.restoreBody(living.getEquipment(), extra);
        }
    }

    private static Object serializeItem(ItemStack item) {
        return item == null || BlockUtils.isAir(item.getType()) ? null : item.serialize();
    }

    private static ItemStack getItem(List<?> items, int index) {
        return index < items.size() ? deserializeItem(items.get(index)) : null;
    }

    private static ItemStack deserializeItem(Object value) {
        if (!(value instanceof Map<?, ?>)) {
            return null;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> itemData = (Map<String, Object>) value;
        try {
            return ItemStack.deserialize(itemData);
        }
        catch (Exception | LinkageError ignored) {
            return null;
        }
    }
}
