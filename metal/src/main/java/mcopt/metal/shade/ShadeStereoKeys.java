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
package mcopt.metal.shade;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

/** Keybinds for 3D Stereo / 3DoF XR mode, registered into vanilla {@code Options.keyMappings}. */
public final class ShadeStereoKeys {
	public static final KeyMapping.Category CATEGORY =
		KeyMapping.Category.register(Identifier.fromNamespaceAndPath("mcopt", "stereo"));

	/** Recenters the anchored 3DoF virtual screen to the current head gaze. Default: R. */
	public static final KeyMapping RECENTER =
		new KeyMapping("key.mcopt.stereo.recenter", InputConstants.KEY_R, CATEGORY);

	private ShadeStereoKeys() {
	}
}
