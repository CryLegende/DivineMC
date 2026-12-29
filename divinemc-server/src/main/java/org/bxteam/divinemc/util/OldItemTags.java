package org.bxteam.divinemc.util;

import java.util.Set;
import net.minecraft.nbt.CompoundTag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Items saved by Bukkit before 1.20.5 ("==: ItemMeta" with an "internal" field) hold the tags of plugins next to the ones of
 * the game. Paper reads the game's and drops the others: the item loses what a plugin had made of it (voucher, bank note,
 * special tool...). They belong in minecraft:custom_data, where such an item gets them when the game itself updates it.
 */
@NullMarked
public final class OldItemTags {
    /**
     * Root tags of an item of the game up to 1.20.4. SkullProfile (heads saved up to 1.17) is left out on purpose: Paper no longer
     * reads it as it was written then, and what is kept here is all that remains of the skin.
     */
    private static final Set<String> GAME = Set.of(
        "display", "Enchantments", "StoredEnchantments", "HideFlags", "Damage", "Unbreakable", "CanDestroy",
        "CanPlaceOn", "CustomModelData", "RepairCost", "AttributeModifiers", "BlockEntityTag", "BlockStateTag",
        "EntityTag", "Potion", "CustomPotionEffects", "CustomPotionColor", "SkullOwner", "Fireworks", "Explosion",
        "pages", "filtered_pages", "title", "filtered_title", "author", "generation", "resolved", "map",
        "map_scale_direction", "map_to_lock", "Decorations", "LodestonePos", "LodestoneDimension",
        "LodestoneTracked", "Charged", "ChargedProjectiles", "Items", "DebugProperty", "Recipes", "Trim",
        "instrument", "BucketVariantTag", "Variant", "Age", "Health", "NoAI", "Silent", "NoGravity", "Glowing",
        "Invulnerable", "HuntingCooldown", "Effects", "effects"
    );
    /** What Paper writes itself in "internal" since 1.20.5. */
    private static final Set<String> PAPER = Set.of(
        "block-entity-tag", "block-entity-components", "bucket-entity-tag", "entity-tag"
    );

    private OldItemTags() {
    }

    public static @Nullable CompoundTag ofPlugins(final CompoundTag internal) {
        CompoundTag kept = null;
        for (final String name : internal.keySet()) {
            if (GAME.contains(name) || PAPER.contains(name)) {
                continue;
            }
            if (kept == null) {
                kept = new CompoundTag();
            }
            kept.put(name, internal.get(name));
        }
        return kept;
    }
}
