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

package baritone.process.ride;

import java.util.Locale;

/**
 * Classification of Minecraft {@code 26.3} player-steerable vehicles and mounts.
 */
public enum VehicleKind {
    /** Boats, Chest Boats, Bamboo Rafts, and Chest Rafts ({@code AbstractBoat}). */
    BOAT("boat", true, false, false, false, false, true, false),
    /** Horses, Donkeys, Mules, Skeleton Horses, and Zombie Horses ({@code AbstractHorse}, non-Camel, non-Llama). */
    HORSE("horse", false, true, false, false, false, false, false),
    /** Camels and Camel Husks ({@code Camel}): tall land mount with 1.5-block step height and horizontal dash. */
    CAMEL("camel", false, true, false, false, false, false, false),
    /** Harnessed adult Happy Ghasts ({@code HappyGhast}): 3D flying mount with a 4x4x4 bounding box. */
    HAPPY_GHAST("ghast", false, false, true, false, false, false, true),
    /** Saddled tame Nautiluses and Zombie Nautiluses ({@code AbstractNautilus}): 3D underwater mount with dash. */
    NAUTILUS("nautilus", false, false, false, true, false, false, true),
    /** Saddled Striders ({@code Strider}): Nether lava-walking mount steered with Warped Fungus on a Stick. */
    STRIDER("strider", false, false, false, false, true, false, false),
    /** Saddled Pigs ({@code Pig}): land mount steered with Carrot on a Stick. */
    PIG("pig", false, true, false, false, false, false, false),
    /** Rideable Minecarts ({@code AbstractMinecart}) running along rails. */
    MINECART("minecart", false, false, false, false, false, false, false),
    /** Non-steerable or unsupported vehicle (for example, Llamas or unknown modded rideables). */
    UNKNOWN("unknown", false, false, false, false, false, false, false);

    private final String canonicalName;
    private final boolean waterCraft;
    private final boolean landMount;
    private final boolean aerial;
    private final boolean aquatic;
    private final boolean lavaCraft;
    private final boolean tankSteering;
    private final boolean pitch3DSteering;

    VehicleKind(
            String canonicalName,
            boolean waterCraft,
            boolean landMount,
            boolean aerial,
            boolean aquatic,
            boolean lavaCraft,
            boolean tankSteering,
            boolean pitch3DSteering
    ) {
        this.canonicalName = canonicalName;
        this.waterCraft = waterCraft;
        this.landMount = landMount;
        this.aerial = aerial;
        this.aquatic = aquatic;
        this.lavaCraft = lavaCraft;
        this.tankSteering = tankSteering;
        this.pitch3DSteering = pitch3DSteering;
    }

    public String canonicalName() {
        return canonicalName;
    }

    public boolean isWaterCraft() {
        return waterCraft;
    }

    public boolean isLandMount() {
        return landMount;
    }

    public boolean isAerial() {
        return aerial;
    }

    public boolean isAquatic() {
        return aquatic;
    }

    public boolean isLavaCraft() {
        return lavaCraft;
    }

    /** {@code true} if yaw rotation is driven by A/D tank-steering inputs rather than player look yaw. */
    public boolean usesTankSteering() {
        return tankSteering;
    }

    /** {@code true} if vertical motion is steered in 3D via player look pitch ({@code HappyGhast}, {@code AbstractNautilus}). */
    public boolean uses3DPitchSteering() {
        return pitch3DSteering;
    }

    public boolean isSteerable() {
        return this != UNKNOWN;
    }

    /**
     * Parses a CLI vehicle filter token such as {@code boat}, {@code horse}, {@code camel},
     * {@code ghast}/{@code happy_ghast}, {@code nautilus}, {@code strider}, {@code pig}, or {@code minecart}.
     *
     * @return Matching {@link VehicleKind}, or {@code null} if unrecognized
     */
    public static VehicleKind parseToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String norm = token.trim().toLowerCase(Locale.ROOT).replace("minecraft:", "");
        return switch (norm) {
            case "boat", "raft", "chest_boat", "chest_raft" -> BOAT;
            case "horse", "donkey", "mule", "skeleton_horse", "zombie_horse", "equine" -> HORSE;
            case "camel", "camel_husk" -> CAMEL;
            case "ghast", "happy_ghast", "happyghast" -> HAPPY_GHAST;
            case "nautilus", "zombie_nautilus" -> NAUTILUS;
            case "strider" -> STRIDER;
            case "pig" -> PIG;
            case "minecart", "cart" -> MINECART;
            default -> null;
        };
    }
}
