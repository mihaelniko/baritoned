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

package baritone.pathing.movement;

import baritone.api.pathing.movement.ActionCosts;
import baritone.api.utils.BetterBlockPos;
import baritone.pathing.movement.movements.*;
import baritone.utils.pathing.MutableMoveResult;
import net.minecraft.core.Direction;

/**
 * An enum of all possible movements attached to all possible directions they could be taken in
 *
 * @author leijurv
 */
public enum Moves {
    DOWNWARD(0, -1, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementDownward(context.getBaritone(), src, src.below());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementDownward.cost(context, x, y, z);
        }
    },

    PILLAR(0, +1, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementPillar(context.getBaritone(), src, src.above());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementPillar.cost(context, x, y, z);
        }
    },

    TRAVERSE_NORTH(0, 0, -1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementTraverse(context.getBaritone(), src, src.north());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementTraverse.cost(context, x, y, z, x, z - 1);
        }
    },

    TRAVERSE_SOUTH(0, 0, +1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementTraverse(context.getBaritone(), src, src.south());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementTraverse.cost(context, x, y, z, x, z + 1);
        }
    },

    TRAVERSE_EAST(+1, 0, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementTraverse(context.getBaritone(), src, src.east());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementTraverse.cost(context, x, y, z, x + 1, z);
        }
    },

    TRAVERSE_WEST(-1, 0, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementTraverse(context.getBaritone(), src, src.west());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementTraverse.cost(context, x, y, z, x - 1, z);
        }
    },

    ASCEND_NORTH(0, +1, -1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementAscend(context.getBaritone(), src, new BetterBlockPos(src.x, src.y + 1, src.z - 1));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementAscend.cost(context, x, y, z, x, z - 1);
        }
    },

    ASCEND_SOUTH(0, +1, +1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementAscend(context.getBaritone(), src, new BetterBlockPos(src.x, src.y + 1, src.z + 1));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementAscend.cost(context, x, y, z, x, z + 1);
        }
    },

    ASCEND_EAST(+1, +1, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementAscend(context.getBaritone(), src, new BetterBlockPos(src.x + 1, src.y + 1, src.z));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementAscend.cost(context, x, y, z, x + 1, z);
        }
    },

    ASCEND_WEST(-1, +1, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementAscend(context.getBaritone(), src, new BetterBlockPos(src.x - 1, src.y + 1, src.z));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementAscend.cost(context, x, y, z, x - 1, z);
        }
    },

    DESCEND_EAST(+1, -1, 0, false, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            if (res.cost >= ActionCosts.COST_INF) {
                return null;
            }
            if (res.y == src.y - 1) {
                return new MovementDescend(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
            } else {
                return new MovementFall(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
            }
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementDescend.cost(context, x, y, z, x + 1, z, result);
        }
    },

    DESCEND_WEST(-1, -1, 0, false, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            if (res.cost >= ActionCosts.COST_INF) {
                return null;
            }
            if (res.y == src.y - 1) {
                return new MovementDescend(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
            } else {
                return new MovementFall(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
            }
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementDescend.cost(context, x, y, z, x - 1, z, result);
        }
    },

    DESCEND_NORTH(0, -1, -1, false, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            if (res.cost >= ActionCosts.COST_INF) {
                return null;
            }
            if (res.y == src.y - 1) {
                return new MovementDescend(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
            } else {
                return new MovementFall(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
            }
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementDescend.cost(context, x, y, z, x, z - 1, result);
        }
    },

    DESCEND_SOUTH(0, -1, +1, false, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            if (res.cost >= ActionCosts.COST_INF) {
                return null;
            }
            if (res.y == src.y - 1) {
                return new MovementDescend(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
            } else {
                return new MovementFall(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
            }
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementDescend.cost(context, x, y, z, x, z + 1, result);
        }
    },

    DIAGONAL_NORTHEAST(+1, 0, -1, false, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            if (res.cost >= ActionCosts.COST_INF) {
                return null;
            }
            return new MovementDiagonal(context.getBaritone(), src, Direction.NORTH, Direction.EAST, res.y - src.y);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementDiagonal.cost(context, x, y, z, x + 1, z - 1, result);
        }
    },

    DIAGONAL_NORTHWEST(-1, 0, -1, false, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            if (res.cost >= ActionCosts.COST_INF) {
                return null;
            }
            return new MovementDiagonal(context.getBaritone(), src, Direction.NORTH, Direction.WEST, res.y - src.y);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementDiagonal.cost(context, x, y, z, x - 1, z - 1, result);
        }
    },

    DIAGONAL_SOUTHEAST(+1, 0, +1, false, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            if (res.cost >= ActionCosts.COST_INF) {
                return null;
            }
            return new MovementDiagonal(context.getBaritone(), src, Direction.SOUTH, Direction.EAST, res.y - src.y);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementDiagonal.cost(context, x, y, z, x + 1, z + 1, result);
        }
    },

    DIAGONAL_SOUTHWEST(-1, 0, +1, false, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            if (res.cost >= ActionCosts.COST_INF) {
                return null;
            }
            return new MovementDiagonal(context.getBaritone(), src, Direction.SOUTH, Direction.WEST, res.y - src.y);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementDiagonal.cost(context, x, y, z, x - 1, z + 1, result);
        }
    },

    PARKOUR_NORTH(0, 0, -4, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.cost(context, src, Direction.NORTH);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.cost(context, x, y, z, Direction.NORTH, result);
        }
    },

    PARKOUR_SOUTH(0, 0, +4, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.cost(context, src, Direction.SOUTH);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.cost(context, x, y, z, Direction.SOUTH, result);
        }
    },

    PARKOUR_EAST(+4, 0, 0, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.cost(context, src, Direction.EAST);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.cost(context, x, y, z, Direction.EAST, result);
        }
    },

    PARKOUR_WEST(-4, 0, 0, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.cost(context, src, Direction.WEST);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.cost(context, x, y, z, Direction.WEST, result);
        }
    },

    // --- 3D Underwater Swimming (ordinals 22..35) ---
    SWIM_UP(0, +1, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, src.above());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x, y + 1, z);
        }
    },

    SWIM_DOWN(0, -1, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, src.below());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x, y - 1, z);
        }
    },

    SWIM_NORTH(0, 0, -1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, src.north());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x, y, z - 1);
        }
    },

    SWIM_SOUTH(0, 0, +1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, src.south());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x, y, z + 1);
        }
    },

    SWIM_EAST(+1, 0, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, src.east());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x + 1, y, z);
        }
    },

    SWIM_WEST(-1, 0, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, src.west());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x - 1, y, z);
        }
    },

    SWIM_ASCEND_NORTH(0, +1, -1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, new BetterBlockPos(src.x, src.y + 1, src.z - 1));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x, y + 1, z - 1);
        }
    },

    SWIM_ASCEND_SOUTH(0, +1, +1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, new BetterBlockPos(src.x, src.y + 1, src.z + 1));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x, y + 1, z + 1);
        }
    },

    SWIM_ASCEND_EAST(+1, +1, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, new BetterBlockPos(src.x + 1, src.y + 1, src.z));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x + 1, y + 1, z);
        }
    },

    SWIM_ASCEND_WEST(-1, +1, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, new BetterBlockPos(src.x - 1, src.y + 1, src.z));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x - 1, y + 1, z);
        }
    },

    SWIM_DESCEND_NORTH(0, -1, -1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, new BetterBlockPos(src.x, src.y - 1, src.z - 1));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x, y - 1, z - 1);
        }
    },

    SWIM_DESCEND_SOUTH(0, -1, +1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, new BetterBlockPos(src.x, src.y - 1, src.z + 1));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x, y - 1, z + 1);
        }
    },

    SWIM_DESCEND_EAST(+1, -1, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, new BetterBlockPos(src.x + 1, src.y - 1, src.z));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x + 1, y - 1, z);
        }
    },

    SWIM_DESCEND_WEST(-1, -1, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementSwim(context.getBaritone(), src, new BetterBlockPos(src.x - 1, src.y - 1, src.z));
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementSwim.cost(context, x, y, z, x - 1, y - 1, z);
        }
    },

    // --- 1-Block Crawling (ordinals 36..39) ---
    CRAWL_NORTH(0, 0, -1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementCrawl(context.getBaritone(), src, src.north());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementCrawl.cost(context, x, y, z, x, z - 1);
        }
    },

    CRAWL_SOUTH(0, 0, +1) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementCrawl(context.getBaritone(), src, src.south());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementCrawl.cost(context, x, y, z, x, z + 1);
        }
    },

    CRAWL_EAST(+1, 0, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementCrawl(context.getBaritone(), src, src.east());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementCrawl.cost(context, x, y, z, x + 1, z);
        }
    },

    CRAWL_WEST(-1, 0, 0) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return new MovementCrawl(context.getBaritone(), src, src.west());
        }

        @Override
        public double cost(CalculationContext context, int x, int y, int z) {
            return MovementCrawl.cost(context, x, y, z, x - 1, z);
        }
    },

    // --- Descending Cardinal Parkour (ordinals 40..43) ---
    PARKOUR_DESCEND_NORTH(0, 0, -5, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.costDescend(context, src, Direction.NORTH);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.costDescend(context, x, y, z, 0, -1, result);
        }
    },

    PARKOUR_DESCEND_SOUTH(0, 0, +5, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.costDescend(context, src, Direction.SOUTH);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.costDescend(context, x, y, z, 0, +1, result);
        }
    },

    PARKOUR_DESCEND_EAST(+5, 0, 0, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.costDescend(context, src, Direction.EAST);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.costDescend(context, x, y, z, +1, 0, result);
        }
    },

    PARKOUR_DESCEND_WEST(-5, 0, 0, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.costDescend(context, src, Direction.WEST);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.costDescend(context, x, y, z, -1, 0, result);
        }
    },

    // --- Diagonal Parkour (ordinals 44..47) ---
    PARKOUR_DIAGONAL_NORTHEAST(+3, 0, -3, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.costDiagonal(context, src, +1, -1);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.costDiagonal(context, x, y, z, +1, -1, result);
        }
    },

    PARKOUR_DIAGONAL_NORTHWEST(-3, 0, -3, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.costDiagonal(context, src, -1, -1);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.costDiagonal(context, x, y, z, -1, -1, result);
        }
    },

    PARKOUR_DIAGONAL_SOUTHEAST(+3, 0, +3, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.costDiagonal(context, src, +1, +1);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.costDiagonal(context, x, y, z, +1, +1, result);
        }
    },

    PARKOUR_DIAGONAL_SOUTHWEST(-3, 0, +3, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            return MovementParkour.costDiagonal(context, src, -1, +1);
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementParkour.costDiagonal(context, x, y, z, -1, +1, result);
        }
    },

    WIND_CHARGE_ASCEND_NORTH(0, +2, -1, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            return res.cost >= ActionCosts.COST_INF ? null : new MovementWindCharge(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementWindCharge.costAscend(context, x, y, z, 0, -1, result);
        }
    },

    WIND_CHARGE_ASCEND_SOUTH(0, +2, +1, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            return res.cost >= ActionCosts.COST_INF ? null : new MovementWindCharge(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementWindCharge.costAscend(context, x, y, z, 0, +1, result);
        }
    },

    WIND_CHARGE_ASCEND_EAST(+1, +2, 0, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            return res.cost >= ActionCosts.COST_INF ? null : new MovementWindCharge(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementWindCharge.costAscend(context, x, y, z, +1, 0, result);
        }
    },

    WIND_CHARGE_ASCEND_WEST(-1, +2, 0, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            return res.cost >= ActionCosts.COST_INF ? null : new MovementWindCharge(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementWindCharge.costAscend(context, x, y, z, -1, 0, result);
        }
    },

    WIND_CHARGE_PARKOUR_NORTH(0, 0, -5, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            return res.cost >= ActionCosts.COST_INF ? null : new MovementWindCharge(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementWindCharge.costParkour(context, x, y, z, 0, -1, result);
        }
    },

    WIND_CHARGE_PARKOUR_SOUTH(0, 0, +5, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            return res.cost >= ActionCosts.COST_INF ? null : new MovementWindCharge(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementWindCharge.costParkour(context, x, y, z, 0, +1, result);
        }
    },

    WIND_CHARGE_PARKOUR_EAST(+5, 0, 0, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            return res.cost >= ActionCosts.COST_INF ? null : new MovementWindCharge(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementWindCharge.costParkour(context, x, y, z, +1, 0, result);
        }
    },

    WIND_CHARGE_PARKOUR_WEST(-5, 0, 0, true, true) {
        @Override
        public Movement apply0(CalculationContext context, BetterBlockPos src) {
            MutableMoveResult res = new MutableMoveResult();
            apply(context, src.x, src.y, src.z, res);
            return res.cost >= ActionCosts.COST_INF ? null : new MovementWindCharge(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
        }

        @Override
        public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
            MovementWindCharge.costParkour(context, x, y, z, -1, 0, result);
        }
    };

    public final boolean dynamicXZ;
    public final boolean dynamicY;

    public final int xOffset;
    public final int yOffset;
    public final int zOffset;

    Moves(int x, int y, int z, boolean dynamicXZ, boolean dynamicY) {
        this.xOffset = x;
        this.yOffset = y;
        this.zOffset = z;
        this.dynamicXZ = dynamicXZ;
        this.dynamicY = dynamicY;
    }

    Moves(int x, int y, int z) {
        this(x, y, z, false, false);
    }

    public abstract Movement apply0(CalculationContext context, BetterBlockPos src);

    /**
     * Direct O(1) movement instantiation from known (src, dest) without re-running movement cost discovery.
     */
    public Movement createMovement(CalculationContext context, BetterBlockPos src, BetterBlockPos dest) {
        return switch (this) {
            case DOWNWARD -> new MovementDownward(context.getBaritone(), src, dest);
            case PILLAR -> new MovementPillar(context.getBaritone(), src, dest);
            case TRAVERSE_NORTH, TRAVERSE_SOUTH, TRAVERSE_EAST, TRAVERSE_WEST ->
                    new MovementTraverse(context.getBaritone(), src, dest);
            case ASCEND_NORTH, ASCEND_SOUTH, ASCEND_EAST, ASCEND_WEST ->
                    new MovementAscend(context.getBaritone(), src, dest);
            case DESCEND_EAST, DESCEND_WEST, DESCEND_NORTH, DESCEND_SOUTH ->
                    dest.y == src.y - 1
                            ? new MovementDescend(context.getBaritone(), src, dest)
                            : new MovementFall(context.getBaritone(), src, dest);
            case DIAGONAL_NORTHEAST -> new MovementDiagonal(context.getBaritone(), src, Direction.NORTH, Direction.EAST, dest.y - src.y);
            case DIAGONAL_NORTHWEST -> new MovementDiagonal(context.getBaritone(), src, Direction.NORTH, Direction.WEST, dest.y - src.y);
            case DIAGONAL_SOUTHEAST -> new MovementDiagonal(context.getBaritone(), src, Direction.SOUTH, Direction.EAST, dest.y - src.y);
            case DIAGONAL_SOUTHWEST -> new MovementDiagonal(context.getBaritone(), src, Direction.SOUTH, Direction.WEST, dest.y - src.y);
            case PARKOUR_NORTH -> MovementParkour.create(context.getBaritone(), src, Math.abs(dest.x - src.x) + Math.abs(dest.z - src.z), Direction.NORTH, dest.y > src.y);
            case PARKOUR_SOUTH -> MovementParkour.create(context.getBaritone(), src, Math.abs(dest.x - src.x) + Math.abs(dest.z - src.z), Direction.SOUTH, dest.y > src.y);
            case PARKOUR_EAST -> MovementParkour.create(context.getBaritone(), src, Math.abs(dest.x - src.x) + Math.abs(dest.z - src.z), Direction.EAST, dest.y > src.y);
            case PARKOUR_WEST -> MovementParkour.create(context.getBaritone(), src, Math.abs(dest.x - src.x) + Math.abs(dest.z - src.z), Direction.WEST, dest.y > src.y);
            case SWIM_UP, SWIM_DOWN,
                 SWIM_NORTH, SWIM_SOUTH, SWIM_EAST, SWIM_WEST,
                 SWIM_ASCEND_NORTH, SWIM_ASCEND_SOUTH, SWIM_ASCEND_EAST, SWIM_ASCEND_WEST,
                 SWIM_DESCEND_NORTH, SWIM_DESCEND_SOUTH, SWIM_DESCEND_EAST, SWIM_DESCEND_WEST ->
                    new MovementSwim(context.getBaritone(), src, dest);
            case CRAWL_NORTH, CRAWL_SOUTH, CRAWL_EAST, CRAWL_WEST ->
                    new MovementCrawl(context.getBaritone(), src, dest);
            case PARKOUR_DESCEND_NORTH, PARKOUR_DESCEND_SOUTH, PARKOUR_DESCEND_EAST, PARKOUR_DESCEND_WEST,
                 PARKOUR_DIAGONAL_NORTHEAST, PARKOUR_DIAGONAL_NORTHWEST, PARKOUR_DIAGONAL_SOUTHEAST, PARKOUR_DIAGONAL_SOUTHWEST ->
                    MovementParkour.create(context.getBaritone(), src, dest);
            case WIND_CHARGE_ASCEND_NORTH, WIND_CHARGE_ASCEND_SOUTH, WIND_CHARGE_ASCEND_EAST, WIND_CHARGE_ASCEND_WEST,
                 WIND_CHARGE_PARKOUR_NORTH, WIND_CHARGE_PARKOUR_SOUTH, WIND_CHARGE_PARKOUR_EAST, WIND_CHARGE_PARKOUR_WEST ->
                    new MovementWindCharge(context.getBaritone(), src, dest);
        };
    }

    public void apply(CalculationContext context, int x, int y, int z, MutableMoveResult result) {
        if (dynamicXZ || dynamicY) {
            throw new UnsupportedOperationException("Movements with dynamic offset must override `apply`");
        }
        result.x = x + xOffset;
        result.y = y + yOffset;
        result.z = z + zOffset;
        result.cost = cost(context, x, y, z);
    }

    public double cost(CalculationContext context, int x, int y, int z) {
        throw new UnsupportedOperationException("Movements must override `cost` or `apply`");
    }
}
