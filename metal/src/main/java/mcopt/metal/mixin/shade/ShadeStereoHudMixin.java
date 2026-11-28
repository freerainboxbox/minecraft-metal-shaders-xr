/*
 * Copyright 2026 mcopt-shade contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package mcopt.metal.mixin.shade;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import mcopt.metal.shade.ShadeStereo;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures vanilla crosshair and crosshair attack-indicator sprites during {@link Hud#extractCrosshair} when dynamic 3D
 * stereo crosshair depth is enabled, so {@link ShadeStereo} can composite them onto both eyes at the exact stereo depth
 * of the surface directly in front of the camera without shifting the rest of the HUD.
 */
@Mixin(Hud.class)
abstract class ShadeStereoHudMixin {
	@Inject(method = "extractRenderState", at = @At("HEAD"))
	private void mcopt$stereoResetCrosshairCapture(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
		ShadeStereo.beginCrosshairCapture();
	}

	@Redirect(method = "extractCrosshair", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIII)V"))
	private void mcopt$stereoCaptureCrosshairFull(GuiGraphicsExtractor graphics, RenderPipeline pipeline, Identifier sprite,
		int x, int y, int width, int height) {
		if (ShadeStereo.captureCrosshair()) {
			ShadeStereo.recordCrosshairSprite(sprite, width, height, 0, 0, x, y, width, height);
			return;
		}
		graphics.blitSprite(pipeline, sprite, x, y, width, height);
	}

	@Redirect(method = "extractCrosshair", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIIIIIII)V"))
	private void mcopt$stereoCaptureCrosshairPartial(GuiGraphicsExtractor graphics, RenderPipeline pipeline, Identifier sprite,
		int texW, int texH, int uPos, int vPos, int x, int y, int width, int height) {
		if (ShadeStereo.captureCrosshair()) {
			ShadeStereo.recordCrosshairSprite(sprite, texW, texH, uPos, vPos, x, y, width, height);
			return;
		}
		graphics.blitSprite(pipeline, sprite, texW, texH, uPos, vPos, x, y, width, height);
	}
}
