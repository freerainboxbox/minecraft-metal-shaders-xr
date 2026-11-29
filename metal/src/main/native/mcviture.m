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
// Native macOS IOHIDManager 3DoF IMU reader for VITURE XR glasses (targeting VITURE Pro 2 XR, VID 0x35CA PID 0x1301,
// plus other Gen2 V2-protocol VITURE glasses). Runs on a lightweight background CFRunLoop thread, supports hot-plug,
// and exposes the latest hardware-fused unit quaternion (w, x, y, z) in OpenGL right-handed coordinates (+X right,
// +Y up, -Z forward).
#import <CoreFoundation/CoreFoundation.h>
#import <IOKit/hid/IOHIDManager.h>
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>

#define VITURE_VID 0x35CA
#define VITURE_USAGE_PAGE 0xFF00
#define VITURE_REPORT_SIZE 64

// V2 protocol IMU control (0x0301) and fused pose packet (0x0308).
#define VITURE_V2_CMD_IMU_CTRL 0x0301
#define VITURE_V2_MSG_IMU_POSE 0x0308

static pthread_mutex_t g_xr_ctl_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_xr_pose_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_t g_xr_thread;
static atomic_int g_xr_running = 0;
static CFRunLoopRef g_xr_runloop = NULL;
static IOHIDDeviceRef g_xr_dev = NULL;
static uint8_t g_xr_inbuf[VITURE_REPORT_SIZE];

static float g_xr_quat[4] = {1.0f, 0.0f, 0.0f, 0.0f};
static int g_xr_connected = 0;
static int g_xr_has_sample = 0;
static uint32_t g_xr_epoch = 0;  // increments on every new device connection so Java auto-recenters

static int is_v2_pid(int pid) {
	return pid == 0x1301 || pid == 0x1201 || pid == 0x1211 || pid == 0x1221;
}

static int device_int_prop(IOHIDDeviceRef dev, CFStringRef key) {
	CFTypeRef ref = IOHIDDeviceGetProperty(dev, key);
	if (!ref || CFGetTypeID(ref) != CFNumberGetTypeID()) return 0;
	int v = 0;
	CFNumberGetValue((CFNumberRef)ref, kCFNumberIntType, &v);
	return v;
}

static void send_v2_imu_cmd(IOHIDDeviceRef dev, uint8_t mode, uint8_t freq) {
	if (!dev) return;
	uint8_t pkt[VITURE_REPORT_SIZE];
	memset(pkt, 0, sizeof(pkt));
	uint16_t msgId = VITURE_V2_CMD_IMU_CTRL;
	uint16_t payloadLen = 2;
	uint16_t checksum = (uint16_t)(mode + freq);
	pkt[0] = 0x10;
	pkt[1] = 0x00;
	pkt[2] = (uint8_t)(msgId & 0xFF);
	pkt[3] = (uint8_t)((msgId >> 8) & 0xFF);
	pkt[4] = (uint8_t)(payloadLen & 0xFF);
	pkt[5] = (uint8_t)((payloadLen >> 8) & 0xFF);
	pkt[6] = (uint8_t)(checksum & 0xFF);
	pkt[7] = (uint8_t)((checksum >> 8) & 0xFF);
	pkt[8] = mode;
	pkt[9] = freq;
	IOHIDDeviceSetReport(dev, kIOHIDReportTypeOutput, 0, pkt, sizeof(pkt));
}

static void on_hid_report(void *ctx, IOReturn res, void *sender, IOHIDReportType type,
                          uint32_t reportID, uint8_t *report, CFIndex len) {
	(void)ctx;
	(void)sender;
	(void)type;
	(void)reportID;
	if (res != kIOReturnSuccess || !report || len < 32) return;
	uint8_t b0 = report[0];
	if ((b0 & 0xF0) == 0 || b0 > 0xEF) return;
	uint16_t msgId = (uint16_t)(report[2] | ((uint16_t)report[3] << 8));
	if ((msgId & 0x0FFF) != VITURE_V2_MSG_IMU_POSE) return;
	uint16_t plen = (uint16_t)(report[4] | ((uint16_t)report[5] << 8));
	if (plen < 24 || (CFIndex)(8 + plen) > len) return;
	uint16_t expected = (uint16_t)(report[6] | ((uint16_t)report[7] << 8));
	uint16_t sum = 0;
	for (uint16_t i = 0; i < plen; i++) sum = (uint16_t)(sum + report[8 + i]);
	if (sum != expected) return;

	float q[4];
	memcpy(q, report + 16, 16);
	float n2 = q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3];
	if (!isfinite(n2) || n2 < 0.25f || n2 > 4.0f) return;
	float inv = 1.0f / sqrtf(n2);

	pthread_mutex_lock(&g_xr_pose_lock);
	g_xr_quat[0] = q[0] * inv;
	g_xr_quat[1] = q[1] * inv;
	g_xr_quat[2] = q[2] * inv;
	g_xr_quat[3] = q[3] * inv;
	g_xr_has_sample = 1;
	pthread_mutex_unlock(&g_xr_pose_lock);
}

static void on_device_matched(void *ctx, IOReturn res, void *sender, IOHIDDeviceRef dev) {
	(void)ctx;
	(void)sender;
	if (res != kIOReturnSuccess || !dev) return;
	int pid = device_int_prop(dev, CFSTR(kIOHIDProductIDKey));
	if (!is_v2_pid(pid)) return;
	int usagePage = device_int_prop(dev, CFSTR(kIOHIDPrimaryUsagePageKey));
	if (usagePage != 0 && usagePage != VITURE_USAGE_PAGE) return;
	if (g_xr_dev != NULL) return;

	g_xr_dev = dev;
	CFRetain(g_xr_dev);
	pthread_mutex_lock(&g_xr_pose_lock);
	g_xr_connected = 1;
	g_xr_has_sample = 0;
	g_xr_epoch++;
	pthread_mutex_unlock(&g_xr_pose_lock);

	IOHIDDeviceRegisterInputReportCallback(g_xr_dev, g_xr_inbuf, sizeof(g_xr_inbuf), on_hid_report, NULL);
	// Enable hardware-fused 3DoF pose streaming (mode=1: pose, freq=3: 200 Hz).
	send_v2_imu_cmd(g_xr_dev, 1, 3);
}

