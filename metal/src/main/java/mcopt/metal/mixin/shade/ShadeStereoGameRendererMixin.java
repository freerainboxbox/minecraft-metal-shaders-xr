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

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import mcopt.metal.shade.ShadeHooks;
import mcopt.metal.shade.ShadeStereo;
import mcopt.metal.shade.ShadeStereoXaero;
import mcopt.metal.shade.taa.ShadeTaa;
import net.minecraft.client.Minecraft;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.GlobalSettingsUniform;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Orchestrates Side-by-Side (SBS) stereoscopic 3D rendering in {@link GameRenderer}:
 * <ul>
 * <li>Runs {@code renderLevel()}, entity outline blit and post effects twice (left eye, then right eye) into a per-eye
 * target with off-axis stereo projection matrices and independent TAAU/temporal histories.</li>
 * <li>Applies scaled stereo separation to the first-person 3D HUD/hand projection in {@code render3dHud}.</li>
 * <li>Renders the GUI once into an offscreen target (when Stereo HUD is on) and composes both eyes plus parallax-shifted
 * HUD into {@code mainRenderTarget}.</li>
 * </ul>
 */
@Mixin(GameRenderer.class)
abstract class ShadeStereoGameRendererMixin {
	@Unique private static final Vector4f MCOPT$TRANSPARENT = new Vector4f(0f, 0f, 0f, 0f);
	@Unique private static final Vector4f MCOPT$BLACK = new Vector4f(0f, 0f, 0f, 1f);

	@Shadow @Final private Minecraft minecraft;
	@Shadow @Final @Mutable private RenderTarget mainRenderTarget;
	@Shadow @Final private GameRenderState gameRenderState;
	@Shadow @Final private GlobalSettingsUniform globalSettingsUniform;

	@Shadow
	private void applyPostEffects() {
	}

	@Unique private final Matrix4f mcopt$handProjScratch = new Matrix4f();
	@Unique private @Nullable RenderTarget mcopt$guiSavedMain;
	@Unique private @Nullable RenderTarget mcopt$activeGuiTarget;
	@Unique private int mcopt$guiSavedWinW;

	@Inject(method = "render", at = @At("HEAD"))
	private void mcopt$stereoBeginFrame(CallbackInfo ci) {
		WindowRenderState win = this.gameRenderState.windowRenderState;
		ShadeStereo.beginFrame(win.width, win.height);
	}

