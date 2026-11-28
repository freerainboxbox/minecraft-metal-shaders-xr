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

import com.mojang.blaze3d.pipeline.MainTarget;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import mcopt.metal.MetalBridge;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.sdl.SDLMouse;

/**
 * Side-by-side (SBS) stereoscopic 3D rendering for native shading (XR glasses, 3D displays, VR virtual screens, and
 * parallel/cross-eyed viewing). Off by default ({@code mcopt.shade.stereo.mode=off}); all GPU targets and pipelines are
 * created lazily on first use and retired when switched off.
 *
 * <p>Per-frame flow when enabled:
 * <ol>
 * <li>World rendering runs twice into a half-width {@code eyeTarget} ({@code winW/2 x winH}): Left eye (0), then Right eye
 * (1), each with an off-axis asymmetric frustum and view-space eye shift baked into the projection matrix.</li>
 * <li>Per-eye temporal modules (TAAU, volumetric clouds, volumetric light, aurora, frame reprojection) keep independent
 * Left/Right histories; view-independent passes (shadows, sky LUT, dynamic lights, water wave bakes) run once per frame on
 * eye 0 and are reused on eye 1.</li>
 * <li>The GUI renders once into a transparent {@code guiTarget} (half-width in Full-SBS for undistorted 1:1 text, full-width
 * in Half-SBS for anamorphic stretch).</li>
 * <li>{@link #composeFinal} stitches the two eye renders side by side into the main target (and XDR targets if active), then
 * overlays the GUI onto both halves with configurable depth parallax.</li>
 * </ol>
 */
public final class ShadeStereo {
	public static final int OFF = 0, HALF_SBS = 1, FULL_SBS = 2;

	public static final String KEY_MODE = "mcopt.shade.stereo.mode";
	public static final String KEY_IPD = "mcopt.shade.stereo.ipd";
	public static final String KEY_DEPTH = "mcopt.shade.stereo.depth";
	public static final String KEY_CONVERGENCE = "mcopt.shade.stereo.convergence";
	public static final String KEY_SWAP = "mcopt.shade.stereo.swap";
	public static final String KEY_HAND = "mcopt.shade.stereo.handStereo";
	public static final String KEY_HUD = "mcopt.shade.stereo.hud";
	public static final String KEY_HUD_DEPTH = "mcopt.shade.stereo.hudDepth";

	/** Maximum per-eye horizontal UV shift for HUD depth (2.5% of eye width per eye = 5% total disparity). */
	private static final float MAX_HUD_SHIFT = 0.025f;

	// ---- per-frame latched state (render thread) ------------------------------------------------------------------------
	private static int frameMode = OFF;
	private static boolean frameHudStereo = true;
	private static boolean frameWorldRendered;
	private static int frameWinW, frameWinH;
	/** Current world eye: -1 outside eye loop, 0 = left half, 1 = right half. */
	private static int currentEye = -1;
	private static @Nullable RenderTarget activeEyeTarget;
	private static boolean lastGuiHalfWidth;
	private static boolean guiResizePending;
	private static boolean osCursorHidden;
	private static boolean frameShowCursor;

	// ---- GPU targets & pipelines (lazily allocated) ---------------------------------------------------------------------
	private static @Nullable RenderTarget eyeTarget, guiTarget;
	private static final long[] eyeColor = new long[2];
	private static int eyeTexW, eyeTexH;
	private static final long[] eyeXdr = new long[2];
	private static long sbsXdr;
	private static int eyeXdrW, eyeXdrH, eyeXdrFormat, sbsXdrW, sbsXdrH, sbsXdrFormat;
	private static final boolean[] eyeXdrValid = new boolean[2];
	private static boolean eyeXdrFull;

	private static long lib, psoWorld, psoHudBlend, psoHudOpaque, psoXdrRg11, psoXdrRgba16;
	private static boolean composeFailed;
	private static int frameSeq;
	private static final List<long[]> retired = new ArrayList<>();
	private static final long[] TMP1 = new long[1], TMP2 = new long[2];
	private static final ByteBuffer HUD_PARAMS = ByteBuffer.allocateDirect(32).order(ByteOrder.LITTLE_ENDIAN);

