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

import baritone.api.BaritoneAPI;
import baritone.api.Settings;
import baritone.utils.accessor.IEntityRenderManager;
import baritone.utils.accessor.IRenderPipelines;
import baritone.utils.accessor.IRenderType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.pipeline.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.blockentity.BeaconRenderer;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.awt.*;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.BiFunction;

public interface IRenderer {

    StagedVertexBuffer stagedVertexBuffer = new StagedVertexBuffer(() -> "Baritone Render", 256);
    IEntityRenderManager renderManager = (IEntityRenderManager) Minecraft.getInstance().getEntityRenderDispatcher();
    Settings settings = BaritoneAPI.getSettings();
    RenderPipeline.Snippet BARITONE_LINES_SNIPPET = RenderPipeline.builder(((IRenderPipelines) new RenderPipelines()).getLinesSnippet())
        .withColorTargetState(new ColorTargetState(new BlendFunction(
            BlendFactor.SRC_ALPHA,
            BlendFactor.ONE_MINUS_SRC_ALPHA,
            BlendFactor.ONE,
            BlendFactor.ZERO
        )))
        .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, false))
        .withCull(false)
        .buildSnippet();

    RenderPipeline.Snippet BARITONE_BEACON_BEAM_SNIPPET = RenderPipeline.builder(((IRenderPipelines) new RenderPipelines()).getMatricesFogSnippet())
            .withVertexShader("core/rendertype_beacon_beam")
            .withFragmentShader("core/rendertype_beacon_beam")
            .withBindGroupLayout(BindGroupLayouts.SAMPLER0)
            .withVertexBinding(0, DefaultVertexFormat.BLOCK)
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .buildSnippet();

    RenderPipeline BEACON_BEAM_OPAQUE = ((IRenderPipelines) new RenderPipelines()).baritone$registerPipeline(RenderPipeline.builder(BARITONE_BEACON_BEAM_SNIPPET)
            .withLocation("pipeline/baritone_beacon_beam_opaque")
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
            .withCull(true)
            .build());

    RenderPipeline BEACON_BEAM_TRANSLUCENT = ((IRenderPipelines) new RenderPipelines()).baritone$registerPipeline(RenderPipeline.builder(BARITONE_BEACON_BEAM_SNIPPET)
            .withLocation("pipeline/baritone_beacon_beam_translucent")
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
            .withCull(true)
            .build());

    RenderType linesWithDepthRenderType = ((IRenderType) RenderTypes.lines()).createRenderType(
        "renderType/baritone_lines_with_depth",
        RenderSetup.builder(RenderPipeline.builder(BARITONE_LINES_SNIPPET)
            .withLocation("pipelines/baritone_lines_with_depth")
            .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, false))
            .build())
            .createRenderSetup()
    );
    RenderType linesNoDepthRenderType = ((IRenderType) RenderTypes.lines()).createRenderType(
        "renderType/baritone_lines_no_depth",
        RenderSetup.builder(RenderPipeline.builder(BARITONE_LINES_SNIPPET)
                .withLocation("pipelines/baritone_lines_no_depth")
                .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
                .build())
            .createRenderSetup()
    );

    BiFunction<Identifier, Boolean, RenderType> BEACON_BEAM = Util.memoize(
            (identifier, boolean_) -> ((IRenderType) RenderTypes.beaconBeam(BeaconRenderer.BEAM_LOCATION, boolean_)).createRenderType(
                    boolean_ ? "renderType/baritone_beacon_beam_translucent" : "renderType/baritone_beacon_beam_opaque",
            RenderSetup.builder(boolean_ ? BEACON_BEAM_TRANSLUCENT : BEACON_BEAM_OPAQUE)
                    .withTexture("Sampler0", identifier)
                    .sortOnUpload()
                    .createRenderSetup())
    );

    RenderBatcher<StagedVertexBuffer.Draw, BufferBuilder, RenderType> BATCHER = new RenderBatcher<>(new RenderBatcher.Backend<>() {
        @Override
        public StagedVertexBuffer.Draw appendLinesDraw() {
            return stagedVertexBuffer.appendDraw(DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH, PrimitiveTopology.LINES);
        }

        @Override
        public StagedVertexBuffer.Draw appendQuadsDraw() {
            return stagedVertexBuffer.appendDraw(DefaultVertexFormat.BLOCK, PrimitiveTopology.QUADS);
        }

        @Override
        public BufferBuilder getVertexBuilder(StagedVertexBuffer.Draw draw) {
            return (BufferBuilder) stagedVertexBuffer.getVertexBuilder(draw);
        }

        @Override
        public RenderType linesRenderType(boolean ignoreDepth) {
            return ignoreDepth ? linesNoDepthRenderType : linesWithDepthRenderType;
        }

        @Override
        public void submitBatch(List<RenderBatcher.QueuedDraw<StagedVertexBuffer.Draw, RenderType>> draws) {
            if (draws.isEmpty()) {
                return;
            }
            try {
                stagedVertexBuffer.upload();
                int count = draws.size();
                StagedVertexBuffer.ExecuteInfo[] infos = new StagedVertexBuffer.ExecuteInfo[count];
                net.minecraft.client.renderer.rendertype.PreparedRenderType[] prepared =
                        new net.minecraft.client.renderer.rendertype.PreparedRenderType[count];
                boolean anyNonEmpty = false;
                // Resolve ExecuteInfo and prepare textures/pipelines BEFORE opening the RenderPass
                // (renderpearl forbids uploading textures while a RenderPass is active).
                for (int i = 0; i < count; i++) {
                    StagedVertexBuffer.ExecuteInfo info = stagedVertexBuffer.getExecuteInfo(draws.get(i).draw);
                    if (info != null) {
                        infos[i] = info;
                        prepared[i] = draws.get(i).renderType.prepare();
                        anyNonEmpty = true;
                    }
                }
                if (anyNonEmpty) {
                    var renderTarget = Minecraft.getInstance().gameRenderer.mainRenderTarget();
                    try (var renderPass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                            () -> "Baritone Render Pass",
                            renderTarget.getColorTextureView(),
                            Optional.empty(),
                            renderTarget.getDepthTextureView(),
                            OptionalDouble.empty())
                    ) {
                        for (int i = 0; i < count; i++) {
                            if (infos[i] != null) {
                                prepared[i].drawFromBuffer(infos[i], renderPass);
                            }
                        }
                    }
                }
            } finally {
                stagedVertexBuffer.endDraw();
            }
        }
    });

    float[] color = new float[]{1.0F, 1.0F, 1.0F, 1.0F};

    static void beginFrame() {
        BATCHER.beginFrame(settings.batchOverlayRendering.value);
    }

    static void flushFrame() {
        BATCHER.flushFrame();
    }

    static void glColor(Color color, float alpha) {
        IRenderer.color[0] = color.getRed() * (1.0F / 255.0F);
        IRenderer.color[1] = color.getGreen() * (1.0F / 255.0F);
        IRenderer.color[2] = color.getBlue() * (1.0F / 255.0F);
        IRenderer.color[3] = alpha;
    }

    static BufferBuilder startLines(Color color, float alpha, boolean ignoreDepth) {
        glColor(color, alpha);
        return BATCHER.startSharedLines(ignoreDepth);
    }

    static BufferBuilder startLines(Color color, boolean ignoreDepth) {
        return startLines(color, 0.4F, ignoreDepth);
    }

    static BufferBuilder startLines(Color color, float alpha) {
        glColor(color, alpha);
        return BATCHER.startStandaloneLines();
    }

    static BufferBuilder startLines(Color color) {
        return startLines(color, 0.4F);
    }

    static void endLines(BufferBuilder bufferBuilder, boolean ignoredDepth) {
        BATCHER.endLines(ignoredDepth);
    }

    static BufferBuilder startBlockQuads() {
        return BATCHER.startBlockQuads();
    }

    static void endBuffer(BufferBuilder bufferBuilder, RenderType renderType) {
        BATCHER.endBuffer(renderType);
    }

    static void emitLine(BufferBuilder bufferBuilder, PoseStack stack, double x1, double y1, double z1, double x2, double y2, double z2, float lineWidth) {
        final double dx = x2 - x1;
        final double dy = y2 - y1;
        final double dz = z2 - z1;

        final double lenSq = dx * dx + dy * dy + dz * dz;
        if (lenSq < 1e-12) {
            return;
        }
        final double invMag = 1.0 / Math.sqrt(lenSq);
        final float nx = (float) (dx * invMag);
        final float ny = (float) (dy * invMag);
        final float nz = (float) (dz * invMag);

        emitLine(bufferBuilder, stack, x1, y1, z1, x2, y2, z2, nx, ny, nz, lineWidth);
    }

    static void emitLine(BufferBuilder bufferBuilder, PoseStack stack,
                         double x1, double y1, double z1,
                         double x2, double y2, double z2,
                         double nx, double ny, double nz,
                         float lineWidth
    ) {
        emitLine(bufferBuilder, stack,
                (float) x1, (float) y1, (float) z1,
                (float) x2, (float) y2, (float) z2,
                (float) nx, (float) ny, (float) nz,
                lineWidth
        );
    }

    static void emitLine(BufferBuilder bufferBuilder, PoseStack stack,
                         float x1, float y1, float z1,
                         float x2, float y2, float z2,
                         float nx, float ny, float nz,
                         float lineWidth
    ) {
        PoseStack.Pose pose = stack.last();

        bufferBuilder.addVertex(pose, x1, y1, z1).setColor(color[0], color[1], color[2], color[3]).setNormal(pose, nx, ny, nz).setLineWidth(lineWidth);
        bufferBuilder.addVertex(pose, x2, y2, z2).setColor(color[0], color[1], color[2], color[3]).setNormal(pose, nx, ny, nz).setLineWidth(lineWidth);
    }

    static void emitAABB(BufferBuilder bufferBuilder, PoseStack stack, AABB aabb, float lineWidth) {
        AABB toDraw = aabb.move(-renderManager.renderPosX(), -renderManager.renderPosY(), -renderManager.renderPosZ());

        // bottom
        emitLine(bufferBuilder, stack, toDraw.minX, toDraw.minY, toDraw.minZ, toDraw.maxX, toDraw.minY, toDraw.minZ, 1.0, 0.0, 0.0, lineWidth);
        emitLine(bufferBuilder, stack, toDraw.maxX, toDraw.minY, toDraw.minZ, toDraw.maxX, toDraw.minY, toDraw.maxZ, 0.0, 0.0, 1.0, lineWidth);
        emitLine(bufferBuilder, stack, toDraw.maxX, toDraw.minY, toDraw.maxZ, toDraw.minX, toDraw.minY, toDraw.maxZ, -1.0, 0.0, 0.0, lineWidth);
        emitLine(bufferBuilder, stack, toDraw.minX, toDraw.minY, toDraw.maxZ, toDraw.minX, toDraw.minY, toDraw.minZ, 0.0, 0.0, -1.0, lineWidth);
        // top
        emitLine(bufferBuilder, stack, toDraw.minX, toDraw.maxY, toDraw.minZ, toDraw.maxX, toDraw.maxY, toDraw.minZ, 1.0, 0.0, 0.0, lineWidth);
        emitLine(bufferBuilder, stack, toDraw.maxX, toDraw.maxY, toDraw.minZ, toDraw.maxX, toDraw.maxY, toDraw.maxZ, 0.0, 0.0, 1.0, lineWidth);
        emitLine(bufferBuilder, stack, toDraw.maxX, toDraw.maxY, toDraw.maxZ, toDraw.minX, toDraw.maxY, toDraw.maxZ, -1.0, 0.0, 0.0, lineWidth);
        emitLine(bufferBuilder, stack, toDraw.minX, toDraw.maxY, toDraw.maxZ, toDraw.minX, toDraw.maxY, toDraw.minZ, 0.0, 0.0, -1.0, lineWidth);
        // corners
        emitLine(bufferBuilder, stack, toDraw.minX, toDraw.minY, toDraw.minZ, toDraw.minX, toDraw.maxY, toDraw.minZ, 0.0, 1.0, 0.0, lineWidth);
        emitLine(bufferBuilder, stack, toDraw.maxX, toDraw.minY, toDraw.minZ, toDraw.maxX, toDraw.maxY, toDraw.minZ, 0.0, 1.0, 0.0, lineWidth);
        emitLine(bufferBuilder, stack, toDraw.maxX, toDraw.minY, toDraw.maxZ, toDraw.maxX, toDraw.maxY, toDraw.maxZ, 0.0, 1.0, 0.0, lineWidth);
        emitLine(bufferBuilder, stack, toDraw.minX, toDraw.minY, toDraw.maxZ, toDraw.minX, toDraw.maxY, toDraw.maxZ, 0.0, 1.0, 0.0, lineWidth);
    }

    static void emitAABB(BufferBuilder bufferBuilder, PoseStack stack, AABB aabb, double expand, float lineWidth) {
        emitAABB(bufferBuilder, stack, aabb.inflate(expand, expand, expand), lineWidth);
    }

    static void emitLine(BufferBuilder bufferBuilder, PoseStack stack, Vec3 start, Vec3 end, float lineWidth) {
        double vpX = renderManager.renderPosX();
        double vpY = renderManager.renderPosY();
        double vpZ = renderManager.renderPosZ();
        emitLine(bufferBuilder, stack, start.x - vpX, start.y - vpY, start.z - vpZ, end.x - vpX, end.y - vpY, end.z - vpZ, lineWidth);
    }

    static void emitTexturedVertex(BufferBuilder bufferBuilder, PoseStack.Pose pose, float x, float y, float z, int color, float u, float v, float nx, float ny, float nz) {
        bufferBuilder.addVertex(pose, x, y, z)
                .setColor(color)
                .setUv(u, v)
                .setOverlay(OverlayTexture.NO_OVERLAY)
                .setLight(15728880)
                .setNormal(pose, nx, ny, nz);
    }

    static RenderType beaconBeam(Identifier identifier, boolean bl) {
        return BEACON_BEAM.apply(identifier, bl);
    }

    static RenderType beaconBeam(Identifier identifier, boolean bl, boolean ignoreDepth) {
        return ignoreDepth ? beaconBeam(identifier, bl) : RenderTypes.beaconBeam(identifier, bl);
    }
}
