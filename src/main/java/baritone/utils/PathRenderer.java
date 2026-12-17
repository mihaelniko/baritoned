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

package baritone.utils;

import baritone.Baritone;
import baritone.api.BaritoneAPI;
import baritone.api.event.events.RenderEvent;
import baritone.api.pathing.goals.*;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.interfaces.IGoalRenderPos;
import baritone.behavior.PathingBehavior;
import baritone.pathing.calc.AbstractNodeCostSearch;
import baritone.pathing.path.PathExecutor;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.renderer.blockentity.BeaconRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.awt.*;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Renders active/planned/in-progress paths, selection boxes, and goals using
 * {@link RetainedPathGeometry}, per-tick selection AABB caching, and batched {@link IRenderer} draws.
 *
 * @author Brady
 * @since 8/9/2018
 */
public final class PathRenderer implements IRenderer {

    private PathRenderer() {}

    private static final float GOAL_BEACON_INNER_RADIUS = 0.2F;
    private static final float GOAL_BEACON_GLOW_RADIUS = 0.25F;
    private static final int GOAL_BEACON_GLOW_ALPHA = 32;

    private static final RetainedPathGeometry PATH_GEOMETRY_CACHE = new RetainedPathGeometry();

    // Per-tick cache for live in-progress pathfinding snapshots (throttles 240 FPS -> 20 Hz)
    private static AbstractNodeCostSearch cachedSearchRef;
    private static long cachedSearchTick = Long.MIN_VALUE;
    private static List<BetterBlockPos> cachedBestPathPositions;
    private static List<BetterBlockPos> cachedMostRecentPositions;
    private static BetterBlockPos cachedMostRecentDest;

    // Small 4-slot per-tick cache for VoxelShape AABBs in drawManySelectionBoxes
    private static final int BOX_CACHE_SLOTS = 4;
    private static final SelectionBoxEntry[] BOX_CACHE = new SelectionBoxEntry[BOX_CACHE_SLOTS];
    private static int boxCacheHand = 0;

    private static final class SelectionBoxEntry {
        Collection<BlockPos> source;
        int size;
        long gameTime;
        AABB[] boxes;
    }

    public static double posX() {
        return renderManager.renderPosX();
    }

    public static double posY() {
        return renderManager.renderPosY();
    }

    public static double posZ() {
        return renderManager.renderPosZ();
    }

