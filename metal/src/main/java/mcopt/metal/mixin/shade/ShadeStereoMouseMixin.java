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
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Maps mouse X coordinates into either half of a side-by-side stereo window when Stereo HUD is enabled, so menus and
 * sliders respond accurately whether the cursor moves in the left or right eye half.
 */
@Mixin(MouseHandler.class)
abstract class ShadeStereoMouseMixin {
	@Inject(method = "getScaledXPos(Lcom/mojang/blaze3d/platform/Window;D)D", at = @At("HEAD"), cancellable = true)
	private static void mcopt$stereoScaledX(Window window, double xpos, CallbackInfoReturnable<Double> cir) {
		if (!ShadeStereo.active() || !ShadeStereo.hudStereo()) return;
		double half = window.getScreenWidth() * 0.5;
		if (half <= 0.0) return;
		double local = xpos >= half ? xpos - half : xpos;
		cir.setReturnValue(local * (double) window.getGuiScaledWidth() / half);
	}
}
