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

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import mcopt.metal.MetalBridge;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

/**
 * 3DoF head-tracking state for VITURE XR glasses, backed by the official VITURE XR Glasses SDK ({@code libglasses.dylib})
 * loaded dynamically by {@code mcviture.m}.
 *
 * <p>Supports all glasses in the SDK (Gen1: One/Lite/Pro/Luma/Luma Pro/Luma Cyber; Gen2: Pro 2/Beast/Phantom Beast;
 * Carina: Luma Ultra in 3DoF mode). An always-on zero-CPU IOKit USB monitor detects attach/detach immediately so 3DoF
 * anchoring can grey out when glasses are absent and restore automatically the moment glasses connect.
 */
public final class ShadeStereoXr {
	private static final String[] SDK_LIBS = {"libglasses.dylib", "libusb-1.0.0.dylib", "libcarina_vio.dylib"};

	private static final Object INIT_LOCK = new Object();
	private static volatile boolean monitorRequested, monitorReady, initFailed, shutdown;
	private static volatile boolean wantTracking;
	private static boolean bound, bindFailed;
	private static @Nullable MethodHandle fnInit, fnSetTracking, fnStop, fnIsDevicePresent, fnDeviceName, fnPoll;
	private static @Nullable MemorySegment quatBuf, epochBuf, nameBuf;

	private static boolean trackingActive, hasPose, hasRef, recenterPending;
	private static int lastEpoch = -1;
	private static final Quaternionf qCur = new Quaternionf();
	private static final Quaternionf qRef = new Quaternionf();
	private static final Quaternionf qRel = new Quaternionf();
	private static final Matrix3f headRot = new Matrix3f();
	private static final Matrix3f refMat = new Matrix3f();
	private static final Vector3f tmpFwd = new Vector3f();
	private static final Vector3f tmpRight = new Vector3f();
	private static final Vector3f tmpUp = new Vector3f();

	private ShadeStereoXr() {
	}