    public static void render(RenderEvent event, PathingBehavior behavior) {
        final IPlayerContext ctx = behavior.ctx;
        if (ctx.world() == null) {
            return;
        }
        if (ctx.minecraft().gui.screen() instanceof GuiClick) {
            ((GuiClick) ctx.minecraft().gui.screen()).onRender(event.getModelViewStack(), event.getProjectionMatrix());
        }

        final float partialTicks = event.getPartialTicks();
        final Goal goal = behavior.getGoal();

        final DimensionType thisPlayerDimension = ctx.world().dimensionType();
        final DimensionType currentRenderViewDimension = BaritoneAPI.getProvider().getPrimaryBaritone().getPlayerContext().world().dimensionType();

        if (thisPlayerDimension != currentRenderViewDimension) {
            // this is a path for a bot in a different dimension, don't render it
            return;
        }

        if (goal != null && settings.renderGoal.value) {
            drawGoal(event.getModelViewStack(), ctx, goal, partialTicks, settings.colorGoalBox.value);
        }

        if (!settings.renderPath.value) {
            return;
        }

        PathExecutor current = behavior.getCurrent();
        PathExecutor next = behavior.getNext();
        if (current != null && settings.renderSelectionBoxes.value) {
            drawManySelectionBoxes(event.getModelViewStack(), ctx.player(), current.toBreak(), settings.colorBlocksToBreak.value);
            drawManySelectionBoxes(event.getModelViewStack(), ctx.player(), current.toPlace(), settings.colorBlocksToPlace.value);
            drawManySelectionBoxes(event.getModelViewStack(), ctx.player(), current.toWalkInto(), settings.colorBlocksToWalkInto.value);
        }

        // Render the current path, if there is one
        if (current != null && current.getPath() != null) {
            int renderBegin = Math.max(current.getPosition() - 3, 0);
            drawPath(event.getModelViewStack(), current.getPath().positions(), renderBegin, settings.colorCurrentPath.value, settings.fadePath.value, 10, 20);
        }

        if (next != null && next.getPath() != null) {
            drawPath(event.getModelViewStack(), next.getPath().positions(), 0, settings.colorNextPath.value, settings.fadePath.value, 10, 20);
        }

        // If there is a path calculation currently running, render throttled (20 Hz) snapshots
        Optional<AbstractNodeCostSearch> inProgressOpt = behavior.getInProgress();
        if (inProgressOpt.isPresent()) {
            AbstractNodeCostSearch currentlyRunning = inProgressOpt.get();
            long gameTime = ctx.world().getGameTime();
            if (currentlyRunning != cachedSearchRef || gameTime != cachedSearchTick) {
                cachedSearchRef = currentlyRunning;
                cachedSearchTick = gameTime;
                cachedBestPathPositions = currentlyRunning.bestPathSoFar().map(p -> p.positions()).orElse(null);
                var mrOpt = currentlyRunning.pathToMostRecentNodeConsidered();
                if (mrOpt.isPresent()) {
                    cachedMostRecentPositions = mrOpt.get().positions();
                    cachedMostRecentDest = mrOpt.get().getDest();
                } else {
                    cachedMostRecentPositions = null;
                    cachedMostRecentDest = null;
                }
            }
            if (cachedBestPathPositions != null) {
                drawPath(event.getModelViewStack(), cachedBestPathPositions, 0, settings.colorBestPathSoFar.value, settings.fadePath.value, 10, 20);
            }
            if (cachedMostRecentPositions != null && cachedMostRecentDest != null) {
                drawPath(event.getModelViewStack(), cachedMostRecentPositions, 0, settings.colorMostRecentConsidered.value, settings.fadePath.value, 10, 20);
                drawManySelectionBoxes(event.getModelViewStack(), ctx.player(), Collections.singletonList(cachedMostRecentDest), settings.colorMostRecentConsidered.value);
            }
        } else if (cachedSearchRef != null) {
            cachedSearchRef = null;
            cachedBestPathPositions = null;
            cachedMostRecentPositions = null;
            cachedMostRecentDest = null;
        }
    }

    public static void drawPath(PoseStack stack, List<BetterBlockPos> positions, int startIndex, Color color, boolean fadeOut, int fadeStart0, int fadeEnd0) {
        drawPath(stack, positions, startIndex, color, fadeOut, fadeStart0, fadeEnd0, 0.5D);
    }

    public static void drawPath(PoseStack stack, List<BetterBlockPos> positions, int startIndex, Color color, boolean fadeOut, int fadeStart0, int fadeEnd0, double offset) {
        RetainedPathGeometry.Mesh mesh = PATH_GEOMETRY_CACHE.getOrBuild(
                positions, startIndex, offset,
                settings.renderPathAsLine.value, fadeOut, fadeStart0, fadeEnd0
        );
        if (mesh.segmentCount == 0) {
            return;
        }

        boolean ignoreDepth = settings.renderPathIgnoreDepth.value;
        BufferBuilder bufferBuilder = IRenderer.startLines(color, 0.4F, ignoreDepth);

        double vpX = posX();
        double vpY = posY();
        double vpZ = posZ();
        float lineWidth = settings.pathRenderLineWidthPixels.value;

        int n = mesh.segmentCount;
        double[] x1 = mesh.x1;
        double[] y1 = mesh.y1;
        double[] z1 = mesh.z1;
        double[] x2 = mesh.x2;
        double[] y2 = mesh.y2;
        double[] z2 = mesh.z2;
        float[] nx = mesh.nx;
        float[] ny = mesh.ny;
        float[] nz = mesh.nz;
        float[] alphas = mesh.alpha;

        float lastAlpha = 0.4F;
        for (int i = 0; i < n; i++) {
            if (alphas != null) {
                float a = alphas[i];
                if (a != lastAlpha) {
                    IRenderer.glColor(color, a);
                    lastAlpha = a;
                }
            }
            IRenderer.emitLine(
                    bufferBuilder, stack,
                    (float) (x1[i] - vpX), (float) (y1[i] - vpY), (float) (z1[i] - vpZ),
                    (float) (x2[i] - vpX), (float) (y2[i] - vpY), (float) (z2[i] - vpZ),
                    nx[i], ny[i], nz[i],
                    lineWidth
            );
        }

        IRenderer.endLines(bufferBuilder, ignoreDepth);
    }

