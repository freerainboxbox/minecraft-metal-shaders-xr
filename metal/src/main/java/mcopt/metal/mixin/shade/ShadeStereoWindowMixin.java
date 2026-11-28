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

import com.mojang.blaze3d.platform.Window;
import mcopt.metal.shade.ShadeStereo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Scales the GUI layout to half the framebuffer width in Full-SBS mode with Stereo HUD enabled, so text and menus keep
 * 1:1 per-eye proportions on side-by-side 3D displays (e.g. 3840x1080 XR glasses).
 */
@Mixin(Window.class)
abstract class ShadeStereoWindowMixin {
	@Shadow private int framebufferWidth;
	@Shadow private int framebufferHeight;
	@Shadow private int guiScaledWidth;

	@Inject(method = "calculateScale", at = @At("HEAD"), cancellable = true)
	private void mcopt$stereoCalculateScale(int guiScale, boolean forceUnicode, CallbackInfoReturnable<Integer> cir) {
		if (!ShadeStereo.guiHalfWidth()) return;
		int effW = Math.max(1, this.framebufferWidth / 2);
		int scale = 1;
		while (scale != guiScale && scale < effW && scale < this.framebufferHeight
			&& effW / (scale + 1) >= 320 && this.framebufferHeight / (scale + 1) >= 240) {
			scale++;
		}
		if (forceUnicode && scale % 2 != 0) scale++;
		cir.setReturnValue(scale);
	}

	@Inject(method = "setGuiScale", at = @At("TAIL"))
	private void mcopt$stereoSetGuiScale(int guiScale, CallbackInfo ci) {
		if (!ShadeStereo.guiHalfWidth()) return;
		int effW = Math.max(1, this.framebufferWidth / 2);
		this.guiScaledWidth = (int) Math.ceil((double) effW / (double) guiScale);
	}

	@Inject(method = "getWidth", at = @At("HEAD"), cancellable = true)
	private void mcopt$stereoEyeWidth(CallbackInfoReturnable<Integer> cir) {
		if (ShadeStereo.overrideWindowWidth()) {
			cir.setReturnValue(Math.max(1, this.framebufferWidth / 2));
		}
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void mcopt$stereoRestoreOsCursor(CallbackInfo ci) {
		ShadeStereo.restoreOsCursor();
	}
}