	private ShadeStereo() {
	}

	// ---- live settings --------------------------------------------------------------------------------------------------
	public static int mode() {
		if (!Shade.ENABLED) return OFF;
		String s = Live.s(KEY_MODE, "off");
		if ("half_sbs".equals(s) || "half".equals(s) || "sbs".equals(s)) return HALF_SBS;
		if ("full_sbs".equals(s) || "full".equals(s)) return FULL_SBS;
		return OFF;
	}

	public static boolean active() {
		return mode() != OFF && !composeFailed;
	}

	/** Inter-pupillary distance in meters (blocks). Default 64 mm = 0.064 blocks. */
	public static float ipdMeters() {
		return Live.f(KEY_IPD, 64f, 20f, 120f) * 0.001f;
	}

	/** Stereo depth multiplier (0..4, default 1.0 = true 1:1 scale). */
	public static float depthScale() {
		return Live.f(KEY_DEPTH, 1f, 0f, 4f);
	}

	/** Zero-parallax convergence distance in blocks (0.5..30, default 4.0). */
	public static float convergence() {
		return Live.f(KEY_CONVERGENCE, 4f, 0.5f, 30f);
	}

	/** Swap left and right eyes (cross-eyed mode). */
	public static boolean swapEyes() {
		return Live.b(KEY_SWAP, false);
	}

	/** First-person hand stereo scale (0..1.5, default 0.5). */
	public static float handStereo() {
		return Live.f(KEY_HAND, 0.5f, 0f, 1.5f);
	}

	/** Whether HUD and menus are duplicated into both eyes. */
	public static boolean hudStereo() {
		return Live.b(KEY_HUD, true);
	}

	/** HUD depth in [-1, 1] (0 = screen plane, + = deeper into screen, - = closer). */
	public static float hudDepth() {
		return Live.f(KEY_HUD_DEPTH, 0f, -1f, 1f);
	}

	/**
	 * True when the GUI layout should use half the framebuffer width (Full-SBS with Stereo HUD enabled), so text and menus
	 * render at crisp 1:1 per-eye proportions on wide side-by-side displays (e.g. 3840x1080 XR glasses).
	 */
	public static boolean guiHalfWidth() {
		return mode() == FULL_SBS && hudStereo();
	}

	// ---- per-frame state queries ----------------------------------------------------------------------------------------
	public static boolean frameActive() {
		return frameMode != OFF;
	}

	public static boolean frameFullSbs() {
		return frameMode == FULL_SBS;
	}

	public static boolean frameHudStereo() {
		return frameHudStereo;
	}

	/** True while rendering one of the two stereo world eyes. */
	public static boolean inEye() {
		return currentEye >= 0;
	}

	/** 0 for 2D / left eye, 1 for right eye. */
	public static int eyeIndex() {
		return currentEye == 1 ? 1 : 0;
	}

	/** True on eye 0 (the first eye of a stereo frame), when extracted render state must be preserved for eye 1. */
	public static boolean isFirstEye() {
		return currentEye == 0;
	}

	/** True on eye 1 (the second eye of a stereo frame), when view-independent passes are reused from eye 0. */
	public static boolean isSecondEye() {
		return currentEye == 1;
	}

	public static @Nullable RenderTarget currentEyeTarget() {
		return activeEyeTarget;
	}

	public static int eyeWidth(int windowWidth) {
		return Math.max(2, windowWidth / 2);
	}

	public static int eyeHeight(int windowHeight) {
		return Math.max(1, windowHeight);
	}

	public static String debugPart() {
		int m = mode();
		if (m == HALF_SBS) return " · 3D Half-SBS";
		if (m == FULL_SBS) return " · 3D Full-SBS";
		return "";
	}

	// ---- stereo projection math -----------------------------------------------------------------------------------------
	/**
	 * Applies Full-SBS aspect correction (if Full-SBS) and off-axis asymmetric frustum + horizontal eye translation to a
	 * perspective projection matrix, in place. Must run before view bobbing and TAA jitter.
	 */
	public static void applyWorldProjection(Matrix4f proj, int eye) {
		if (frameMode == FULL_SBS) {
			proj.m00(proj.m00() * 2f);
		}
		applyOffAxisStereo(proj, eye, ipdMeters() * depthScale(), convergence());
	}