    public static void drawManySelectionBoxes(PoseStack stack, Entity player, Collection<BlockPos> positions, Color color) {
        if (positions.isEmpty()) {
            return;
        }
        boolean ignoreDepth = settings.renderSelectionBoxesIgnoreDepth.value;
        BufferBuilder bufferBuilder = IRenderer.startLines(color, 0.4F, ignoreDepth);
        float lineWidth = settings.pathRenderLineWidthPixels.value;

        long gameTime = player != null && player.level() != null ? player.level().getGameTime() : Long.MIN_VALUE;
        AABB[] boxes = getOrBuildSelectionBoxes(player, positions, gameTime);
        for (AABB box : boxes) {
            IRenderer.emitAABB(bufferBuilder, stack, box, .002D, lineWidth);
        }

        IRenderer.endLines(bufferBuilder, ignoreDepth);
    }

    private static AABB[] getOrBuildSelectionBoxes(Entity player, Collection<BlockPos> positions, long gameTime) {
        int size = positions.size();
        if (gameTime != Long.MIN_VALUE && size > 1) {
            for (int i = 0; i < BOX_CACHE_SLOTS; i++) {
                SelectionBoxEntry e = BOX_CACHE[i];
                if (e != null && e.source == positions && e.size == size && e.gameTime == gameTime) {
                    return e.boxes;
                }
            }
        }

        Baritone primary = (Baritone) BaritoneAPI.getProvider().getPrimaryBaritone();
        BlockStateInterface bsi = primary.bsi != null ? primary.bsi : new BlockStateInterface(primary.getPlayerContext());

        AABB[] boxes = new AABB[size];
        int idx = 0;
        for (BlockPos pos : positions) {
            BlockState state = bsi.get0(pos);
            VoxelShape shape = state.getShape(player.level(), pos);
            AABB toDraw = shape.isEmpty() ? Shapes.block().bounds() : shape.bounds();
            boxes[idx++] = toDraw.move(pos);
        }

        if (gameTime != Long.MIN_VALUE && size > 1) {
            SelectionBoxEntry slot = BOX_CACHE[boxCacheHand];
            if (slot == null) {
                slot = new SelectionBoxEntry();
                BOX_CACHE[boxCacheHand] = slot;
            }
            slot.source = positions;
            slot.size = size;
            slot.gameTime = gameTime;
            slot.boxes = boxes;
            boxCacheHand = (boxCacheHand + 1) & (BOX_CACHE_SLOTS - 1);
        }
        return boxes;
    }

    public static void drawGoal(PoseStack stack, IPlayerContext ctx, Goal goal, float partialTicks, Color color) {
        drawGoal(null, stack, ctx, goal, partialTicks, color, true);
    }

