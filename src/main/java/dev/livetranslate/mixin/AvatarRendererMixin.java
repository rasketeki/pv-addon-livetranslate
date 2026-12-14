package dev.livetranslate.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.livetranslate.BalloonManager;
import dev.livetranslate.LiveTranslateMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.player.AvatarRenderer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.UUID;

/**
 * Hooks into AvatarRenderer.submitNameDisplay to render speech balloons
 * directly above the player's name tag. This subclass-specific injection is required
 * because AvatarRenderer overrides submitNameDisplay, bypassing base EntityRenderer mixins.
 */
@Mixin(AvatarRenderer.class)
public class AvatarRendererMixin {

    @Inject(
        method = "submitNameDisplay(Lnet/minecraft/client/renderer/entity/state/AvatarRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
        at = @At("RETURN")
    )
    private void livetranslate$renderBalloons(
            AvatarRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci
    ) {
        if (state.nameTag == null) return;

        // Identify the speaker by UUID (render state only carries the entity id).
        Minecraft mc = Minecraft.getInstance();
        Entity entity = mc.level != null ? mc.level.getEntity(state.id) : null;
        UUID uuid = entity != null ? entity.getUUID() : null;

        List<BalloonManager.Balloon> balloons = BalloonManager.balloonsFor(uuid, state.nameTag.getString());
        if (balloons.isEmpty()) return;

        float lineStep = LiveTranslateMod.balloonLineSpacing();
        poseStack.pushPose();
        // Start one line above the name tag (and above the "below name" score, if any).
        poseStack.translate(0.0f, state.scoreText != null ? lineStep * 2 : lineStep, 0.0f);

        // The list is newest first: draw the oldest line nearest the name tag, moving upwards,
        // so the latest message is on top and wrapped lines read top to bottom.
        for (int i = balloons.size() - 1; i >= 0; i--) {
            BalloonManager.Balloon balloon = balloons.get(i);
            Component text = Component.literal(balloon.getMessage()).withStyle(balloon.getColor());
            collector.submitNameTag(
                    poseStack,
                    state.nameTagAttachment,
                    state.lightCoords,
                    text,
                    !state.isDiscrete,      // show background when not sneaking
                    0,                       // no outline color
                    cameraRenderState
            );
            poseStack.translate(0.0f, lineStep, 0.0f);
        }
        poseStack.popPose();
    }
}
