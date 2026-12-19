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
import net.minecraft.client.MouseHandler;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mouse interoperability for stereo HUD mode:
 * <ul>
 * <li>Hides the single-eye OS cursor right before SDL exits relative mouse mode so our dual-eye software cursor takes
 * over without flashing the OS pointer in one eye.</li>
 * <li>Reports the per-eye framebuffer width from {@code Window.getWidth()} during {@code Screen.mouseClicked} and
 * {@code Screen.mouseReleased} in half-width Full-SBS GUI mode so mods that derive raw pixel mouse X from
 * {@code xpos * Window.getWidth() / Window.getScreenWidth()} (e.g. Xaero's World Map) align 1:1 with the cursor.</li>
 * </ul>
 */
@Mixin(MouseHandler.class)
abstract class ShadeStereoMouseMixin {
	@Inject(method = "releaseMouse", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/platform/InputConstants;releaseMouse(Lcom/mojang/blaze3d/platform/Window;DD)V"))
	private void mcopt$stereoHideOsCursorOnRelease(CallbackInfo ci) {
		ShadeStereo.syncCursorBeforeRelease();
	}

	@Redirect(method = "onButton", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/screens/Screen;mouseClicked(Lnet/minecraft/client/input/MouseButtonEvent;Z)Z"))
	private boolean mcopt$stereoScreenMouseClicked(Screen screen, MouseButtonEvent event, boolean doubleClick) {
		boolean override = ShadeStereo.guiHalfWidth();
		if (override) ShadeStereo.pushOverrideWindowWidth();
		try {
			return screen.mouseClicked(event, doubleClick);
		} finally {
			if (override) ShadeStereo.popOverrideWindowWidth();
		}
	}

	@Redirect(method = "onButton", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/screens/Screen;mouseReleased(Lnet/minecraft/client/input/MouseButtonEvent;)Z"))
	private boolean mcopt$stereoScreenMouseReleased(Screen screen, MouseButtonEvent event) {
		boolean override = ShadeStereo.guiHalfWidth();
		if (override) ShadeStereo.pushOverrideWindowWidth();
		try {
			return screen.mouseReleased(event);
		} finally {
			if (override) ShadeStereo.popOverrideWindowWidth();
		}
	}
}
