package org.bxteam.divinemc.chunk;

import net.minecraft.world.level.biome.Climate;
import org.bukkit.generator.BiomeParameterPoint;

/**
 * Climate of a biome lookup made by a plugin generator, sampled on first use.
 * <p>
 * Paper samples the six climate noises for every biome lookup (1 536 per chunk) before calling the plugin's
 * BiomeProvider, even when the provider never reads them (a void world that always answers the same biome). That
 * sampling was 89 % of the time to generate an empty chunk in a world stored as a normal overworld. Same values,
 * computed only when asked.
 */
public final class LazyBiomeParameterPoint implements BiomeParameterPoint {
    private final Climate.Sampler sampler;
    private final int quartX;
    private final int quartY;
    private final int quartZ;
    private Climate.TargetPoint point;

    public LazyBiomeParameterPoint(final Climate.Sampler sampler, final int quartX, final int quartY, final int quartZ) {
        this.sampler = sampler;
        this.quartX = quartX;
        this.quartY = quartY;
        this.quartZ = quartZ;
    }

    private Climate.TargetPoint point() {
        Climate.TargetPoint p = this.point;
        if (p == null) {
            p = this.point = this.sampler.sample(this.quartX, this.quartY, this.quartZ);
        }
        return p;
    }

    @Override
    public double getTemperature() {
        return Climate.unquantizeCoord(this.point().temperature());
    }

    @Override
    public double getHumidity() {
        return Climate.unquantizeCoord(this.point().humidity());
    }

    @Override
    public double getContinentalness() {
        return Climate.unquantizeCoord(this.point().continentalness());
    }

    @Override
    public double getErosion() {
        return Climate.unquantizeCoord(this.point().erosion());
    }

    @Override
    public double getDepth() {
        return Climate.unquantizeCoord(this.point().depth());
    }

    @Override
    public double getWeirdness() {
        return Climate.unquantizeCoord(this.point().weirdness());
    }
}