	/**
	 * Applies Full-SBS aspect correction and scaled stereo separation to the first-person 3D HUD/hand projection matrix.
	 */
	public static void applyHandProjection(Matrix4f proj, int eye) {
		if (frameMode == FULL_SBS) {
			proj.m00(proj.m00() * 2f);
		}
		float sep = ipdMeters() * depthScale() * handStereo();
		if (sep > 0f) {
			applyOffAxisStereo(proj, eye, sep, convergence());
		}
	}

	/**
	 * Transforms a right-handed perspective projection matrix P into P_offaxis * T(-e, 0, 0), where e is the signed horizontal
	 * eye offset in camera view space (+X right) and convergence is the zero-parallax distance (> 0).
	 */
	private static void applyOffAxisStereo(Matrix4f proj, int eye, float separationMeters, float convergenceBlocks) {
		if (separationMeters <= 0f || convergenceBlocks <= 0.01f) return;
		float sign = (eye == 0 ? -1f : 1f) * (swapEyes() ? -1f : 1f);
		float e = sign * separationMeters * 0.5f;
		float p00 = proj.m00();
		// Column 2, row 0: off-axis frustum shift S = p00 * e / Zc (x_clip += -S * z_v = +S * (-z_v))
		proj.m20(proj.m20() - p00 * e / convergenceBlocks);
		// Column 3, row 0: right-multiplying T(-e, 0, 0) adds -p00 * e to x_clip
		proj.m30(proj.m30() - p00 * e);
	}

