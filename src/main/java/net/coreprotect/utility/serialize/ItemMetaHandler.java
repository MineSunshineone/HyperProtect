package net.coreprotect.utility.serialize;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

import org.bukkit.Bukkit;
import org.bukkit.FireworkEffect;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.banner.Pattern;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BannerMeta;
import org.bukkit.inventory.meta.CrossbowMeta;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.FireworkEffectMeta;
import org.bukkit.inventory.meta.FireworkMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.LeatherArmorMeta;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.meta.SuspiciousStewMeta;
import org.bukkit.potion.PotionEffect;

import net.coreprotect.bukkit.BukkitAdapter;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.StringUtils;

public class ItemMetaHandler {

    public static final String KEY_CE_ID = "hp:ce_id";
    public static final String KEY_BASE_MAT = "hp:base_mat";
    public static final String KEY_RAW_ITEM = "hp:raw_item";

    private ItemMetaHandler() {
        throw new IllegalStateException("Utility class");
    }

    public static String getEnchantmentName(Enchantment enchantment, int level) {
        String name = enchantment.getKey().getKey();

        switch (name) {
            case "vanishing_curse":
                name = "Curse of Vanishing";
                break;
            case "binding_curse":
                name = "Curse of Binding";
                break;
            default:
                name = StringUtils.capitalize(name.replace("_", " "), true);
                break;
        }

        if (enchantment.getMaxLevel() > 1) {
            name = name + " " + getEnchantmentLevel(level);
        }

        return name;
    }

    private static String getEnchantmentLevel(int level) {
        switch (level) {
            case 1:
                return "I";
            case 2:
                return "II";
            case 3:
                return "III";
            case 4:
                return "IV";
            case 5:
                return "V";
            case 6:
                return "VI";
            case 7:
                return "VII";
            case 8:
                return "VIII";
            case 9:
                return "IX";
            case 10:
                return "X";
            default:
                return Integer.toString(level);
        }
    }

    public static List<String> getEnchantments(ItemMeta itemMeta) {
        if (itemMeta == null) {
            return Collections.emptyList();
        }

        List<String> result = new ArrayList<>();
        Map<Enchantment, Integer> enchantments = itemMeta instanceof EnchantmentStorageMeta
                ? ((EnchantmentStorageMeta) itemMeta).getStoredEnchants() : itemMeta.getEnchants();

        for (Entry<Enchantment, Integer> entry : enchantments.entrySet()) {
            Enchantment enchantment = entry.getKey();
            Integer level = entry.getValue();

            result.add(getEnchantmentName(enchantment, level));
        }

        if (itemMeta.hasLore()) {
            for (String lore : itemMeta.getLore()) {
                result.add(Color.DARK_PURPLE + Color.ITALIC + lore);
            }
        }

        return result;
    }

    public static List<List<Map<String, Object>>> serialize(ItemStack item, Material type, String faceData, int slot) {
        List<List<Map<String, Object>>> metadata = new ArrayList<>();
        List<Object> modifiers = Collections.emptyList();

        if (item != null && item.hasItemMeta() && item.getItemMeta() != null) {
            ItemMeta itemMeta = item.getItemMeta().clone();
            modifiers = extractAttributeModifiers(itemMeta);
            serializeItemMeta(itemMeta, metadata, slot);
        }

        if (type != null && type.equals(Material.ARMOR_STAND)) {
            appendNamedEntry(metadata, "slot", slot);
        }

        if (faceData != null && !faceData.isEmpty()) {
            appendNamedEntry(metadata, "facing", faceData);
        }

        if (!modifiers.isEmpty()) {
            appendNamedEntry(metadata, "modifiers", modifiers);
        }

        appendCraftEngineMeta(item, metadata);
        return metadata;
    }

    private static List<Object> extractAttributeModifiers(ItemMeta itemMeta) {
        List<Object> modifiers = new ArrayList<>();
        if (itemMeta.hasAttributeModifiers()) {
            for (Map.Entry<Attribute, AttributeModifier> entry : itemMeta.getAttributeModifiers().entries()) {
                Map<Object, Map<String, Object>> attributeList = new HashMap<>();
                Attribute attribute = entry.getKey();
                AttributeModifier modifier = entry.getValue();

                itemMeta.removeAttributeModifier(attribute, modifier);
                attributeList.put(BukkitAdapter.ADAPTER.getRegistryKey(attribute), modifier.serialize());
                modifiers.add(attributeList);
            }
        }
        return modifiers;
    }

