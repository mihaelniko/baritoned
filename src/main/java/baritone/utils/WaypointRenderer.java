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
import baritone.api.Settings;
import baritone.api.cache.IWaypoint;
import baritone.api.cache.IWorldData;
import baritone.api.event.events.RenderEvent;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.AABB;

import java.awt.*;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Single-pass batched 3D waypoint marker renderer that shares {@link RenderBatcher}'s frame-level
 * line draw bucket (zero extra GPU uploads or {@code RenderPass}es).
 */
public final class WaypointRenderer {

    private static final double SPIRE_HEIGHT = 12.0;
    private static final double DIAMOND_RADIUS = 0.35;

    private WaypointRenderer() {
    }

    public static Color colorForTag(IWaypoint.Tag tag) {
        Settings settings = BaritoneAPI.getSettings();
        if (tag == null) {
            return settings.colorWaypointUser.value;
        }
        switch (tag) {
            case HOME:
                return settings.colorWaypointHome.value;
            case DEATH:
                return settings.colorWaypointDeath.value;
            case BED:
                return settings.colorWaypointBed.value;
            case USER:
            default:
                return settings.colorWaypointUser.value;
        }
    }

    /**
     * Pure distance culling filter for headless unit testing and rendering.
     */
    public static List<IWaypoint> filterVisible(
            Collection<IWaypoint> waypoints,
            double originX,
            double originY,
            double originZ,
            int maxDistance
    ) {
        if (waypoints == null || waypoints.isEmpty()) {
            return List.of();
        }
        double maxDistSq = maxDistance > 0 ? (double) maxDistance * maxDistance : Double.POSITIVE_INFINITY;
        List<IWaypoint> visible = new ArrayList<>(waypoints.size());
        for (IWaypoint wp : waypoints) {
            BetterBlockPos loc = wp.getLocation();
            double dx = (loc.x + 0.5) - originX;
            double dy = (loc.y + 0.5) - originY;
            double dz = (loc.z + 0.5) - originZ;
            if (dx * dx + dy * dy + dz * dz <= maxDistSq) {
                visible.add(wp);
            }
        }
        return visible;
    }

    public static void render(RenderEvent event, Baritone baritone) {
        Settings settings = BaritoneAPI.getSettings();
        if (!settings.renderWaypoints.value) {
            return;
        }
        IPlayerContext ctx = baritone.getPlayerContext();
        if (ctx.world() == null || ctx.player() == null) {
            return;
        }
        IWorldData worldData = baritone.getWorldProvider().getCurrentWorld();
        if (worldData == null || worldData.getWaypoints() == null) {
            return;
        }
        Collection<IWaypoint> allWaypoints = worldData.getWaypoints().getAllWaypoints();
        if (allWaypoints.isEmpty()) {
            return;
        }
        DimensionType thisDim = ctx.world().dimensionType();
        if (BaritoneAPI.getProvider().getPrimaryBaritone().getPlayerContext().world() == null) {
            return;
        }
        DimensionType primaryDim = BaritoneAPI.getProvider().getPrimaryBaritone().getPlayerContext().world().dimensionType();
        if (thisDim != primaryDim) {
            return;
        }
        List<IWaypoint> visible = filterVisible(
                allWaypoints,
                ctx.player().getX(),
                ctx.player().getY(),
                ctx.player().getZ(),
                settings.renderWaypointsMaxDistance.value
        );
        if (visible.isEmpty()) {
            return;
        }

        boolean ignoreDepth = settings.renderWaypointsIgnoreDepth.value;
        float lineWidth = settings.pathRenderLineWidthPixels.value;
        PoseStack stack = event.getModelViewStack();

        BufferBuilder buf = IRenderer.startLines(colorForTag(visible.get(0).getTag()), 0.85f, ignoreDepth);
        Color activeColor = null;
        for (IWaypoint wp : visible) {
            Color c = colorForTag(wp.getTag());
            if (!c.equals(activeColor)) {
                IRenderer.glColor(c, 0.85f);
                activeColor = c;
            }
            BetterBlockPos pos = wp.getLocation();
            // Base block outline
            IRenderer.emitAABB(buf, stack, new AABB(pos), 0.01, lineWidth);
            // Vertical beacon spire (camera-relative coordinates)
            double cx = pos.x + 0.5 - IRenderer.renderManager.renderPosX();
            double cz = pos.z + 0.5 - IRenderer.renderManager.renderPosZ();
            double baseY = pos.y + 1.0 - IRenderer.renderManager.renderPosY();
            double topY = baseY + SPIRE_HEIGHT;
            IRenderer.emitLine(buf, stack, cx, baseY, cz, cx, topY, cz, lineWidth);
            // Crown diamond at spire top
            double midY = topY + DIAMOND_RADIUS;
            double peakY = topY + DIAMOND_RADIUS * 2.0;
            double r = DIAMOND_RADIUS;
            IRenderer.emitLine(buf, stack, cx, topY, cz, cx + r, midY, cz, lineWidth);
            IRenderer.emitLine(buf, stack, cx, topY, cz, cx - r, midY, cz, lineWidth);
            IRenderer.emitLine(buf, stack, cx, topY, cz, cx, midY, cz + r, lineWidth);
            IRenderer.emitLine(buf, stack, cx, topY, cz, cx, midY, cz - r, lineWidth);
            IRenderer.emitLine(buf, stack, cx + r, midY, cz, cx, peakY, cz, lineWidth);
            IRenderer.emitLine(buf, stack, cx - r, midY, cz, cx, peakY, cz, lineWidth);
            IRenderer.emitLine(buf, stack, cx, midY, cz + r, cx, peakY, cz, lineWidth);
            IRenderer.emitLine(buf, stack, cx, midY, cz - r, cx, peakY, cz, lineWidth);
        }
        IRenderer.endLines(buf, ignoreDepth);
    }
}
