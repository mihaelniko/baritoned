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

package baritone.process.craft;

/**
 * Supported recipe execution categories across inventory crafting, workstations, and furnaces.
 */
public enum RecipeKind {
    CRAFT_2X2,
    CRAFT_3X3,
    STONECUT,
    SMELT,
    BLAST,
    SMOKE;

    public boolean isCrafting() {
        return this == CRAFT_2X2 || this == CRAFT_3X3;
    }

    public boolean isSmelting() {
        return this == SMELT || this == BLAST || this == SMOKE;
    }

    public WorkstationKind requiredWorkstation() {
        switch (this) {
            case CRAFT_3X3:
                return WorkstationKind.CRAFTING_TABLE;
            case STONECUT:
                return WorkstationKind.STONECUTTER;
            case SMELT:
                return WorkstationKind.FURNACE;
            case BLAST:
                return WorkstationKind.BLAST_FURNACE;
            case SMOKE:
                return WorkstationKind.SMOKER;
            case CRAFT_2X2:
            default:
                return null;
        }
    }
}