    private static void drawGoal(@Nullable BufferBuilder bufferBuilder, PoseStack stack, IPlayerContext ctx, Goal goal, float partialTicks, Color color, boolean setupRender) {
        if (!setupRender && bufferBuilder == null) {
            throw new RuntimeException("BufferBuilder must not be null if setupRender is false");
        }
        double renderPosX = posX();
        double renderPosY = posY();
        double renderPosZ = posZ();
        double minX, maxX;
        double minZ, maxZ;
        double minY, maxY;
        double y, y1, y2;
        if (!settings.renderGoalAnimated.value) {
            // y = 1 causes rendering issues when the player is at the same y as the top of a block for some reason
            y = 0.999F;
        } else {
            y = Mth.cos((float) (((float) ((System.nanoTime() / 100000L) % 20000L)) / 20000F * Math.PI * 2));
        }
        if (goal instanceof IGoalRenderPos) {
            BlockPos goalPos = ((IGoalRenderPos) goal).getGoalPos();
            minX = goalPos.getX() + 0.002 - renderPosX;
            maxX = goalPos.getX() + 1 - 0.002 - renderPosX;
            minZ = goalPos.getZ() + 0.002 - renderPosZ;
            maxZ = goalPos.getZ() + 1 - 0.002 - renderPosZ;
            if (goal instanceof GoalGetToBlock || goal instanceof GoalTwoBlocks) {
                y /= 2;
            }
            y1 = 1 + y + goalPos.getY() - renderPosY;
            y2 = 1 - y + goalPos.getY() - renderPosY;
            minY = goalPos.getY() - renderPosY;
            maxY = minY + 2;
            if (goal instanceof GoalGetToBlock || goal instanceof GoalTwoBlocks) {
                y1 -= 0.5;
                y2 -= 0.5;
                maxY--;
            }
            drawDankLitGoalBox(bufferBuilder, stack, color, minX, maxX, minZ, maxZ, minY, maxY, y1, y2, setupRender);
        } else if (goal instanceof GoalXZ) {
            GoalXZ goalPos = (GoalXZ) goal;
            minY = ctx.world().getMinY();
            maxY = ctx.world().getMaxY();

            minX = goalPos.getX() + 0.002 - renderPosX;
            maxX = goalPos.getX() + 1 - 0.002 - renderPosX;
            minZ = goalPos.getZ() + 0.002 - renderPosZ;
            maxZ = goalPos.getZ() + 1 - 0.002 - renderPosZ;

            y1 = 0;
            y2 = 0;
            minY -= renderPosY;
            maxY -= renderPosY;
            drawDankLitGoalBox(bufferBuilder, stack, color, minX, maxX, minZ, maxZ, minY, maxY, y1, y2, setupRender);
            drawGoalXZBeacon(stack, ctx, (GoalXZ) goal, minY, maxY, partialTicks, color);
        } else if (goal instanceof GoalComposite) {
            Goal[] subGoals = ((GoalComposite) goal).goals();
            double maxDistSq = Double.POSITIVE_INFINITY;
            if (ctx.minecraft() != null && ctx.minecraft().options != null) {
                double maxDist = (ctx.minecraft().options.renderDistance().get() + 2) * 16.0;
                maxDistSq = maxDist * maxDist;
            }

            // Batch all visible IGoalRenderPos sub-goals into a single draw even in mixed GoalComposites
            BufferBuilder batchBuf = null;
            boolean ignoreDepth = settings.renderGoalIgnoreDepth.value;
            for (Goal g : subGoals) {
                if (g instanceof IGoalRenderPos) {
                    BlockPos gp = ((IGoalRenderPos) g).getGoalPos();
                    double dx = gp.getX() + 0.5 - renderPosX;
                    double dz = gp.getZ() + 0.5 - renderPosZ;
                    if (dx * dx + dz * dz > maxDistSq) {
                        continue;
                    }
                    if (batchBuf == null) {
                        batchBuf = setupRender ? IRenderer.startLines(color, 0.4F, ignoreDepth) : bufferBuilder;
                    }
                    drawGoal(batchBuf, stack, ctx, g, partialTicks, color, false);
                }
            }
            if (batchBuf != null && setupRender) {
                IRenderer.endLines(batchBuf, ignoreDepth);
            }
            for (Goal g : subGoals) {
                if (!(g instanceof IGoalRenderPos)) {
                    drawGoal(bufferBuilder, stack, ctx, g, partialTicks, color, setupRender);
                }
            }
        } else if (goal instanceof GoalInverted) {
            drawGoal(stack, ctx, ((GoalInverted) goal).origin, partialTicks, settings.colorInvertedGoalBox.value);
        } else if (goal instanceof GoalYLevel) {
            GoalYLevel goalpos = (GoalYLevel) goal;
            minX = ctx.player().position().x - settings.yLevelBoxSize.value - renderPosX;
            minZ = ctx.player().position().z - settings.yLevelBoxSize.value - renderPosZ;
            maxX = ctx.player().position().x + settings.yLevelBoxSize.value - renderPosX;
            maxZ = ctx.player().position().z + settings.yLevelBoxSize.value - renderPosZ;
            minY = ((GoalYLevel) goal).level - renderPosY;
            maxY = minY + 2;
            y1 = 1 + y + goalpos.level - renderPosY;
            y2 = 1 - y + goalpos.level - renderPosY;
            drawDankLitGoalBox(bufferBuilder, stack, color, minX, maxX, minZ, maxZ, minY, maxY, y1, y2, setupRender);
        }
    }