	// ---- frame lifecycle ------------------------------------------------------------------------------------------------
	/** Called at GameRenderer.render() HEAD. Latches this frame's stereo state and triggers GUI relayout on mode switch. */
	public static void beginFrame(int winW, int winH) {
		frameSeq++;
		releaseRetired();
		boolean wantHalfGui = guiHalfWidth();
		if (wantHalfGui != lastGuiHalfWidth) {
			lastGuiHalfWidth = wantHalfGui;
			guiResizePending = true;
		}
		if (guiResizePending) {
			guiResizePending = false;
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.getWindow() != null) {
				mc.execute(mc::framebufferSizeChanged);
			}
		}
		int m = mode();
		boolean onMetal = m != OFF && isMetalBackend() && !composeFailed;
		if (!onMetal && frameMode != OFF) {
			retireAll();
			mcopt.metal.shade.taa.ShadeTaa taa = mcopt.metal.shade.taa.ShadeTaa.current();
			if (taa != null) taa.setEye(0);
		}
		frameMode = onMetal ? m : OFF;
		frameHudStereo = hudStereo();
		frameWorldRendered = false;
		frameWinW = Math.max(1, winW);
		frameWinH = Math.max(1, winH);
		currentEye = -1;
		activeEyeTarget = null;
		eyeXdrValid[0] = false;
		eyeXdrValid[1] = false;
		eyeXdrFull = false;
		updateCursorState();
	}

	private static void updateCursorState() {
		Minecraft mc = Minecraft.getInstance();
		Window win = mc != null ? mc.getWindow() : null;
		boolean stereoGui = frameMode != OFF && frameHudStereo;
		boolean wantStereoCursor = stereoGui && win != null && mc.mouseHandler != null
			&& !mc.mouseHandler.isMouseGrabbed() && mc.isWindowActive()
			&& SDLMouse.SDL_GetMouseFocus() == win.handle();
		frameShowCursor = wantStereoCursor;
		if (wantStereoCursor) {
			if (SDLMouse.SDL_CursorVisible()) SDLMouse.SDL_HideCursor();
			osCursorHidden = true;
		} else if (osCursorHidden) {
			if (!SDLMouse.SDL_CursorVisible()) SDLMouse.SDL_ShowCursor();
			osCursorHidden = false;
		}
	}

	/** Hides the OS cursor right before SDL leaves relative mouse mode so a single-eye OS cursor never flashes on ESC. */
	public static void syncCursorBeforeRelease() {
		if (!active() || !hudStereo()) return;
		if (SDLMouse.SDL_CursorVisible()) SDLMouse.SDL_HideCursor();
		osCursorHidden = true;
	}

	/** Restores the OS cursor on window close if stereo mode hid it. */
	public static void restoreOsCursor() {
		if (osCursorHidden) {
			if (!SDLMouse.SDL_CursorVisible()) SDLMouse.SDL_ShowCursor();
			osCursorHidden = false;
		}
		frameShowCursor = false;
	}

	private static boolean isMetalBackend() {
		var device = RenderSystem.tryGetDevice();
		return device != null && "Metal".equals(device.getDeviceInfo().backendName());
	}

	/** Lazily allocates or resizes the per-eye output RenderTarget (eyeW x eyeH). */
	public static RenderTarget eyeTarget(int winW, int winH) {
		int ew = eyeWidth(winW), eh = eyeHeight(winH);
		if (eyeTarget == null) {
			eyeTarget = new MainTarget(ew, eh);
		} else if (eyeTarget.width != ew || eyeTarget.height != eh) {
			eyeTarget.resize(ew, eh);
		}
		return eyeTarget;
	}

	/** Lazily allocates or resizes the offscreen GUI RenderTarget (eyeW x eyeH in Full-SBS, winW x winH in Half-SBS). */
	public static RenderTarget guiTarget(int winW, int winH) {
		int gw = frameMode == FULL_SBS ? eyeWidth(winW) : Math.max(1, winW);
		int gh = Math.max(1, winH);
		if (guiTarget == null) {
			guiTarget = new MainTarget(gw, gh);
		} else if (guiTarget.width != gw || guiTarget.height != gh) {
			guiTarget.resize(gw, gh);
		}
		return guiTarget;
	}

	public static void beginEye(int eye, RenderTarget target) {
		currentEye = eye;
		activeEyeTarget = target;
		frameWorldRendered = true;
		eyeXdrValid[eye] = false;
	}

	/** Called by ShadePost when an eye finishes its XDR/HDR final pass. Copies the eye's XDR output into eyeXdr[eye]. */
	public static void captureEyeXdr(long enc, long srcTex, int format, boolean fullScene) {
		if (currentEye < 0 || currentEye > 1 || srcTex == 0) return;
		int w = ShadeRender.width(srcTex), h = ShadeRender.height(srcTex);
		if (w <= 0 || h <= 0) return;
		if (eyeXdr[0] == 0 || w != eyeXdrW || h != eyeXdrH || format != eyeXdrFormat) {
			retire(eyeXdr[0]);
			retire(eyeXdr[1]);
			eyeXdr[0] = ShadeRender.texture(format, w, h, false, "mcopt shade: SBS XDR L");
			eyeXdr[1] = ShadeRender.texture(format, w, h, false, "mcopt shade: SBS XDR R");
			eyeXdrW = w;
			eyeXdrH = h;
			eyeXdrFormat = format;
		}
		MetalBridge.blitTextureToTexture(enc, srcTex, eyeXdr[currentEye], 0, w, h);
		eyeXdrValid[currentEye] = true;
		eyeXdrFull = fullScene;
	}

	/** Copies the finished eyeTarget color texture into eyeColor[eye]. */
	public static void finishEye(int eye, RenderTarget target) {
		Object encoder = metalEncoder();
		if (encoder == null) return;
		GpuTexture color = target.getColorTexture();
		if (color == null) return;
		MetalBridge.flushClear(encoder, color);
		int w = color.getWidth(0), h = color.getHeight(0);
		if (eyeColor[0] == 0 || w != eyeTexW || h != eyeTexH) {
			retire(eyeColor[0]);
			retire(eyeColor[1]);
			eyeColor[0] = ShadeRender.texture(ShadeRender.RGBA8, w, h, false, "mcopt shade: SBS eye L");
			eyeColor[1] = ShadeRender.texture(ShadeRender.RGBA8, w, h, false, "mcopt shade: SBS eye R");
			eyeTexW = w;
			eyeTexH = h;
		}
		MetalBridge.blitTextureToTexture(MetalBridge.enc(encoder), MetalBridge.textureHandle(color), eyeColor[eye], 0, w, h);
	}

	public static void endWorld() {
		currentEye = -1;
		activeEyeTarget = null;
	}

	/**
	 * Composes Left + Right world eyes (and XDR if active) into mainTarget. Called before GUI when Stereo HUD is off, or as
	 * the first step of {@link #composeFinal} when Stereo HUD is on.
	 */
	public static void composeWorld(RenderTarget mainTarget) {
		if (!frameWorldRendered || eyeColor[0] == 0 || eyeColor[1] == 0) return;
		Object encoder = metalEncoder();
		if (encoder == null || !ensurePipelines()) return;
		GpuTexture mainColor = mainTarget.getColorTexture();
		if (mainColor == null) return;
		long enc = MetalBridge.enc(encoder);
		long mainHandle = MetalBridge.textureHandle(mainColor);
		MetalBridge.dropPendingClear(encoder, mainColor);
		TMP2[0] = eyeColor[0];
		TMP2[1] = eyeColor[1];
		ShadeRender.passPlain(enc, psoWorld, mainHandle, ShadeRender.DONT_CARE, TMP2, null, false, "mcopt shade: SBS world");
		composeXdr(enc, mainColor.getWidth(0), mainColor.getHeight(0), mainHandle);
	}

	/**
	 * Composes the final SBS frame into mainTarget after guiRenderer.render() has drawn into guiTarget.
	 */
	public static void composeFinal(RenderTarget mainTarget, RenderTarget guiTarget, boolean hasWorld) {
		Object encoder = metalEncoder();
		if (encoder == null || !ensurePipelines()) return;
		GpuTexture mainColor = mainTarget.getColorTexture();
		GpuTexture guiColor = guiTarget.getColorTexture();
		if (mainColor == null || guiColor == null) return;
		long enc = MetalBridge.enc(encoder);
		long mainHandle = MetalBridge.textureHandle(mainColor);
		MetalBridge.flushClear(encoder, guiColor);
		MetalBridge.dropPendingClear(encoder, mainColor);

		boolean worldValid = hasWorld && frameWorldRendered && eyeColor[0] != 0 && eyeColor[1] != 0;
		if (worldValid) {
			TMP2[0] = eyeColor[0];
			TMP2[1] = eyeColor[1];
			ShadeRender.passPlain(enc, psoWorld, mainHandle, ShadeRender.DONT_CARE, TMP2, null, false, "mcopt shade: SBS world");
			composeXdr(enc, mainColor.getWidth(0), mainColor.getHeight(0), mainHandle);
		}
		float shift = hudDepth() * MAX_HUD_SHIFT;
		float swapSign = swapEyes() ? -1f : 1f;
		float cursorScale = 0f, cursorU = -1f, cursorV = -1f;
		int guiW = guiTarget.width, guiH = guiTarget.height;
		if (frameShowCursor) {
			Minecraft mc = Minecraft.getInstance();
			Window win = mc != null ? mc.getWindow() : null;
			if (win != null && mc.mouseHandler != null && !mc.mouseHandler.isMouseGrabbed()) {
				int guiScale = Math.max(1, win.getGuiScale());
				cursorU = (float) (mc.mouseHandler.getScaledXPos(win) * guiScale / (double) Math.max(1, guiW));
				cursorV = (float) (mc.mouseHandler.getScaledYPos(win) * guiScale / (double) Math.max(1, guiH));
				cursorScale = Math.clamp((float) guiH / (float) Math.max(1, win.getScreenHeight()), 1f, 4f);
			}
		}
		HUD_PARAMS.clear();
		HUD_PARAMS.putFloat(shift).putFloat(swapSign).putFloat(worldValid ? 0f : 1f).putFloat(cursorScale);
		HUD_PARAMS.putFloat(cursorU).putFloat(cursorV).putFloat(guiW).putFloat(guiH).flip();
		TMP1[0] = MetalBridge.textureHandle(guiColor);
		ShadeRender.passPlain(enc, worldValid ? psoHudBlend : psoHudOpaque, mainHandle,
			worldValid ? ShadeRender.LOAD : ShadeRender.DONT_CARE, TMP1, HUD_PARAMS, false, "mcopt shade: SBS HUD");
	}

	private static void composeXdr(long enc, int winW, int winH, long mainHandle) {
		if (!eyeXdrValid[0] || !eyeXdrValid[1] || eyeXdr[0] == 0 || eyeXdr[1] == 0) return;
		if (!mcopt.metal.shade.dims.ShadeXdr.active()) return;
		long pso = eyeXdrFormat == ShadeRender.RGBA16F ? psoXdrRgba16 : psoXdrRg11;
		if (pso == 0) return;
		int xw = eyeXdrW * 2, xh = eyeXdrH;
		// Full-scene HDR expects sbsXdr sized to match or scale cleanly; using 2 * eyeXdrW preserves full per-eye detail
		if (eyeXdrFull) {
			xw = winW;
			xh = winH;
		}
		if (sbsXdr == 0 || xw != sbsXdrW || xh != sbsXdrH || eyeXdrFormat != sbsXdrFormat) {
			retire(sbsXdr);
			sbsXdr = ShadeRender.texture(eyeXdrFormat, xw, xh, false, "mcopt shade: SBS XDR");
			sbsXdrW = xw;
			sbsXdrH = xh;
			sbsXdrFormat = eyeXdrFormat;
		}
		TMP2[0] = eyeXdr[0];
		TMP2[1] = eyeXdr[1];
		ShadeRender.passPlain(enc, pso, sbsXdr, ShadeRender.DONT_CARE, TMP2, null, false, "mcopt shade: SBS XDR");
		if (eyeXdrFull) {
			mcopt.metal.shade.dims.ShadeXdr.fullFrame(enc, sbsXdr, mainHandle);
		} else {
			mcopt.metal.shade.dims.ShadeXdr.setFrame(enc, sbsXdr);
		}
	}

	private static boolean ensurePipelines() {
		if (psoWorld != 0) return true;
		if (composeFailed || !ShadeRender.ready()) return false;
		try {
			long t0 = ShadeCompile.now();
			lib = ShadeRender.library(ShadeMsl.resource("sbs.metal"));
			psoWorld = ShadeRender.pipeline(lib, "sbs_vs", "sbs_world_fs", ShadeRender.RGBA8, ShadeRender.BLEND_NONE);
			psoHudBlend = ShadeRender.pipeline(lib, "sbs_vs", "sbs_hud_fs", ShadeRender.RGBA8, ShadeRender.BLEND_PREMULTIPLIED);
			psoHudOpaque = ShadeRender.pipeline(lib, "sbs_vs", "sbs_hud_fs", ShadeRender.RGBA8, ShadeRender.BLEND_NONE);
			psoXdrRg11 = ShadeRender.pipeline(lib, "sbs_vs", "sbs_xdr_fs", ShadeRender.RG11B10F, ShadeRender.BLEND_NONE);
			psoXdrRgba16 = ShadeRender.pipeline(lib, "sbs_vs", "sbs_xdr_fs", ShadeRender.RGBA16F, ShadeRender.BLEND_NONE);
			ShadeCompile.setup("3D SBS", t0);
			return true;
		} catch (Throwable t) {
			composeFailed = true;
			System.out.println("[mcopt] shade: 3D SBS pipeline setup failed: " + t);
			t.printStackTrace();
			return false;
		}
	}

	private static @Nullable Object metalEncoder() {
		var device = RenderSystem.tryGetDevice();
		if (device == null) return null;
		return MetalBridge.encoder(((FrontendCommandEncoder) device.createCommandEncoder()).backend());
	}

	private static void retire(long tex) {
		if (tex != 0) retired.add(new long[] {tex, frameSeq + 8});
	}

	private static void retireAll() {
		retire(eyeColor[0]);
		retire(eyeColor[1]);
		eyeColor[0] = eyeColor[1] = 0;
		eyeTexW = eyeTexH = 0;
		retire(eyeXdr[0]);
		retire(eyeXdr[1]);
		retire(sbsXdr);
		eyeXdr[0] = eyeXdr[1] = sbsXdr = 0;
		eyeXdrW = eyeXdrH = sbsXdrW = sbsXdrH = 0;
	}

	private static void releaseRetired() {
		retired.removeIf(r -> {
			if (r[1] > frameSeq) return false;
			MetalBridge.release(r[0]);
			return true;
		});
	}
}