static void on_device_removed(void *ctx, IOReturn res, void *sender, IOHIDDeviceRef dev) {
	(void)ctx;
	(void)res;
	(void)sender;
	if (!dev || dev != g_xr_dev) return;
	IOHIDDeviceRegisterInputReportCallback(g_xr_dev, g_xr_inbuf, sizeof(g_xr_inbuf), NULL, NULL);
	CFRelease(g_xr_dev);
	g_xr_dev = NULL;
	pthread_mutex_lock(&g_xr_pose_lock);
	g_xr_connected = 0;
	g_xr_has_sample = 0;
	pthread_mutex_unlock(&g_xr_pose_lock);
}

static void *xr_thread_main(void *arg) {
	(void)arg;
	CFRunLoopRef rl = CFRunLoopGetCurrent();
	pthread_mutex_lock(&g_xr_ctl_lock);
	g_xr_runloop = rl;
	CFRetain(g_xr_runloop);
	int still_running = atomic_load(&g_xr_running);
	pthread_mutex_unlock(&g_xr_ctl_lock);

	if (still_running) {
		IOHIDManagerRef mgr = IOHIDManagerCreate(kCFAllocatorDefault, kIOHIDOptionsTypeNone);
		if (mgr) {
			int vid = VITURE_VID;
			CFNumberRef vidNum = CFNumberCreate(kCFAllocatorDefault, kCFNumberIntType, &vid);
			const void *keys[] = {CFSTR(kIOHIDVendorIDKey)};
			const void *vals[] = {vidNum};
			CFDictionaryRef match = CFDictionaryCreate(kCFAllocatorDefault, keys, vals, 1,
				&kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
			IOHIDManagerSetDeviceMatching(mgr, match);
			IOHIDManagerRegisterDeviceMatchingCallback(mgr, on_device_matched, NULL);
			IOHIDManagerRegisterDeviceRemovalCallback(mgr, on_device_removed, NULL);
			IOHIDManagerScheduleWithRunLoop(mgr, rl, kCFRunLoopDefaultMode);
			if (IOHIDManagerOpen(mgr, kIOHIDOptionsTypeNone) == kIOReturnSuccess) {
				while (atomic_load(&g_xr_running)) {
					CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.2, false);
				}
			}
			if (g_xr_dev) {
				send_v2_imu_cmd(g_xr_dev, 0, 0);
				IOHIDDeviceRegisterInputReportCallback(g_xr_dev, g_xr_inbuf, sizeof(g_xr_inbuf), NULL, NULL);
				CFRelease(g_xr_dev);
				g_xr_dev = NULL;
			}
			IOHIDManagerUnscheduleFromRunLoop(mgr, rl, kCFRunLoopDefaultMode);
			IOHIDManagerClose(mgr, kIOHIDOptionsTypeNone);
			CFRelease(match);
			CFRelease(vidNum);
			CFRelease(mgr);
		}
	}

	pthread_mutex_lock(&g_xr_pose_lock);
	g_xr_connected = 0;
	g_xr_has_sample = 0;
	pthread_mutex_unlock(&g_xr_pose_lock);

	pthread_mutex_lock(&g_xr_ctl_lock);
	if (g_xr_runloop) {
		CFRelease(g_xr_runloop);
		g_xr_runloop = NULL;
	}
	pthread_mutex_unlock(&g_xr_ctl_lock);
	return NULL;
}

void mc_xr_start(void) {
	pthread_mutex_lock(&g_xr_ctl_lock);
	if (!atomic_load(&g_xr_running)) {
		atomic_store(&g_xr_running, 1);
		if (pthread_create(&g_xr_thread, NULL, xr_thread_main, NULL) != 0) {
			atomic_store(&g_xr_running, 0);
		}
	}
	pthread_mutex_unlock(&g_xr_ctl_lock);
}

void mc_xr_stop(void) {
	pthread_t thr;
	int join = 0;
	pthread_mutex_lock(&g_xr_ctl_lock);
	if (atomic_load(&g_xr_running)) {
		atomic_store(&g_xr_running, 0);
		thr = g_xr_thread;
		join = 1;
		if (g_xr_runloop) CFRunLoopStop(g_xr_runloop);
	}
	pthread_mutex_unlock(&g_xr_ctl_lock);
	if (join) pthread_join(thr, NULL);
}

// Writes latest unit quaternion (w, x, y, z) to out_quat4 and current device epoch to out_epoch.
// Returns 1 if a Viture device is connected and has reported at least one pose, 0 otherwise.
int mc_xr_poll(float *out_quat4, int *out_epoch) {
	int ok = 0;
	pthread_mutex_lock(&g_xr_pose_lock);
	if (g_xr_connected && g_xr_has_sample) {
		if (out_quat4) {
			out_quat4[0] = g_xr_quat[0];
			out_quat4[1] = g_xr_quat[1];
			out_quat4[2] = g_xr_quat[2];
			out_quat4[3] = g_xr_quat[3];
		}
		if (out_epoch) *out_epoch = (int)g_xr_epoch;
		ok = 1;
	}
	pthread_mutex_unlock(&g_xr_pose_lock);
	return ok;
}