    private static void drawDankLitGoalBox(BufferBuilder bufferBuilder, PoseStack stack, Color colorIn, double minX, double maxX, double minZ, double maxZ, double minY, double maxY, double y1, double y2, boolean setupRender) {
        boolean ignoreDepth = settings.renderGoalIgnoreDepth.value;
        if (setupRender) {
            bufferBuilder = IRenderer.startLines(colorIn, 0.4F, ignoreDepth);
        }

        float lineWidth = settings.goalRenderLineWidthPixels.value;
        renderHorizontalQuad(bufferBuilder, stack, minX, maxX, minZ, maxZ, y1, lineWidth);
        renderHorizontalQuad(bufferBuilder, stack, minX, maxX, minZ, maxZ, y2, lineWidth);

        for (double y = minY; y < maxY; y += 16) {
            double max = Math.min(maxY, y + 16);
            IRenderer.emitLine(bufferBuilder, stack, minX, y, minZ, minX, max, minZ, 0.0, 1.0, 0.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, maxX, y, minZ, maxX, max, minZ, 0.0, 1.0, 0.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, maxX, y, maxZ, maxX, max, maxZ, 0.0, 1.0, 0.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, minX, y, maxZ, minX, max, maxZ, 0.0, 1.0, 0.0, lineWidth);
        }

        if (setupRender) {
            IRenderer.endLines(bufferBuilder, ignoreDepth);
        }
    }

    private static void renderHorizontalQuad(BufferBuilder bufferBuilder, PoseStack stack, double minX, double maxX, double minZ, double maxZ, double y, float lineWidth) {
        if (y != 0) {
            IRenderer.emitLine(bufferBuilder, stack, minX, y, minZ, maxX, y, minZ, 1.0, 0.0, 0.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, maxX, y, minZ, maxX, y, maxZ, 0.0, 0.0, 1.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, maxX, y, maxZ, minX, y, maxZ, -1.0, 0.0, 0.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, minX, y, maxZ, minX, y, minZ, 0.0, 0.0, -1.0, lineWidth);
        }
    }