    private static void serializeItemMeta(ItemMeta itemMeta, List<List<Map<String, Object>>> metadata, int slot) {
        if (itemMeta instanceof LeatherArmorMeta) {
            serializeLeatherArmorMeta((LeatherArmorMeta) itemMeta, metadata);
        }
        else if (itemMeta instanceof PotionMeta) {
            serializePotionMeta((PotionMeta) itemMeta, metadata);
        }
        else if (itemMeta instanceof FireworkMeta) {
            serializeFireworkMeta((FireworkMeta) itemMeta, metadata);
        }
        else if (itemMeta instanceof FireworkEffectMeta) {
            serializeFireworkEffectMeta((FireworkEffectMeta) itemMeta, metadata);
        }
        else if (itemMeta instanceof BannerMeta) {
            serializeBannerMeta((BannerMeta) itemMeta, metadata);
        }
        else if (itemMeta instanceof CrossbowMeta) {
            serializeCrossbowMeta((CrossbowMeta) itemMeta, metadata, slot);
        }
        else if (itemMeta instanceof MapMeta) {
            serializeMapMeta((MapMeta) itemMeta, metadata);
        }
        else if (itemMeta instanceof SuspiciousStewMeta) {
            serializeSuspiciousStewMeta((SuspiciousStewMeta) itemMeta, metadata);
        }
        else {
            List<Map<String, Object>> list = new ArrayList<>();
            if (!BukkitAdapter.ADAPTER.getItemMeta(itemMeta, list, metadata, slot)) {
                list.add(itemMeta.serialize());
                metadata.add(list);
            }
        }
    }

    private static void serializeLeatherArmorMeta(LeatherArmorMeta meta, List<List<Map<String, Object>>> metadata) {
        LeatherArmorMeta subMeta = meta.clone();
        if (Bukkit.getServer() != null && Bukkit.getServer().getItemFactory() != null) {
            meta.setColor(Bukkit.getServer().getItemFactory().getDefaultLeatherColor());
        }
        addSingleEntry(metadata, meta.serialize());
        addSingleEntry(metadata, subMeta.getColor().serialize());
    }

    private static void serializePotionMeta(PotionMeta meta, List<List<Map<String, Object>>> metadata) {
        PotionMeta subMeta = meta.clone();
        meta.setColor(null);
        meta.clearCustomEffects();

        List<Map<String, Object>> list = new ArrayList<>();
        list.add(meta.serialize());
        if (subMeta.hasColor()) {
            list.add(subMeta.getColor().serialize());
        }
        metadata.add(list);

        if (subMeta.hasCustomEffects()) {
            for (PotionEffect effect : subMeta.getCustomEffects()) {
                addSingleEntry(metadata, effect.serialize());
            }
        }
    }

    private static void serializeFireworkMeta(FireworkMeta meta, List<List<Map<String, Object>>> metadata) {
        FireworkMeta subMeta = meta.clone();
        meta.clearEffects();
        addSingleEntry(metadata, meta.serialize());
        if (subMeta.hasEffects()) {
            for (FireworkEffect effect : subMeta.getEffects()) {
                serializeFireworkEffect(effect, metadata);
            }
        }
    }

    private static void serializeFireworkEffectMeta(FireworkEffectMeta meta, List<List<Map<String, Object>>> metadata) {
        FireworkEffectMeta subMeta = meta.clone();
        meta.setEffect(null);
        addSingleEntry(metadata, meta.serialize());
        if (subMeta.hasEffect()) {
            serializeFireworkEffect(subMeta.getEffect(), metadata);
        }
    }