	private static boolean ensureBound() {
		if (bound) return true;
		if (bindFailed) return false;
		synchronized (INIT_LOCK) {
			if (bound) return true;
			if (bindFailed) return false;
			try {
				SymbolLookup lib = MetalBridge.library();
				Linker linker = Linker.nativeLinker();
				fnInit = linker.downcallHandle(lib.find("mc_xr_init").orElseThrow(),
					FunctionDescriptor.of(JAVA_INT, JAVA_LONG));
				fnSetTracking = linker.downcallHandle(lib.find("mc_xr_set_tracking").orElseThrow(),
					FunctionDescriptor.ofVoid(JAVA_INT));
				fnStop = linker.downcallHandle(lib.find("mc_xr_stop").orElseThrow(),
					FunctionDescriptor.ofVoid());
				fnIsDevicePresent = linker.downcallHandle(lib.find("mc_xr_is_device_present").orElseThrow(),
					FunctionDescriptor.of(JAVA_INT));
				fnDeviceName = linker.downcallHandle(lib.find("mc_xr_device_name").orElseThrow(),
					FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT));
				fnPoll = linker.downcallHandle(lib.find("mc_xr_poll").orElseThrow(),
					FunctionDescriptor.of(JAVA_INT, JAVA_FLOAT, JAVA_LONG, JAVA_LONG));
				Arena arena = Arena.global();
				quatBuf = arena.allocate(JAVA_FLOAT, 4);
				epochBuf = arena.allocate(JAVA_INT, 1);
				nameBuf = arena.allocate(JAVA_BYTE, 64);
				bound = true;
				return true;
			} catch (Throwable t) {
				bindFailed = true;
				System.out.println("[mcopt] shade: XR 3DoF native binding unavailable: " + t);
				return false;
			}
		}
	}

	/** Starts the lightweight IOKit USB hotplug monitor once on a background daemon thread (non-blocking). */
	public static void ensureMonitorStarted() {
		if (monitorRequested || initFailed || shutdown) return;
		synchronized (INIT_LOCK) {
			if (monitorRequested || initFailed || shutdown) return;
			if (!ensureBound()) {
				initFailed = true;
				return;
			}
			monitorRequested = true;
			Thread t = new Thread(ShadeStereoXr::initSdkAsync, "mcopt-viture-init");
			t.setDaemon(true);
			t.start();
		}
	}

	private static void initSdkAsync() {
		try {
			Path sdkDir = resolveSdkDir();
			if (sdkDir == null || shutdown) {
				initFailed = true;
				return;
			}
			int ok;
			try (Arena a = Arena.ofConfined()) {
				MemorySegment pathSeg = a.allocateFrom(sdkDir.toAbsolutePath().toString(), StandardCharsets.UTF_8);
				synchronized (INIT_LOCK) {
					if (shutdown || fnInit == null) return;
					ok = (int) fnInit.invokeExact(pathSeg.address());
				}
			}
			if (ok != 0) {
				synchronized (INIT_LOCK) {
					if (shutdown) {
						if (fnStop != null) fnStop.invokeExact();
						return;
					}
					monitorReady = true;
					if (wantTracking && fnSetTracking != null) {
						fnSetTracking.invokeExact(1);
					}
				}
			} else {
				initFailed = true;
			}
		} catch (Throwable t) {
			initFailed = true;
			System.out.println("[mcopt] shade: VITURE SDK init failed: " + t);
		}
	}

	private static @Nullable Path resolveSdkDir() throws IOException {
		String override = System.getProperty("mcopt.shade.viture.sdkDir");
		if (override != null && !override.isBlank()) {
			Path p = Path.of(override.trim());
			if (Files.isRegularFile(p.resolve("libglasses.dylib"))) return p;
		}
		Path dir = Files.createTempDirectory("mcopt-viture");
		// deleteOnExit runs in reverse order: register dir first, then files inside it.
		dir.toFile().deleteOnExit();
		boolean extractedCore = false;
		for (String name : SDK_LIBS) {
			try (InputStream in = ShadeStereoXr.class.getResourceAsStream("/natives/viture/" + name)) {
				if (in == null) continue;
				Path dst = dir.resolve(name);
				Files.copy(in, dst, StandardCopyOption.REPLACE_EXISTING);
				dst.toFile().deleteOnExit();
				if ("libglasses.dylib".equals(name)) extractedCore = true;
			}
		}
		return extractedCore ? dir : null;
	}

	/** True when any supported VITURE XR glasses are currently attached over USB. */
	public static boolean devicePresent() {
		ensureMonitorStarted();
		if (!monitorReady || fnIsDevicePresent == null) return false;
		try {
			return (int) fnIsDevicePresent.invokeExact() != 0;
		} catch (Throwable t) {
			return false;
		}
	}

	/** Market name of the detected VITURE glasses (e.g. "Pro 2", "Luma Ultra"), or empty string if none. */
	public static String deviceName() {
		if (!monitorReady || fnDeviceName == null || nameBuf == null) return "";
		try {
			int n = (int) fnDeviceName.invokeExact(nameBuf.address(), 64);
			if (n <= 0) return "";
			byte[] bytes = new byte[n];
			MemorySegment.copy(nameBuf, JAVA_BYTE, 0, bytes, 0, n);
			return new String(bytes, StandardCharsets.UTF_8);
		} catch (Throwable t) {
			return "";
		}
	}

	/** Enables or disables active 3DoF IMU streaming while keeping the USB hotplug monitor running. */
	public static void setEnabled(boolean enable) {
		ensureMonitorStarted();
		wantTracking = enable;
		if (enable == trackingActive) return;
		trackingActive = enable;
		if (enable) {
			hasPose = false;
			hasRef = false;
			recenterPending = false;
			lastEpoch = -1;
			headRot.identity();
		} else {
			hasPose = false;
			hasRef = false;
			recenterPending = false;
			headRot.identity();
		}
		if (monitorReady && fnSetTracking != null) {
			try {
				fnSetTracking.invokeExact(enable ? 1 : 0);
			} catch (Throwable t) {
				System.out.println("[mcopt] shade: mc_xr_set_tracking failed: " + t);
			}
		}
	}

	/** Stops both 3DoF tracking and the USB hotplug monitor cleanly (called on window close). */
	public static void stop() {
		synchronized (INIT_LOCK) {
			shutdown = true;
			wantTracking = false;
			trackingActive = false;
			monitorReady = false;
			hasPose = false;
			hasRef = false;
			recenterPending = false;
			headRot.identity();
			if (fnStop != null) {
				try {
					fnStop.invokeExact();
				} catch (Throwable t) {
					System.out.println("[mcopt] shade: mc_xr_stop failed: " + t);
				}
			}
		}
	}

	/** Requests a view recenter; snaps immediately if a pose is available. */
	public static void recenter() {
		if (hasPose) {
			captureGravityLeveledRef();
			recenterPending = false;
		} else {
			recenterPending = true;
		}
	}

	/**
	 * Polls the latest predicted 3DoF quaternion and updates {@link #headRotation()}.
	 *
	 * @param frameDtSec smoothed frame duration in seconds, used to size motion-to-photon prediction lead time
	 */
	public static void updateFrame(float frameDtSec) {
		if (!trackingActive || !monitorReady || fnPoll == null || quatBuf == null || epochBuf == null) {
			headRot.identity();
			return;
		}
		float leadSec = computeLeadSec(frameDtSec);
		int ok;
		try {
			ok = (int) fnPoll.invokeExact(leadSec, quatBuf.address(), epochBuf.address());
		} catch (Throwable t) {
			headRot.identity();
			return;
		}
		if (ok == 0) {
			hasPose = false;
			headRot.identity();
			return;
		}
		float w = quatBuf.getAtIndex(JAVA_FLOAT, 0);
		float x = quatBuf.getAtIndex(JAVA_FLOAT, 1);
		float y = quatBuf.getAtIndex(JAVA_FLOAT, 2);
		float z = quatBuf.getAtIndex(JAVA_FLOAT, 3);
		int epoch = epochBuf.get(JAVA_INT, 0);
		qCur.set(x, y, z, w).normalize();
		hasPose = true;
		if (!hasRef || epoch != lastEpoch || recenterPending) {
			lastEpoch = epoch;
			captureGravityLeveledRef();
			recenterPending = false;
		}
		qRef.conjugate(qRel).mul(qCur).normalize();
		headRot.set(qRel);
	}

	private static float computeLeadSec(float frameDtSec) {
		// Optional manual override (-Dmcopt.shade.stereo.predictMs=25); negative = adaptive (~1.5 frames + 6 ms scanout).
		float overrideMs = Live.f("mcopt.shade.stereo.predictMs", -1f, -1f, 50f);
		if (overrideMs >= 0f) return overrideMs * 0.001f;
		float dt = (Float.isFinite(frameDtSec) && frameDtSec > 0.002f && frameDtSec < 0.1f) ? frameDtSec : (1f / 60f);
		return Math.clamp(dt * 1.5f + 0.006f, 0.012f, 0.036f);
	}

	/**
	 * Builds a gravity-leveled anchor quaternion facing the head's current gaze direction so the virtual screen stays
	 * horizontally level with the real room even if the user's head is slightly tilted during recenter.
	 */
	private static void captureGravityLeveledRef() {
		tmpFwd.set(0f, 0f, -1f);
		qCur.transform(tmpFwd).normalize();
		if (Math.abs(tmpFwd.y) < 0.99f) {
			tmpRight.set(tmpFwd).cross(0f, 1f, 0f).normalize();
			tmpUp.set(tmpRight).cross(tmpFwd).normalize();
			refMat.set(
				tmpRight.x, tmpRight.y, tmpRight.z,
				tmpUp.x, tmpUp.y, tmpUp.z,
				-tmpFwd.x, -tmpFwd.y, -tmpFwd.z
			);
			qRef.setFromNormalized(refMat).normalize();
		} else {
			qRef.set(qCur);
		}
		hasRef = true;
	}

	/** True when VITURE glasses are connected and streaming valid 3DoF orientation. */
	public static boolean connected() {
		return trackingActive && hasPose;
	}

	/** Latest 3x3 head-to-anchor rotation matrix (identity when no glasses are connected). */
	public static Matrix3f headRotation() {
		return headRot;
	}
}
