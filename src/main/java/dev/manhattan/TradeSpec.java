package dev.manhattan;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.trading.MerchantOffer;

import java.util.Locale;

/**
 * Matches a villager {@link MerchantOffer} by primary payment ({@code costA}), optional secondary payment
 * ({@code costB}), optional result item, and optional result enchantment requirement.
 */
public record TradeSpec(Item costA, Item result, Item costB, String enchantId, int minEnchantLevel) {

    public record EnchantReq(String id, int minLevel) {}

    /**
     * Parses an enchantment spec like {@code "mending"}, {@code "minecraft:mending"}, {@code "efficiency:5"}, or
     * {@code "efficiency 5"}. Returns {@code null} for null or blank input.
     */
    public static EnchantReq parseEnchantSpec(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("minecraft:")) s = s.substring("minecraft:".length());
        if (s.isEmpty()) return null;

        String[] parts = s.split("[:\\s]+", 2);
        String id = parts[0].trim();
        if (id.isEmpty()) return null;
        int minLevel = 1;
        if (parts.length > 1 && !parts[1].isBlank()) {
            try {
                minLevel = Math.max(1, Integer.parseInt(parts[1].trim()));
            } catch (NumberFormatException ignored) {
                minLevel = 1;
            }
        }
        return new EnchantReq(id, minLevel);
    }

    public static TradeSpec sellOnly(Item costA) {
        return new TradeSpec(costA, null, null, null, 0);
    }

    public static TradeSpec of(Item costA, Item result, Item costB, String enchantSpec) {
        EnchantReq req = parseEnchantSpec(enchantSpec);
        return new TradeSpec(costA, result, costB, req == null ? null : req.id(), req == null ? 0 : req.minLevel());
    }

    public boolean matches(MerchantOffer offer) {
        if (offer == null || costA == null || !offer.getCostA().is(costA)) return false;
        if (costB == null ? !offer.getCostB().isEmpty() : !offer.getCostB().is(costB)) return false;
        if (result != null && !offer.getResult().is(result)) return false;
        if (enchantId != null && !enchantId.isEmpty()) {
            if (enchantLevel(offer.getResult(), enchantId) < minEnchantLevel) return false;
        }
        return true;
    }

    /**
     * Returns the highest level of {@code enchantPath} present on {@code st}, checking both regular
     * enchantments and {@link DataComponents#STORED_ENCHANTMENTS} (for enchanted books).
     */
    public static int enchantLevel(ItemStack st, String enchantPath) {
        if (st == null || st.isEmpty() || enchantPath == null || enchantPath.isEmpty()) return 0;
        return Math.max(
                levelIn(st.getEnchantments(), enchantPath),
                levelIn(st.get(DataComponents.STORED_ENCHANTMENTS), enchantPath)
        );
    }

    private static int levelIn(ItemEnchantments ench, String enchantPath) {
        if (ench == null || ench.isEmpty()) return 0;
        int max = 0;
        for (var entry : ench.entrySet()) {
            var key = entry.getKey().unwrapKey();
            if (key.isPresent() && key.get().identifier().getPath().equals(enchantPath)) {
                max = Math.max(max, entry.getIntValue());
            }
        }
        return max;
    }

    public String cacheKey() {
        return formatCacheKey(itemPath(costA), itemPath(costB), itemPath(result), enchantId, minEnchantLevel);
    }

    public static String formatCacheKey(String costA, String costB, String result, String enchantId, int minLevel) {
        String a = costA == null ? "" : costA;
        String b = costB == null ? "" : costB;
        String r = result == null ? "" : result;
        String e = (enchantId == null || enchantId.isEmpty()) ? "" : (enchantId + ":" + minLevel);
        return a + "|" + b + "|" + r + "|" + e;
    }

    public String describe() {
        String a = itemPath(costA);
        if (costB == null && result == null && (enchantId == null || enchantId.isEmpty())) {
            return a;
        }
        StringBuilder sb = new StringBuilder(a);
        if (costB != null) sb.append(" + ").append(itemPath(costB));
        if (result != null) sb.append(" -> ").append(itemPath(result));
        else if (enchantId != null && !enchantId.isEmpty()) sb.append(" -> *");
        if (enchantId != null && !enchantId.isEmpty()) {
            sb.append(" [").append(enchantId);
            if (minEnchantLevel > 1) sb.append(' ').append(minEnchantLevel);
            sb.append(']');
        }
        return sb.toString();
    }

    private static String itemPath(Item item) {
        return item == null ? "" : BuiltInRegistries.ITEM.getKey(item).getPath();
    }
}
