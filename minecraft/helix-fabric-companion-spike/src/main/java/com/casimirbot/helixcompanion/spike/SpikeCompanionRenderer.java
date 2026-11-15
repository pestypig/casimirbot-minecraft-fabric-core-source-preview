package com.casimirbot.helixcompanion.spike;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.level.block.Blocks;

/** A visible marker for the independently moving actor. It uses vanilla block
 * models, so it needs no separate asset download or player skin. */
public final class SpikeCompanionRenderer
        extends EntityRenderer<SpikeCompanionEntity, EntityRenderState> {
    private final BlockRenderDispatcher blocks;

    public SpikeCompanionRenderer(EntityRendererProvider.Context context) {
        super(context);
        blocks = context.getBlockRenderDispatcher();
        shadowRadius = 0.3F;
    }

    @Override
    public EntityRenderState createRenderState() {
        return new EntityRenderState();
    }

    @Override
    public void render(EntityRenderState state, PoseStack pose,
            MultiBufferSource buffers, int light) {
        pose.pushPose();
        pose.translate(-0.3D, 0.0D, -0.3D);
        pose.scale(0.6F, 0.9F, 0.6F);
        blocks.renderSingleBlock(Blocks.COBBLESTONE.defaultBlockState(), pose,
            buffers, light, OverlayTexture.NO_OVERLAY);
        pose.popPose();
        pose.pushPose();
        pose.translate(-0.25D, 0.9D, -0.25D);
        pose.scale(0.5F, 0.5F, 0.5F);
        blocks.renderSingleBlock(Blocks.CARVED_PUMPKIN.defaultBlockState(), pose,
            buffers, light, OverlayTexture.NO_OVERLAY);
        pose.popPose();
        super.render(state, pose, buffers, light);
    }
}
