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

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import mcopt.metal.MetalBridge;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

/**
 * 3DoF head-tracking state for VITURE XR glasses (targeting VITURE Pro 2 XR via native IOHIDManager in {@code mcviture.m}).
 *
 * <p>The native driver streams 200 Hz hardware-fused unit quaternions {@code (w, x, y, z)} in OpenGL right-handed
 * coordinates ({@code +X} right, {@code +Y} up, {@code -Z} forward) representing head-to-world orientation. This class
 * maintains a gravity-leveled anchor pose {@code qRef} (auto-centered on first sample or reconnect, and recentered on
 * {@code Ctrl+Option+Cmd+R}) and exposes the relative head-to-anchor rotation matrix {@code R_head = mat3(qRef^-1 * qCur)}
 * for ray-plane virtual viewport projection.
 */
public final class ShadeStereoXr {
	private static boolean bound, bindFailed, running;
	private static @Nullable MethodHandle fnStart, fnStop, fnPoll;
	private static @Nullable MemorySegment quatBuf, epochBuf;

	private static boolean hasPose, hasRef, recenterPending;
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
		try {
			SymbolLookup lib = MetalBridge.library();
			Linker linker = Linker.nativeLinker();
			fnStart = linker.downcallHandle(lib.find("mc_xr_start").orElseThrow(), FunctionDescriptor.ofVoid());
			fnStop = linker.downcallHandle(lib.find("mc_xr_stop").orElseThrow(), FunctionDescriptor.ofVoid());
			fnPoll = linker.downcallHandle(lib.find("mc_xr_poll").orElseThrow(),
				FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG));
			Arena arena = Arena.global();
			quatBuf = arena.allocate(JAVA_FLOAT, 4);
			epochBuf = arena.allocate(JAVA_INT, 1);
			bound = true;
			return true;
		} catch (Throwable t) {
			bindFailed = true;
			System.out.println("[mcopt] shade: XR 3DoF native binding unavailable: " + t);
			return false;
		}
	}

	/** Starts or stops the background HID tracker to match whether the anchored 3DoF viewport is active. */
	public static void setEnabled(boolean enable) {
		if (enable == running) return;
		if (enable) {
			if (!ensureBound() || fnStart == null) return;
			hasPose = false;
			hasRef = false;
			recenterPending = false;
			lastEpoch = -1;
			headRot.identity();
			try {
				fnStart.invokeExact();
				running = true;
			} catch (Throwable t) {
				System.out.println("[mcopt] shade: mc_xr_start failed: " + t);
			}
		} else {
			stop();
		}
	}

	/** Stops the background HID tracker cleanly (also called on window close). */
	public static void stop() {
		if (!running) return;
		running = false;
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

	/** Requests a view recenter (Ctrl+Option+Command+R); snaps immediately if a pose is available. */
	public static void recenter() {
		if (hasPose) {
			captureGravityLeveledRef();
			recenterPending = false;
		} else {
			recenterPending = true;
		}
	}

	/** Polls the latest 3DoF quaternion once per frame and updates {@link #headRotation()}. */
	public static void updateFrame() {
		if (!running || fnPoll == null || quatBuf == null || epochBuf == null) {
			headRot.identity();
			return;
		}
		int ok;
		try {
			ok = (int) fnPoll.invokeExact(quatBuf.address(), epochBuf.address());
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
		return running && hasPose;
	}

	/** Latest 3x3 head-to-anchor rotation matrix (identity when no glasses are connected). */
	public static Matrix3f headRotation() {
		return headRot;
	}
}