	@Redirect(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel()V"))
	private void mcopt$stereoRenderLevel(GameRenderer instance) {
		if (!ShadeStereo.frameActive()) {
			instance.renderLevel();
			return;
		}
		WindowRenderState win = this.gameRenderState.windowRenderState;
		int winW = win.width, winH = win.height;
		RenderTarget realMain = this.mainRenderTarget;
		RenderTarget eyeTarget = ShadeStereo.eyeTarget(winW, winH);
		LevelRenderState lvl = this.gameRenderState.levelRenderState;
		CameraRenderState cam = lvl.cameraRenderState;
		OptionsRenderState opts = this.gameRenderState.optionsRenderState;
		boolean rgss = opts.textureFiltering == TextureFilteringMethod.RGSS;
		Matrix4f origProj = new Matrix4f(cam.projectionMatrix);
		ShadeStereo.updateCrosshairDepth(cam, origProj, lvl.worldPartialTicks);
		ShadeTaa taa = ShadeTaa.ON ? ShadeTaa.get() : null;
		Vector4f clearColor = this.gameRenderState.guiRenderState.clearColorOverride;
		if (clearColor == null) clearColor = MCOPT$BLACK;

		try {
			for (int eye = 0; eye < 2; eye++) {
				ShadeStereo.beginEye(eye, eyeTarget);
				RenderTarget worldTarget = eyeTarget;
				if (taa != null) {
					taa.setEye(eye);
					worldTarget = taa.beginWorld(eyeTarget);
				}
				this.mainRenderTarget = worldTarget;
				RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(
					worldTarget.getColorTexture(), clearColor, worldTarget.getDepthTexture(), 0.0);
				int effW = taa != null && taa.swapped() ? taa.width(eyeTarget.width) : eyeTarget.width;
				int effH = taa != null && taa.swapped() ? taa.height(eyeTarget.height) : eyeTarget.height;
				this.globalSettingsUniform.update(effW, effH, opts.glintStrength, lvl.gameTime, lvl.worldPartialTicks,
					opts.menuBackgroundBlurriness, cam.pos, rgss);
				cam.projectionMatrix.set(origProj);
				ShadeStereo.applyWorldProjection(cam.projectionMatrix, eye);
				float jx = 0f, jy = 0f;
				if (taa != null && taa.swapped()) {
					taa.jitter(cam.projectionMatrix);
					jx = taa.jitterNdcX();
					jy = taa.jitterNdcY();
				}

				instance.renderLevel();

				// Fallback if this frame skipped render3dHud (e.g. hidden HUD / spectator edge case).
				ShadeHooks.beforeHand(this.mainRenderTarget);
				if (this.mainRenderTarget != eyeTarget) this.mainRenderTarget = eyeTarget;
				if (taa != null && taa.swapped()) taa.endFrame();

				this.minecraft.levelRenderer.blitEntityOutline();
				this.applyPostEffects();
				if (effW != eyeTarget.width || effH != eyeTarget.height) {
					this.globalSettingsUniform.update(eyeTarget.width, eyeTarget.height, opts.glintStrength, lvl.gameTime, lvl.worldPartialTicks,
						opts.menuBackgroundBlurriness, cam.pos, rgss);
				}
				ShadeStereoXaero.renderEye(eye, jx, jy);
				ShadeStereo.finishEye(eye, eyeTarget);
			}
		} finally {
			cam.projectionMatrix.set(origProj);
			this.mainRenderTarget = realMain;
			ShadeStereo.endWorld();
			this.globalSettingsUniform.update(winW, winH, opts.glintStrength, lvl.gameTime, lvl.worldPartialTicks,
				opts.menuBackgroundBlurriness, cam.pos, rgss);
		}
	}

	@Redirect(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;blitEntityOutline()V"))
	private void mcopt$stereoSkipOuterOutline(LevelRenderer instance) {
		if (!ShadeStereo.frameActive()) instance.blitEntityOutline();
	}

	@Redirect(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;applyPostEffects()V"))
	private void mcopt$stereoSkipOuterPostEffects(GameRenderer instance) {
		if (!ShadeStereo.frameActive()) this.applyPostEffects();
	}

	@Redirect(method = "render3dHud", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lnet/minecraft/client/renderer/Projection;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
	private GpuBufferSlice mcopt$stereoHandProjection(ProjectionMatrixBuffer buffer, Projection projection) {
		if (!ShadeStereo.inEye()) return buffer.getBuffer(projection);
		Matrix4f m = projection.getMatrix(this.mcopt$handProjScratch);
		ShadeStereo.applyHandProjection(m, ShadeStereo.eyeIndex());
		return buffer.getBuffer(m);
	}

	@Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"))
	private void mcopt$stereoBeforeGui(CallbackInfo ci) {
		if (!ShadeStereo.frameActive()) return;
		if (this.gameRenderState.shouldRenderLevel) {
			ShadeStereoXaero.beginGuiSuppress();
		}
		if (!ShadeStereo.frameHudStereo()) {
			ShadeStereo.composeWorld(this.mainRenderTarget);
			return;
		}
		WindowRenderState win = this.gameRenderState.windowRenderState;
		this.mcopt$guiSavedMain = this.mainRenderTarget;
		this.mcopt$guiSavedWinW = win.width;
		RenderTarget guiTarget = ShadeStereo.guiTarget(win.width, win.height);
		this.mcopt$activeGuiTarget = guiTarget;
		this.mainRenderTarget = guiTarget;
		if (ShadeStereo.frameFullSbs()) win.width = guiTarget.width;
		Vector4f clear = this.gameRenderState.shouldRenderLevel ? MCOPT$TRANSPARENT
			: (this.gameRenderState.guiRenderState.clearColorOverride != null ? this.gameRenderState.guiRenderState.clearColorOverride : MCOPT$BLACK);
		RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(
			guiTarget.getColorTexture(), clear, guiTarget.getDepthTexture(), 0.0);
	}

	@Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V", shift = At.Shift.AFTER))
	private void mcopt$stereoAfterGui(CallbackInfo ci) {
		ShadeStereoXaero.endGuiSuppress();
		if (this.mcopt$guiSavedMain == null) return;
		RenderTarget realMain = this.mcopt$guiSavedMain;
		RenderTarget guiTarget = this.mcopt$activeGuiTarget;
		this.mcopt$guiSavedMain = null;
		this.mcopt$activeGuiTarget = null;
		this.mainRenderTarget = realMain;
		this.gameRenderState.windowRenderState.width = this.mcopt$guiSavedWinW;
		if (guiTarget != null) {
			ShadeStereo.composeFinal(realMain, guiTarget, this.gameRenderState.shouldRenderLevel);
		}
	}

	@Inject(method = "processBlurEffect", at = @At("HEAD"), cancellable = true)
	private void mcopt$stereoSkipGuiBlur(CallbackInfo ci) {
		// In stereo HUD mode the GUI renders onto a transparent target; blurring an empty transparent buffer would corrupt alpha.
		if (ShadeStereo.frameActive() && ShadeStereo.frameHudStereo() && this.gameRenderState.shouldRenderLevel) {
			ci.cancel();
		}
	}
}
