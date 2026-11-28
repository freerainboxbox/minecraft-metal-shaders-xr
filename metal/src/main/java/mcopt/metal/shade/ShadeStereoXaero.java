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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

/**
 * Optional stereoscopic 3D interoperability with Xaero's Minimap in-world waypoints (zero hard compile dependency).
 *
 * <p>By default Xaero captures the last {@code GameRenderer.renderLevel} projection matrix (which in stereo + TAAU holds
 * eye 1's Halton-jittered matrix) and renders waypoints once into the flat 2D GUI pass using {@code Window.getWidth()} (full
 * SBS width, squashing waypoints horizontally in Full-SBS and flattening all near/far waypoints onto the HUD plane).
 *
 * <p>When Xaero's Minimap is loaded and 3D SBS mode is active, this bridge:
 * <ol>
 * <li>Strips TAA Halton jitter from each eye's bobbed stereo projection matrix.</li>
 * <li>Renders Xaero's in-world waypoints once per eye directly onto {@code eyeTarget} with each eye's exact stereo
 * projection and corrected per-eye width, giving true 3D depth for both near and far waypoints, crisp 1:1 proportions, and
 * zero jitter.</li>
 * <li>Synchronizes Xaero's hovered-waypoint highlight across both eyes so left and right eyes never disagree.</li>
 * <li>Suppresses Xaero's duplicate flat 2D pass during {@code GuiRenderer.render()} via its built-in {@code vivecraft}
 * guard and restores it immediately after.</li>
 * </ol>
 */
public final class ShadeStereoXaero {
	private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("xaerominimap");
	private static boolean initialized, ready;

	private static @Nullable Field hudModInstanceField;
	private static @Nullable Method getEventsMethod, getSupportModsMethod, getMinimapMethod;
	private static @Nullable Method handleOverlayPreMethod, getWorldHandlerMethod, isModLoadedMethod;
	private static @Nullable Field vivecraftField, waypointsProjField;
	private static @Nullable Field prevHoveredElemField, prevHoveredRendererField;

	private static final Matrix4f UNJITTER = new Matrix4f();
	private static boolean suppressed, savedVivecraft;
	private static @Nullable Object eye0PrevElem, eye0PrevRenderer;
	private static @Nullable Object eye0NextElem, eye0NextRenderer;

	private ShadeStereoXaero() {
	}

	private static boolean ensureReady() {
		if (initialized) return ready;
		initialized = true;
		if (!LOADED) return false;
		try {
			Class<?> hudModCls = Class.forName("xaero.common.HudMod");
			Class<?> eventsCls = Class.forName("xaero.common.events.ClientEvents");
			Class<?> supportCls = Class.forName("xaero.common.mods.SupportMods");
			Class<?> coreCls = Class.forName("xaero.common.core.XaeroMinimapCore");
			Class<?> minimapCls = Class.forName("xaero.hud.minimap.Minimap");
			Class<?> handlerCls = Class.forName("xaero.hud.minimap.element.render.world.MinimapElementWorldRendererHandler");

			hudModInstanceField = hudModCls.getField("INSTANCE");
			getEventsMethod = hudModCls.getMethod("getEvents");
			getSupportModsMethod = hudModCls.getMethod("getSupportMods");
			getMinimapMethod = hudModCls.getMethod("getMinimap");
			handleOverlayPreMethod = eventsCls.getMethod("handleRenderGameOverlayEventPre");
			vivecraftField = supportCls.getField("vivecraft");
			isModLoadedMethod = coreCls.getMethod("isModLoaded");
			waypointsProjField = coreCls.getField("waypointsProjection");
			getWorldHandlerMethod = minimapCls.getMethod("getWorldRendererHandler");

			prevHoveredElemField = handlerCls.getDeclaredField("previousClosestHoveredElement");
			prevHoveredElemField.setAccessible(true);
			prevHoveredRendererField = handlerCls.getDeclaredField("previousClosestHoveredElementRenderer");
			prevHoveredRendererField.setAccessible(true);

			ready = true;
			System.out.println("[mcopt] shade: Xaero's Minimap 3D stereo waypoint bridge active");
		} catch (Throwable t) {
			ready = false;
			System.out.println("[mcopt] shade: Xaero's Minimap 3D stereo waypoint bridge unavailable (" + t + ")");
		}
		return ready;
	}

