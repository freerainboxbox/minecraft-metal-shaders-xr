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

import mcopt.metal.shade.ShadeStereo;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Reports the per-eye framebuffer width from {@code Window.getWidth()} while extracting active {@link Screen} render
 * state in half-width Full-SBS GUI mode, so screens that size offscreen FBOs, projection matrices, or raw mouse X from
 * {@code Window.getWidth()} (e.g. Xaero's World Map) render centered and track the stereo cursor 1:1.
 */
@Mixin(Gui.class)
abstract class ShadeStereoGuiMixin {
	@Redirect(method = "extractRenderState", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/screens/Screen;extractRenderStateWithTooltipAndSubtitles(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V"))
	private void mcopt$stereoScreenExtract(Screen screen, GuiGraphicsExtractor graphics) {
		boolean override = ShadeStereo.guiHalfWidth();
		if (override) ShadeStereo.pushOverrideWindowWidth();
		try {
			screen.extractRenderStateWithTooltipAndSubtitles(graphics);
		} finally {
			if (override) ShadeStereo.popOverrideWindowWidth();
		}
	}
}
