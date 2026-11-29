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

import java.util.Arrays;
import mcopt.metal.shade.ShadeStereoKeys;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Registers 3D Stereo keybinds into {@link Options#keyMappings} before {@code options.txt} is loaded so they appear in
 * the Key Binds screen, persist cleanly, and cooperate with other mods without requiring Fabric API.
 */
@Mixin(Options.class)
abstract class ShadeStereoOptionsMixin {
	@Shadow @Final @Mutable public KeyMapping[] keyMappings;

	@Inject(method = "load", at = @At("HEAD"))
	private void mcopt$registerStereoKeybinds(CallbackInfo ci) {
		for (KeyMapping km : this.keyMappings) {
			if (km == ShadeStereoKeys.RECENTER) return;
		}
		KeyMapping[] next = Arrays.copyOf(this.keyMappings, this.keyMappings.length + 1);
		next[this.keyMappings.length] = ShadeStereoKeys.RECENTER;
		this.keyMappings = next;
	}
}