	/**
	 * Renders Xaero's in-world waypoints for the given stereo eye directly onto the currently bound {@code eyeTarget},
	 * stripping TAA jitter from Xaero's captured projection matrix and correcting per-eye width in Full-SBS.
	 */
	public static void renderEye(int eye, float jitterNdcX, float jitterNdcY) {
		if (!LOADED || !ensureReady()) return;
		try {
			if (!Boolean.TRUE.equals(isModLoadedMethod.invoke(null))) return;
			Object hudMod = hudModInstanceField.get(null);
			if (hudMod == null) return;
			Object events = getEventsMethod.invoke(hudMod);
			Object support = getSupportModsMethod.invoke(hudMod);
			Object minimap = getMinimapMethod.invoke(hudMod);
			if (events == null || support == null || minimap == null) return;
			// Respect real Vivecraft if another VR mod already disabled Xaero world waypoints.
			if (!suppressed && vivecraftField.getBoolean(support)) return;

			Matrix4f proj = (Matrix4f) waypointsProjField.get(null);
			if (proj != null && (jitterNdcX != 0f || jitterNdcY != 0f)) {
				UNJITTER.translation(-jitterNdcX, -jitterNdcY, 0f).mul(proj, proj);
			}

			Object handler = getWorldHandlerMethod.invoke(minimap);
			if (handler != null) {
				if (eye == 0) {
					eye0PrevElem = prevHoveredElemField.get(handler);
					eye0PrevRenderer = prevHoveredRendererField.get(handler);
				} else {
					// Keep the exact same highlighted waypoint in eye 1 as eye 0 drew.
					prevHoveredElemField.set(handler, eye0PrevElem);
					prevHoveredRendererField.set(handler, eye0PrevRenderer);
				}
			}

			boolean prevFlag = vivecraftField.getBoolean(support);
			if (prevFlag) vivecraftField.setBoolean(support, false);
			boolean widthOverride = ShadeStereo.frameFullSbs();
			if (widthOverride) ShadeStereo.setOverrideWindowWidth(true);
			try {
				handleOverlayPreMethod.invoke(events);
			} finally {
				if (widthOverride) ShadeStereo.setOverrideWindowWidth(false);
				if (prevFlag) vivecraftField.setBoolean(support, true);
			}

			if (handler != null) {
				if (eye == 0) {
					eye0NextElem = prevHoveredElemField.get(handler);
					eye0NextRenderer = prevHoveredRendererField.get(handler);
				} else {
					// Preserve eye 0's hover update for the next frame and drop references.
					prevHoveredElemField.set(handler, eye0NextElem);
					prevHoveredRendererField.set(handler, eye0NextRenderer);
					eye0PrevElem = eye0PrevRenderer = eye0NextElem = eye0NextRenderer = null;
				}
			}
		} catch (Throwable t) {
			ready = false;
			System.out.println("[mcopt] shade: Xaero's Minimap 3D stereo waypoint bridge disabled after error: " + t);
		}
	}

	/** Suppresses Xaero's duplicate flat 2D in-world waypoint pass during {@code GuiRenderer.render()}. */
	public static void beginGuiSuppress() {
		if (!LOADED || !ready || suppressed) return;
		try {
			Object hudMod = hudModInstanceField.get(null);
			if (hudMod == null) return;
			Object support = getSupportModsMethod.invoke(hudMod);
			if (support == null) return;
			savedVivecraft = vivecraftField.getBoolean(support);
			vivecraftField.setBoolean(support, true);
			suppressed = true;
		} catch (Throwable ignored) {
		}
	}

	/** Restores Xaero's {@code vivecraft} flag immediately after {@code GuiRenderer.render()}. */
	public static void endGuiSuppress() {
		if (!suppressed) return;
		suppressed = false;
		try {
			Object hudMod = hudModInstanceField.get(null);
			if (hudMod == null) return;
			Object support = getSupportModsMethod.invoke(hudMod);
			if (support != null) vivecraftField.setBoolean(support, savedVivecraft);
		} catch (Throwable ignored) {
		}
	}
}
