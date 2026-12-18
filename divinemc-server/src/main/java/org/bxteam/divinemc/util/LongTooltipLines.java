package org.bxteam.divinemc.util;

import it.unimi.dsi.fastutil.objects.ReferenceSortedSets;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.Removed;
import net.minecraft.world.item.component.TooltipDisplay;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.NullMarked;

/**
 * SkyHand: 26.4 clients wrap every tooltip line wider than 170 pixels unless the item's
 * {@code tooltip_display} says {@code split_lines: false}. Items with a name or a lore get it on their way
 * to the client only, and lose it again on their way back (creative inventory, hashed slots).
 */
@NullMarked
public final class LongTooltipLines {
    private static final TooltipDisplay UNSPLIT = new TooltipDisplay(false, false, ReferenceSortedSets.emptySet());
    private static final ThreadLocal<int[]> NETWORK_ENCODE = ThreadLocal.withInitial(() -> new int[1]);

    private LongTooltipLines() {
    }

    public static DataComponentPatch toClient(final DataComponentPatch patch) {
        if (!DivineConfig.MiscCategory.keepLongTooltipLines || patch.isEmpty() || !hasText(patch)) {
            return patch;
        }
        final Object display = patch.map.get(DataComponents.TOOLTIP_DISPLAY);
        if (display == null) {
            return with(patch, UNSPLIT);
        }
        if (display instanceof TooltipDisplay tooltipDisplay && tooltipDisplay.splitLines()) {
            return with(patch, new TooltipDisplay(false, tooltipDisplay.hideTooltip(), tooltipDisplay.hiddenComponents()));
        }
        return patch;
    }

    public static DataComponentPatch fromClient(final DataComponentPatch patch) {
        if (!DivineConfig.MiscCategory.keepLongTooltipLines || patch.isEmpty() || !hasText(patch)
            || !(patch.map.get(DataComponents.TOOLTIP_DISPLAY) instanceof TooltipDisplay tooltipDisplay) || tooltipDisplay.splitLines()) {
            return patch;
        }
        final DataComponentPatch.Builder builder = DataComponentPatch.builder();
        builder.copy(patch);
        final TooltipDisplay restored = new TooltipDisplay(true, tooltipDisplay.hideTooltip(), tooltipDisplay.hiddenComponents());
        if (restored.equals(TooltipDisplay.DEFAULT)) {
            builder.clear(DataComponents.TOOLTIP_DISPLAY);
        } else {
            builder.set(DataComponents.TOOLTIP_DISPLAY, restored);
        }
        return builder.build();
    }

    // Text components and dialogs are encoded with the NBT codecs, which also save items to disk.
    public static void beginNetworkEncode() {
        NETWORK_ENCODE.get()[0]++;
    }

    public static void endNetworkEncode() {
        NETWORK_ENCODE.get()[0]--;
    }

    public static DataComponentPatch toClientIfNetworkEncode(final DataComponentPatch patch) {
        if (!DivineConfig.MiscCategory.keepLongTooltipLines || patch.isEmpty() || NETWORK_ENCODE.get()[0] <= 0) {
            return patch;
        }
        return toClient(patch);
    }

    private static boolean hasText(final DataComponentPatch patch) {
        return isSet(patch, DataComponents.CUSTOM_NAME) || isSet(patch, DataComponents.ITEM_NAME) || isSet(patch, DataComponents.LORE);
    }

    private static boolean isSet(final DataComponentPatch patch, final DataComponentType<?> type) {
        final Object value = patch.map.get(type);
        return value != null && Removed.isNotRemoved(value);
    }

    private static DataComponentPatch with(final DataComponentPatch patch, final TooltipDisplay display) {
        final DataComponentPatch.Builder builder = DataComponentPatch.builder();
        builder.copy(patch);
        builder.set(DataComponents.TOOLTIP_DISPLAY, display);
        return builder.build();
    }
}