    private static void drawGoalXZBeacon(PoseStack stack, IPlayerContext ctx, GoalXZ goal, double minY, double maxY, float partialTicks, Color color) {
        float time = settings.renderGoalAnimated.value ? (float) ctx.world().getGameTime() + partialTicks : 0.0F;
        int glowColor = (color.getRGB() & 0x00FFFFFF) | GOAL_BEACON_GLOW_ALPHA << 24;
        double height = maxY - minY;

        stack.pushPose();
        // minY already has renderPosY subtracted in drawGoal()
        stack.translate(goal.getX() - posX(), minY, goal.getZ() - posZ());
        renderGoalXZBeaconLayer(stack, height, time, color.getRGB(), GOAL_BEACON_INNER_RADIUS, false);
        renderGoalXZBeaconLayer(stack, height, time, glowColor, GOAL_BEACON_GLOW_RADIUS, true);
        stack.popPose();
    }

    private static void renderGoalXZBeaconLayer(PoseStack stack, double height, float time, int color, float radius, boolean translucent) {
        BufferBuilder bufferBuilder = IRenderer.startBlockQuads();
        float scroll = Mth.frac(-time * 0.2F - Mth.floor(-time * 0.1F));

        stack.pushPose();
        stack.translate(0.5D, 0.0D, 0.5D);
        if (!translucent) {
            stack.pushPose();
            stack.rotateDegrees(Axis.YP, time * 2.25F - 45.0F);
        }

        float v0 = -1.0F + scroll;
        float v1 = (float) (translucent ? height + v0 : height * (0.5F / radius) + v0);
        PoseStack.Pose pose = stack.last();
        if (translucent) {
            emitBeaconShell(bufferBuilder, pose, color, 0.0F, (float) height, -radius, -radius, radius, -radius, -radius, radius, radius, radius, v0, v1);
        } else {
            emitBeaconShell(bufferBuilder, pose, color, 0.0F, (float) height, 0.0F, radius, radius, 0.0F, -radius, 0.0F, 0.0F, -radius, v0, v1);
        }

        if (!translucent) {
            stack.popPose();
        }
        stack.popPose();

        IRenderer.endBuffer(bufferBuilder, IRenderer.beaconBeam(BeaconRenderer.BEAM_LOCATION, translucent, settings.renderGoalIgnoreDepth.value));
    }

    private static void emitBeaconShell(BufferBuilder bufferBuilder, PoseStack.Pose pose, int color, float minY, float maxY,
                                        float x1, float z1, float x2, float z2, float x3, float z3, float x4, float z4,
                                        float v0, float v1) {
        emitBeaconFace(bufferBuilder, pose, color, minY, maxY, x1, z1, x2, z2, 0.0F, 1.0F, v0, v1);
        emitBeaconFace(bufferBuilder, pose, color, minY, maxY, x4, z4, x3, z3, 0.0F, 1.0F, v0, v1);
        emitBeaconFace(bufferBuilder, pose, color, minY, maxY, x2, z2, x4, z4, 0.0F, 1.0F, v0, v1);
        emitBeaconFace(bufferBuilder, pose, color, minY, maxY, x3, z3, x1, z1, 0.0F, 1.0F, v0, v1);
    }

    private static void emitBeaconFace(BufferBuilder bufferBuilder, PoseStack.Pose pose, int color, float minY, float maxY,
                                       float x1, float z1, float x2, float z2, float u0, float u1, float v0, float v1) {
        float nx = z2 - z1;
        float nz = x1 - x2;
        float length = Mth.sqrt(nx * nx + nz * nz);
        if (length != 0.0F) {
            nx /= length;
            nz /= length;
        }

        IRenderer.emitTexturedVertex(bufferBuilder, pose, x1, maxY, z1, color, u1, v0, nx, 0.0F, nz);
        IRenderer.emitTexturedVertex(bufferBuilder, pose, x1, minY, z1, color, u1, v1, nx, 0.0F, nz);
        IRenderer.emitTexturedVertex(bufferBuilder, pose, x2, minY, z2, color, u0, v1, nx, 0.0F, nz);
        IRenderer.emitTexturedVertex(bufferBuilder, pose, x2, maxY, z2, color, u0, v0, nx, 0.0F, nz);
    }
}