    private static void serializeBannerMeta(BannerMeta meta, List<List<Map<String, Object>>> metadata) {
        BannerMeta subMeta = (BannerMeta) meta.clone();
        meta.setPatterns(new ArrayList<>());
        addSingleEntry(metadata, meta.serialize());
        for (Pattern pattern : subMeta.getPatterns()) {
            addSingleEntry(metadata, pattern.serialize());
        }
    }

    private static void serializeCrossbowMeta(CrossbowMeta meta, List<List<Map<String, Object>>> metadata, int slot) {
        CrossbowMeta subMeta = (CrossbowMeta) meta.clone();
        meta.setChargedProjectiles(null);
        addSingleEntry(metadata, meta.serialize());

        if (subMeta.hasChargedProjectiles()) {
            List<Map<String, Object>> projectiles = new ArrayList<>();
            for (ItemStack chargedProjectile : subMeta.getChargedProjectiles()) {
                Map<String, Object> itemMap = ItemUtils.serializeItemStack(chargedProjectile, null, slot);
                if (!itemMap.isEmpty()) {
                    projectiles.add(itemMap);
                }
            }
            metadata.add(projectiles);
        }
    }

    private static void serializeMapMeta(MapMeta meta, List<List<Map<String, Object>>> metadata) {
        MapMeta subMeta = meta.clone();
        meta.setColor(null);
        addSingleEntry(metadata, meta.serialize());
        if (subMeta.hasColor()) {
            addSingleEntry(metadata, subMeta.getColor().serialize());
        }
    }

    private static void serializeSuspiciousStewMeta(SuspiciousStewMeta meta, List<List<Map<String, Object>>> metadata) {
        SuspiciousStewMeta subMeta = meta.clone();
        meta.clearCustomEffects();
        addSingleEntry(metadata, meta.serialize());
        if (subMeta.hasCustomEffects()) {
            for (PotionEffect effect : subMeta.getCustomEffects()) {
                addSingleEntry(metadata, effect.serialize());
            }
        }
    }

    private static void addSingleEntry(List<List<Map<String, Object>>> metadata, Map<String, Object> entry) {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(entry);
        metadata.add(list);
    }

    private static void appendNamedEntry(List<List<Map<String, Object>>> metadata, String key, Object value) {
        Map<String, Object> meta = new HashMap<>();
        meta.put(key, value);
        addSingleEntry(metadata, meta);
    }

    private static void appendCraftEngineMeta(ItemStack item, List<List<Map<String, Object>>> metadata) {
        if (item == null) {
            return;
        }
        String customId = CraftEngineBridge.getCustomItemId(item);
        if (customId == null || customId.isEmpty()) {
            return;
        }
        Map<String, Object> ceMeta = new LinkedHashMap<>(3);
        ceMeta.put(KEY_CE_ID, customId);
        if (item.getType() != null) {
            ceMeta.put(KEY_BASE_MAT, item.getType().getKey().toString());
        }
        byte[] rawBytes = serializeRawItemBytes(item);
        if (rawBytes != null && rawBytes.length > 0 && rawBytes.length <= 65_536) {
            ceMeta.put(KEY_RAW_ITEM, rawBytes);
        }
        List<Map<String, Object>> list = new ArrayList<>(1);
        list.add(ceMeta);
        metadata.add(list);
    }

    private static byte[] serializeRawItemBytes(ItemStack item) {
        try {
            return item.serializeAsBytes();
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private static void serializeFireworkEffect(FireworkEffect effect, List<List<Map<String, Object>>> metadata) {
        List<Map<String, Object>> colorList = new ArrayList<>();
        List<Map<String, Object>> fadeList = new ArrayList<>();
        List<Map<String, Object>> list = new ArrayList<>();

        for (org.bukkit.Color color : effect.getColors()) {
            colorList.add(color.serialize());
        }

        for (org.bukkit.Color color : effect.getFadeColors()) {
            fadeList.add(color.serialize());
        }

        Map<String, Object> hasCheck = new HashMap<>();
        hasCheck.put("type", effect.getType());
        hasCheck.put("flicker", effect.hasFlicker());
        hasCheck.put("trail", effect.hasTrail());
        list.add(hasCheck);
        metadata.add(list);
        metadata.add(colorList);
        metadata.add(fadeList);
    }

}
