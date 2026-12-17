/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.utils.pathing;

import baritone.Baritone;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.cubemob.MagmaCube;
import net.minecraft.world.entity.monster.cubemob.Slime;
import net.minecraft.world.entity.monster.spider.CaveSpider;
import net.minecraft.world.entity.monster.spider.Spider;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class Avoidance {

    final int centerX;
    final int centerY;
    final int centerZ;
    private final double coefficient;
    final int radius;
    private final long radiusSq;

    public Avoidance(BlockPos center, double coefficient, int radius) {
        this(center.getX(), center.getY(), center.getZ(), coefficient, radius);
    }

    public Avoidance(int centerX, int centerY, int centerZ, double coefficient, int radius) {
        this.centerX = centerX;
        this.centerY = centerY;
        this.centerZ = centerZ;
        this.coefficient = coefficient;
        this.radius = radius;
        this.radiusSq = radius < 0 ? -1L : (long) radius * (long) radius;
    }

    public double coefficient(int x, int y, int z) {
        if (radius < 0) {
            return 1.0D;
        }
        long xDiff = (long) x - centerX;
        long yDiff = (long) y - centerY;
        long zDiff = (long) z - centerZ;
        return xDiff * xDiff + yDiff * yDiff + zDiff * zDiff <= radiusSq ? coefficient : 1.0D;
    }

    /**
     * Inner blast-zone avoidance multiplier for Creepers so retreat / pathing A* never routes
     * straight through an exploding Creeper's hitbox to reach an open cave behind it.
     */
    public static double creeperAvoidanceCoefficient(boolean swelling, double baseCoeff) {
        return swelling ? Math.max(baseCoeff, 120.0D) : Math.max(baseCoeff, 12.0D);
    }

    public static List<Avoidance> create(IPlayerContext ctx) {
        if (!Baritone.settings().avoidance.value) {
            return Collections.emptyList();
        }
        List<Avoidance> res = new ArrayList<>();
        double mobSpawnerCoeff = Baritone.settings().mobSpawnerAvoidanceCoefficient.value;
        double mobCoeff = Baritone.settings().mobAvoidanceCoefficient.value;
        if (mobSpawnerCoeff != 1.0D) {
            ctx.worldData().getCachedWorld().getLocationsOf("spawner", 1, ctx.playerFeet().x, ctx.playerFeet().z, 2)
                    .forEach(mobspawner -> res.add(new Avoidance(mobspawner, mobSpawnerCoeff, Baritone.settings().mobSpawnerAvoidanceRadius.value)));
        }
        if (mobCoeff != 1.0D) {
            ctx.entitiesStream()
                    .filter(entity -> entity instanceof Enemy)
                    .filter(entity -> !(entity instanceof Slime s && !(entity instanceof MagmaCube) && s.isTiny()))
                    .filter(entity -> (!(entity instanceof Spider) || entity instanceof CaveSpider) || entity.getLightLevelDependentMagicValue() < 0.5)
                    .filter(entity -> !(entity instanceof ZombifiedPiglin) || ((ZombifiedPiglin) entity).getLastHurtByMob() != null)
                    .filter(entity -> !(entity instanceof Enderman) || ((Enderman) entity).isCreepy())
                    .forEach(entity -> {
                        res.add(new Avoidance(entity.blockPosition(), mobCoeff, Baritone.settings().mobAvoidanceRadius.value));
                        if (entity instanceof Creeper creeper) {
                            boolean swelling = creeper.getSwellDir() > 0 || creeper.getSwelling(0.0f) > 0.10f;
                            BlockPos cp = creeper.blockPosition();
                            if (swelling) {
                                // Concentric radial gradient: r<=2 (120x * 18x * 3.5x = 7560x),
                                // 2<r<=4 (63x), 4<r<=6 (3.5x). Guarantees stepping CLOSER to a
                                // swelling Creeper is always vastly more expensive than stepping away
                                // or digging out of a dead-end alcove!
                                res.add(new Avoidance(cp, creeperAvoidanceCoefficient(true, mobCoeff), 2));
                                res.add(new Avoidance(cp, Math.max(mobCoeff, 18.0D), 4));
                                res.add(new Avoidance(cp, Math.max(mobCoeff, 3.5D), 6));
                            } else {
                                res.add(new Avoidance(cp, creeperAvoidanceCoefficient(false, mobCoeff), 2));
                                res.add(new Avoidance(cp, Math.max(mobCoeff, 3.0D), 4));
                            }
                        }
                    });
        }
        return res;
    }

    public void applySpherical(Long2DoubleOpenHashMap map) {
        for (int x = -radius; x <= radius; x++) {
            for (int y = -radius; y <= radius; y++) {
                for (int z = -radius; z <= radius; z++) {
                    if (x * x + y * y + z * z <= radius * radius) {
                        long hash = BetterBlockPos.longHash(centerX + x, centerY + y, centerZ + z);
                        map.put(hash, map.get(hash) * coefficient);
                    }
                }
            }
        }
    }
}
