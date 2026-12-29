package org.bxteam.divinemc.util;

import java.io.ByteArrayOutputStream;
import java.util.Base64;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.craftbukkit.inventory.SerializableMeta;
import org.bukkit.inventory.ItemStack;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** SkyHand: an item saved by Bukkit before 1.20.5 keeps what plugins had written on it, and only that. */
@VanillaFeature
class OldItemTagsTest {
    static {
        ConfigurationSerialization.registerClass(SerializableMeta.class); // as CraftServer does
    }

    private static ItemStack read(final CompoundTag internal, final String more) throws Exception {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        NbtIo.writeCompressed(internal, out);
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.loadFromString("""
            item:
              ==: org.bukkit.inventory.ItemStack
              v: 3578
              type: PAPER
              meta:
                ==: ItemMeta
                meta-type: UNSPECIFIC
                display-name: '{"text":"Bon"}'
                internal: %s
            %s""".formatted(Base64.getEncoder().encodeToString(out.toByteArray()), more));
        return yaml.getItemStack("item");
    }

    @Test
    void keepsPluginTags() throws Exception {
        final CompoundTag internal = new CompoundTag();
        final CompoundTag amount = new CompoundTag();
        amount.putDouble("amount", 2500.0);
        internal.put("bCashNote", amount);
        internal.putString("voucher", "fly-1h");
        internal.putInt("Damage", 3); // the game's
        final CompoundTag custom = CraftItemStack.asNMSCopy(read(internal, "")).get(DataComponents.CUSTOM_DATA).copyTag();
        assertEquals("fly-1h", custom.getStringOr("voucher", ""));
        assertEquals(2500.0, custom.getCompoundOrEmpty("bCashNote").getDoubleOr("amount", 0.0));
        assertFalse(custom.contains("Damage"));
    }

    /** Heads saved up to 1.17 hold their skin there, in a form Paper no longer reads: it must not be thrown away. */
    @Test
    void keepsTheSkinOfVeryOldHeads() {
        final CompoundTag profile = new CompoundTag();
        profile.putString("Name", "Notch");
        final CompoundTag internal = new CompoundTag();
        internal.put("SkullProfile", profile);
        internal.putInt("Damage", 3);
        final CompoundTag kept = OldItemTags.ofPlugins(internal);
        assertEquals("Notch", kept.getCompoundOrEmpty("SkullProfile").getStringOr("Name", ""));
        assertEquals(1, kept.size());
    }

    @Test
    void addsNothingToTheOthers() throws Exception {
        final CompoundTag internal = new CompoundTag();
        internal.putInt("Damage", 3);
        assertNull(CraftItemStack.asNMSCopy(read(internal, "")).get(DataComponents.CUSTOM_DATA));
        assertNull(OldItemTags.ofPlugins(new CompoundTag()));
    }
}
