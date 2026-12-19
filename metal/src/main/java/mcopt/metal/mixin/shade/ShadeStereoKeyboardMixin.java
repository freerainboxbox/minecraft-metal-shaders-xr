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

import com.mojang.blaze3d.platform.InputConstants;
import mcopt.metal.shade.ShadeStereo;
import mcopt.metal.shade.ShadeStereoKeys;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Allows the bound 3DoF recenter key to work in any menu (Main Menu, Pause Menu, Options, Shader Settings, Inventory,
 * etc.) whenever no text input box or Key Binds screen is capturing keys, in addition to in-game
 * {@code Minecraft.handleKeybinds()}.
 */
@Mixin(KeyboardHandler.class)
abstract class ShadeStereoKeyboardMixin {
	@Shadow @Final private Minecraft minecraft;

	@Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
	private void mcopt$stereoRecenterMenuKey(long window, int action, KeyEvent event, CallbackInfo ci) {
		if (!ShadeStereo.frameAnchored() || action != InputConstants.PRESS || event.repeat()) return;
		if (window == 0L || window != this.minecraft.getWindow().handle()) return;
		if (event.hasControlDownWithQuirk() || this.minecraft.options.keyDebugModifier.isDown()) return;
		Screen screen = this.minecraft.gui.screen();
		if (screen == null) return;
		if (screen instanceof KeyBindsScreen || screen instanceof ChatScreen || screen instanceof BookEditScreen) return;
		if (screen.isInputCaptured()) return;
		if (screen.getFocused() instanceof EditBox eb && eb.canConsumeInput()) return;
		if (!ShadeStereoKeys.RECENTER.isUnbound() && ShadeStereoKeys.RECENTER.matches(event)) {
			ShadeStereo.recenter3Dof();
			ci.cancel();
		}
	}
}
