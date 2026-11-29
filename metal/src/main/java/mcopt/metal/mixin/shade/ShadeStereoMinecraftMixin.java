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

import mcopt.metal.shade.ShadeLang;
import mcopt.metal.shade.ShadeStereo;
import mcopt.metal.shade.ShadeStereoKeys;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Consumes the 3DoF recenter keybind during normal gameplay. */
@Mixin(Minecraft.class)
abstract class ShadeStereoMinecraftMixin {
	@Shadow @Final public Gui gui;
	@Shadow public @Nullable LocalPlayer player;

	@Inject(method = "handleKeybinds", at = @At("TAIL"))
	private void mcopt$handleStereoKeybinds(CallbackInfo ci) {
		while (ShadeStereoKeys.RECENTER.consumeClick()) {
			if (ShadeStereo.frameAnchored()) {
				ShadeStereo.recenter3Dof();
				if (this.player != null) {
					this.gui.hud.setOverlayMessage(
						Component.literal(ShadeLang.t("Vista 3DoF recentrada", "3DoF view recentered")), false);
				}
			}
		}
	}
}
