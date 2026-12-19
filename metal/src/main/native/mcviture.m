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
// Native macOS 3DoF IMU driver backed by the VITURE XR Glasses SDK (libglasses.dylib loaded dynamically via dlopen).
// Supports all VITURE device families in the SDK:
//   - Gen1 (One, Lite, Pro, Luma, Luma Pro, Luma Cyber): pose callbacks (NWU -> OpenGL)
//   - Gen2 (Pro 2, Beast, Phantom Beast): pose callbacks (verified OpenGL quaternion / NWU Euler fallback)
//   - Carina (Luma Ultra): 3DoF mode polling via xr_device_provider_get_gl_pose_carina (OpenGL coordinates)
// Uses IOKit USB attach/detach notifications for zero-CPU hotplug detection, selecting the first valid VITURE device,
// and applies online ZUPT yaw-drift rejection, adaptive 1-Euro filtering, sample-age interpolation, and speed-ramped
// forward prediction to minimize motion-to-photon latency and judder.
#import <CoreFoundation/CoreFoundation.h>
#import <IOKit/IOKitLib.h>
#import <IOKit/usb/IOUSBLib.h>
#include <dlfcn.h>
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#define VITURE_VID 0x35CA

#define XR_DEVICE_TYPE_VITURE_GEN1   0
#define XR_DEVICE_TYPE_VITURE_GEN2   1
#define XR_DEVICE_TYPE_VITURE_CARINA 2

#define VITURE_IMU_MODE_POSE 1
#define VITURE_IMU_FREQ_LOW  0
#define VITURE_IMU_FREQ_HIGH 4

#define VITURE_SUCCESS 0

typedef void *XRDeviceProviderHandle;
typedef void (*VitureImuPoseCallback)(float *data, uint64_t timestamp);

typedef XRDeviceProviderHandle (*fn_create_t)(int product_id);
typedef int  (*fn_initialize_t)(XRDeviceProviderHandle handle, const char *custom_config, const char *cache_file_dir);
typedef int  (*fn_start_t)(XRDeviceProviderHandle handle);
typedef int  (*fn_stop_t)(XRDeviceProviderHandle handle);
typedef int  (*fn_shutdown_t)(XRDeviceProviderHandle handle);
typedef void (*fn_destroy_t)(XRDeviceProviderHandle handle);
typedef int  (*fn_get_device_type_t)(XRDeviceProviderHandle handle);
typedef int  (*fn_is_pid_valid_t)(int product_id);
typedef int  (*fn_is_freq_supported_t)(int product_id, int imu_mode, int imu_freq);
typedef int  (*fn_get_market_name_t)(int product_id, char *market_name, int *length);
typedef void (*fn_set_log_level_t)(int level);
typedef int  (*fn_reg_imu_pose_t)(XRDeviceProviderHandle handle, VitureImuPoseCallback cb);
typedef int  (*fn_open_imu_t)(XRDeviceProviderHandle handle, uint8_t mode, uint8_t freq);
typedef int  (*fn_close_imu_t)(XRDeviceProviderHandle handle, uint8_t mode);
typedef int  (*fn_set_dof_carina_t)(XRDeviceProviderHandle handle, int is_6dof);
typedef int  (*fn_get_gl_pose_carina_t)(XRDeviceProviderHandle handle, float *pose, double predict_time, int *pose_status);

typedef struct {
	void *dl;
	fn_create_t create;
	fn_initialize_t initialize;
	fn_start_t start;
	fn_stop_t stop;
	fn_shutdown_t shutdown;
	fn_destroy_t destroy;
	fn_get_device_type_t get_device_type;
	fn_is_pid_valid_t is_pid_valid;
	fn_is_freq_supported_t is_freq_supported;
	fn_get_market_name_t get_market_name;
	fn_set_log_level_t set_log_level;
	fn_reg_imu_pose_t reg_imu_pose;
	fn_open_imu_t open_imu;
	fn_close_imu_t close_imu;
	fn_set_dof_carina_t set_dof_carina;
	fn_get_gl_pose_carina_t get_gl_pose_carina;
	int loaded;
} VitureSdk;

static VitureSdk g_sdk = {0};

// Control / monitor thread state
static pthread_mutex_t g_ctl_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_t g_monitor_thread;
static atomic_int g_monitor_running = 0;
static atomic_int g_want_tracking = 0;
static atomic_int g_present_pid = 0;
static atomic_int g_rescan_needed = 1;
static CFRunLoopRef g_runloop = NULL;
static char g_sdk_dir[1024] = {0};

// Active SDK session (owned exclusively by the monitor thread)
static XRDeviceProviderHandle g_handle = NULL;
static int g_active_pid = 0;
static int g_active_type = -1;
static pthread_t g_carina_thread;
static atomic_int g_carina_running = 0;
static uint64_t g_last_fail_ns = 0;

// Shared pose / filter / device info state
static pthread_mutex_t g_pose_lock = PTHREAD_MUTEX_INITIALIZER;
static char g_market_name[64] = {0};
static int g_has_sample = 0;
static int g_quat_verified = 0;
static uint32_t g_epoch = 0;
static uint64_t g_last_dev_ts = 0;
static uint64_t g_last_host_ns = 0;
static float g_q_raw_prev[4] = {1.0f, 0.0f, 0.0f, 0.0f};
static float g_q_filt[4] = {1.0f, 0.0f, 0.0f, 0.0f};
static float g_omega[3] = {0.0f, 0.0f, 0.0f};
static float g_omega_deriv[3] = {0.0f, 0.0f, 0.0f};
static float g_yaw_bias = 0.0f;
static double g_yaw_drift_accum = 0.0;
static float g_still_sec = 0.0f;

static uint64_t monotonic_ns(void) {
	return clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
}

static void quat_norm(float q[4]) {
	float n2 = q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3];
	if (!isfinite(n2) || n2 < 1e-12f) {
		q[0] = 1.0f; q[1] = 0.0f; q[2] = 0.0f; q[3] = 0.0f;
		return;
	}
	float inv = 1.0f / sqrtf(n2);
	q[0] *= inv; q[1] *= inv; q[2] *= inv; q[3] *= inv;
}

static void quat_mul(float out[4], const float a[4], const float b[4]) {
	float aw = a[0], ax = a[1], ay = a[2], az = a[3];
	float bw = b[0], bx = b[1], by = b[2], bz = b[3];
	out[0] = aw * bw - ax * bx - ay * by - az * bz;
	out[1] = aw * bx + ax * bw + ay * bz - az * by;
	out[2] = aw * by - ax * bz + ay * bw + az * bx;
	out[3] = aw * bz + ax * by - ay * bx + az * bw;
}

static void quat_rotate_vec(float out[3], const float q[4], const float v[3]) {
	float w = q[0], qx = q[1], qy = q[2], qz = q[3];
	float tx = 2.0f * (qy * v[2] - qz * v[1]);
	float ty = 2.0f * (qz * v[0] - qx * v[2]);
	float tz = 2.0f * (qx * v[1] - qy * v[0]);
	out[0] = v[0] + w * tx + (qy * tz - qz * ty);
	out[1] = v[1] + w * ty + (qz * tx - qx * tz);
	out[2] = v[2] + w * tz + (qx * ty - qy * tx);
}

// Converts VITURE NWU Euler angles (roll, pitch, yaw in degrees) to OpenGL right-handed Y-up unit quaternion:
// Q_GL = Q_y(+yaw) * Q_x(-pitch) * Q_z(-roll), matching the VITURE SDK demo's coordinate mapping.
static void euler_nwu_to_gl_quat(float roll_deg, float pitch_deg, float yaw_deg, float out[4]) {
	const float deg_to_half_rad = (float)(M_PI / 360.0);
	float hr = -roll_deg * deg_to_half_rad;
	float hp = -pitch_deg * deg_to_half_rad;
	float hy = yaw_deg * deg_to_half_rad;
	float cr = cosf(hr), sr = sinf(hr);
	float cp = cosf(hp), sp = sinf(hp);
	float cy = cosf(hy), sy = sinf(hy);
	float w1 = cy * cp, x1 = cy * sp, y1 = sy * cp, z1 = -sy * sp;
	out[0] = w1 * cr - z1 * sr;
	out[1] = x1 * cr + y1 * sr;
	out[2] = y1 * cr - x1 * sr;
	out[3] = z1 * cr + w1 * sr;
	quat_norm(out);
}

static float one_euro_alpha(float cutoff_hz, float dt) {
	float rc = 1.0f / (2.0f * (float)M_PI * cutoff_hz);
	return dt / (dt + rc);
}

static void reset_pose_state_locked(int bump_epoch) {
	g_has_sample = 0;
	g_quat_verified = 0;
	g_last_dev_ts = 0;
	g_last_host_ns = 0;
	g_q_raw_prev[0] = 1.0f; g_q_raw_prev[1] = g_q_raw_prev[2] = g_q_raw_prev[3] = 0.0f;
	g_q_filt[0] = 1.0f; g_q_filt[1] = g_q_filt[2] = g_q_filt[3] = 0.0f;
	g_omega[0] = g_omega[1] = g_omega[2] = 0.0f;
	g_omega_deriv[0] = g_omega_deriv[1] = g_omega_deriv[2] = 0.0f;
	g_yaw_bias = 0.0f;
	g_yaw_drift_accum = 0.0;
	g_still_sec = 0.0f;
	if (bump_epoch) g_epoch++;
}

static void ingest_pose_sample(const float q_in[4], uint64_t dev_ts_ns, int allow_zupt) {
	uint64_t host_ns = monotonic_ns();
	float q[4] = {q_in[0], q_in[1], q_in[2], q_in[3]};
	float n2 = q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3];
	if (!isfinite(n2) || n2 < 0.25f || n2 > 4.0f) return;
	quat_norm(q);

	pthread_mutex_lock(&g_pose_lock);
	if (!g_has_sample) {
		memcpy(g_q_raw_prev, q, sizeof(q));
		memcpy(g_q_filt, q, sizeof(q));
		g_omega[0] = g_omega[1] = g_omega[2] = 0.0f;
		g_omega_deriv[0] = g_omega_deriv[1] = g_omega_deriv[2] = 0.0f;
		g_last_dev_ts = dev_ts_ns;
		g_last_host_ns = host_ns;
		g_has_sample = 1;
		pthread_mutex_unlock(&g_pose_lock);
		return;
	}

	float dt = 0.0f;
	if (dev_ts_ns > g_last_dev_ts) {
		double dev_dt = (double)(dev_ts_ns - g_last_dev_ts) * 1e-9;
		if (dev_dt >= 0.0005 && dev_dt <= 0.05) dt = (float)dev_dt;
	}
	if (dt <= 0.0f) {
		double host_dt = (host_ns > g_last_host_ns) ? (double)(host_ns - g_last_host_ns) * 1e-9 : 0.005;
		if (host_dt < 0.0005) host_dt = 0.0005;
		if (host_dt > 0.05) host_dt = 0.05;
		dt = (float)host_dt;
	}

	// Keep quaternion in the same hemisphere as the previous raw sample
	float dot_prev = g_q_raw_prev[0] * q[0] + g_q_raw_prev[1] * q[1] + g_q_raw_prev[2] * q[2] + g_q_raw_prev[3] * q[3];
	if (dot_prev < 0.0f) {
		q[0] = -q[0]; q[1] = -q[1]; q[2] = -q[2]; q[3] = -q[3];
	}

	// Body-frame delta rotation: q_delta = conj(g_q_raw_prev) * q
	float q_prev_conj[4] = {g_q_raw_prev[0], -g_q_raw_prev[1], -g_q_raw_prev[2], -g_q_raw_prev[3]};
	float qd[4];
	quat_mul(qd, q_prev_conj, q);
	if (qd[0] < 0.0f) {
		qd[0] = -qd[0]; qd[1] = -qd[1]; qd[2] = -qd[2]; qd[3] = -qd[3];
	}
	float vlen = sqrtf(qd[1] * qd[1] + qd[2] * qd[2] + qd[3] * qd[3]);
	float omega_raw[3] = {0.0f, 0.0f, 0.0f};
	if (vlen > 1e-7f) {
		float angle = 2.0f * atan2f(vlen, qd[0]);
		float scale = (angle / dt) / vlen;
		omega_raw[0] = qd[1] * scale;
		omega_raw[1] = qd[2] * scale;
		omega_raw[2] = qd[3] * scale;
	}
	memcpy(g_q_raw_prev, q, sizeof(q));

	// Online ZUPT yaw-drift bias compensation for 6-axis IMU devices (Gen1/Gen2)
	float q_comp[4];
	float omega_inst[3] = {omega_raw[0], omega_raw[1], omega_raw[2]};
	if (allow_zupt) {
		float omega_world[3];
		quat_rotate_vec(omega_world, q, omega_raw);
		float tilt_spd = hypotf(omega_world[0], omega_world[2]);
		float yaw_vel = omega_world[1];
		if (tilt_spd < 0.010f && fabsf(yaw_vel) < 0.014f) {
			g_still_sec += dt;
			if (g_still_sec >= 0.45f) {
				float ab = 1.0f - expf(-dt / 3.5f);
				g_yaw_bias += (yaw_vel - g_yaw_bias) * ab;
				if (g_yaw_bias > 0.008f) g_yaw_bias = 0.008f;
				if (g_yaw_bias < -0.008f) g_yaw_bias = -0.008f;
			}
		} else {
			g_still_sec = 0.0f;
		}
		g_yaw_drift_accum += (double)g_yaw_bias * (double)dt;
		float hy = -0.5f * (float)g_yaw_drift_accum;
		float qy[4] = {cosf(hy), 0.0f, sinf(hy), 0.0f};
		quat_mul(q_comp, qy, q);
		quat_norm(q_comp);

		// Remove the estimated world-Y bias from body-frame angular velocity so prediction does not predict drift
		float q_conj[4] = {q[0], -q[1], -q[2], -q[3]};
		float bias_world[3] = {0.0f, g_yaw_bias, 0.0f};
		float bias_body[3];
		quat_rotate_vec(bias_body, q_conj, bias_world);
		omega_inst[0] -= bias_body[0];
		omega_inst[1] -= bias_body[1];
		omega_inst[2] -= bias_body[2];
	} else {
		memcpy(q_comp, q, sizeof(q_comp));
	}

	// Reject absurd single-packet angular spikes (> 25 rad/s ~ 1430 deg/s) from corrupted USB frames
	float inst_spd = sqrtf(omega_inst[0] * omega_inst[0] + omega_inst[1] * omega_inst[1] + omega_inst[2] * omega_inst[2]);
	if (inst_spd > 25.0f) {
		float s = 25.0f / inst_spd;
		omega_inst[0] *= s; omega_inst[1] *= s; omega_inst[2] *= s;
	}

	// 1-Euro adaptive low-pass filter for angular velocity
	float ad = one_euro_alpha(20.0f, dt);
	float d_mag2 = 0.0f;
	for (int i = 0; i < 3; i++) {
		float dw = (omega_inst[i] - g_omega[i]) / dt;
		g_omega_deriv[i] += (dw - g_omega_deriv[i]) * ad;
		d_mag2 += g_omega_deriv[i] * g_omega_deriv[i];
	}
	float cutoff_w = 10.0f + 1.5f * sqrtf(d_mag2);
	if (cutoff_w > 60.0f) cutoff_w = 60.0f;
	float aw = one_euro_alpha(cutoff_w, dt);
	for (int i = 0; i < 3; i++) {
		g_omega[i] += (omega_inst[i] - g_omega[i]) * aw;
	}

	// 1-Euro adaptive orientation filter: suppresses micro-jitter at rest, zero lag in motion
	float spd = sqrtf(g_omega[0] * g_omega[0] + g_omega[1] * g_omega[1] + g_omega[2] * g_omega[2]);
	float cutoff_q = 14.0f + 40.0f * spd;
	if (cutoff_q > 180.0f) cutoff_q = 180.0f;
	float aq = one_euro_alpha(cutoff_q, dt);
	float dot_f = g_q_filt[0] * q_comp[0] + g_q_filt[1] * q_comp[1] + g_q_filt[2] * q_comp[2] + g_q_filt[3] * q_comp[3];
	if (dot_f < 0.0f) {
		q_comp[0] = -q_comp[0]; q_comp[1] = -q_comp[1]; q_comp[2] = -q_comp[2]; q_comp[3] = -q_comp[3];
	}
	for (int i = 0; i < 4; i++) {
		g_q_filt[i] += (q_comp[i] - g_q_filt[i]) * aq;
	}
	quat_norm(g_q_filt);

	g_last_dev_ts = dev_ts_ns;
	g_last_host_ns = host_ns;
	pthread_mutex_unlock(&g_pose_lock);
}

// SDK callback for Gen1 and Gen2 devices: data = [roll, pitch, yaw, qw, qx, qy, qz]
static void on_sdk_pose(float *data, uint64_t timestamp) {
	if (!data) return;
	float roll = data[0], pitch = data[1], yaw = data[2];
	if (!isfinite(roll) || !isfinite(pitch) || !isfinite(yaw)) return;

	float q_euler[4];
	euler_nwu_to_gl_quat(roll, pitch, yaw, q_euler);

	float q_use[4];
	float q_raw[4] = {data[3], data[4], data[5], data[6]};
	float n2 = q_raw[0] * q_raw[0] + q_raw[1] * q_raw[1] + q_raw[2] * q_raw[2] + q_raw[3] * q_raw[3];
	int use_raw = 0;
	if (isfinite(n2) && n2 >= 0.25f && n2 <= 4.0f) {
		quat_norm(q_raw);
		float d = fabsf(q_raw[0] * q_euler[0] + q_raw[1] * q_euler[1] + q_raw[2] * q_euler[2] + q_raw[3] * q_euler[3]);
		if (d > 0.985f) {
			use_raw = 1;
			if (fabsf(roll) + fabsf(pitch) + fabsf(yaw) > 5.0f) {
				g_quat_verified = 1;
			}
		} else if (g_quat_verified && fabsf(pitch) >= 75.0f) {
			// Near Euler gimbal lock: trust previously verified OpenGL quaternion
			use_raw = 1;
		}
	}
	memcpy(q_use, use_raw ? q_raw : q_euler, sizeof(q_use));
	ingest_pose_sample(q_use, timestamp, 1);
}

// Background polling thread for Carina (Luma Ultra) in 3DoF mode (~240 Hz)
static void *carina_poll_main(void *arg) {
	(void)arg;
	struct timespec ts = {0, 4166667}; // ~240 Hz
	float pose[7];
	while (atomic_load(&g_carina_running)) {
		XRDeviceProviderHandle h = g_handle;
		if (h && g_sdk.get_gl_pose_carina) {
			int status = 0;
			if (g_sdk.get_gl_pose_carina(h, pose, 0.0, &status) == VITURE_SUCCESS) {
				float q[4] = {pose[3], pose[4], pose[5], pose[6]};
				ingest_pose_sample(q, monotonic_ns(), 0);
			}
		}
		nanosleep(&ts, NULL);
	}
	return NULL;
}

// ---- Dynamic loading of libglasses.dylib -----------------------------------------------------------------------------

static int load_viture_sdk(const char *sdk_dir) {
	if (g_sdk.loaded) return 1;
	if (!sdk_dir || !sdk_dir[0]) return 0;

	char path[1280];
	snprintf(path, sizeof(path), "%s/libglasses.dylib", sdk_dir);
	void *dl = dlopen(path, RTLD_LAZY | RTLD_LOCAL);
	if (!dl) {
		fprintf(stderr, "[mcopt] shade: XR failed to load %s: %s\n", path, dlerror());
		return 0;
	}

	g_sdk.dl = dl;
	g_sdk.create = (fn_create_t)dlsym(dl, "xr_device_provider_create");
	g_sdk.initialize = (fn_initialize_t)dlsym(dl, "xr_device_provider_initialize");
	g_sdk.start = (fn_start_t)dlsym(dl, "xr_device_provider_start");
	g_sdk.stop = (fn_stop_t)dlsym(dl, "xr_device_provider_stop");
	g_sdk.shutdown = (fn_shutdown_t)dlsym(dl, "xr_device_provider_shutdown");
	g_sdk.destroy = (fn_destroy_t)dlsym(dl, "xr_device_provider_destroy");
	g_sdk.get_device_type = (fn_get_device_type_t)dlsym(dl, "xr_device_provider_get_device_type");
	g_sdk.is_pid_valid = (fn_is_pid_valid_t)dlsym(dl, "xr_device_provider_is_product_id_valid");
	g_sdk.is_freq_supported = (fn_is_freq_supported_t)dlsym(dl, "xr_device_provider_is_product_support_imu_frequency");
	g_sdk.get_market_name = (fn_get_market_name_t)dlsym(dl, "xr_device_provider_get_market_name");
	g_sdk.set_log_level = (fn_set_log_level_t)dlsym(dl, "xr_device_provider_set_log_level");
	g_sdk.reg_imu_pose = (fn_reg_imu_pose_t)dlsym(dl, "xr_device_provider_register_imu_pose_callback");
	g_sdk.open_imu = (fn_open_imu_t)dlsym(dl, "xr_device_provider_open_imu");
	g_sdk.close_imu = (fn_close_imu_t)dlsym(dl, "xr_device_provider_close_imu");
	g_sdk.set_dof_carina = (fn_set_dof_carina_t)dlsym(dl, "xr_device_provider_set_dof_type_carina");
	g_sdk.get_gl_pose_carina = (fn_get_gl_pose_carina_t)dlsym(dl, "xr_device_provider_get_gl_pose_carina");

	if (!g_sdk.create || !g_sdk.initialize || !g_sdk.start || !g_sdk.stop || !g_sdk.shutdown || !g_sdk.destroy
		|| !g_sdk.get_device_type || !g_sdk.is_pid_valid || !g_sdk.reg_imu_pose || !g_sdk.open_imu || !g_sdk.close_imu) {
		fprintf(stderr, "[mcopt] shade: XR missing required symbols in %s\n", path);
		dlclose(dl);
		memset(&g_sdk, 0, sizeof(g_sdk));
		return 0;
	}

	if (g_sdk.set_log_level) g_sdk.set_log_level(1); // Error only
	g_sdk.loaded = 1;
	return 1;
}

// ---- IOKit USB enumeration & hotplug ---------------------------------------------------------------------------------

static int read_usb_u16(io_service_t svc, CFStringRef key, uint16_t *out) {
	CFTypeRef prop = IORegistryEntryCreateCFProperty(svc, key, kCFAllocatorDefault, 0);
	if (!prop) return 0;
	int ok = 0;
	if (CFGetTypeID(prop) == CFNumberGetTypeID()) {
		int v = 0;
		if (CFNumberGetValue((CFNumberRef)prop, kCFNumberIntType, &v)) {
			*out = (uint16_t)v;
			ok = 1;
		}
	}
	CFRelease(prop);
	return ok;
}

static int find_first_viture_pid(void) {
	if (!g_sdk.loaded || !g_sdk.is_pid_valid) return 0;
	CFMutableDictionaryRef match = IOServiceMatching(kIOUSBDeviceClassName);
	if (!match) return 0;
	io_iterator_t it = 0;
	if (IOServiceGetMatchingServices(kIOMainPortDefault, match, &it) != KERN_SUCCESS || !it) return 0;
	int found = 0;
	io_service_t svc;
	while ((svc = IOIteratorNext(it)) != 0) {
		uint16_t vid = 0, pid = 0;
		if (read_usb_u16(svc, CFSTR(kUSBVendorID), &vid) && vid == VITURE_VID
			&& read_usb_u16(svc, CFSTR(kUSBProductID), &pid)
			&& g_sdk.is_pid_valid((int)pid)) {
			found = (int)pid;
			IOObjectRelease(svc);
			break;
		}
		IOObjectRelease(svc);
	}
	IOObjectRelease(it);
	return found;
}

static void drain_iterator(io_iterator_t it) {
	io_service_t svc;
	while ((svc = IOIteratorNext(it)) != 0) {
		IOObjectRelease(svc);
	}
}

static void on_usb_hotplug(void *refcon, io_iterator_t it) {
	(void)refcon;
	drain_iterator(it);
	atomic_store(&g_rescan_needed, 1);
	CFRunLoopRef rl = CFRunLoopGetCurrent();
	if (rl) CFRunLoopStop(rl);
}

// ---- SDK session lifecycle (monitor thread only) ---------------------------------------------------------------------

static void teardown_session(void) {
	if (atomic_load(&g_carina_running)) {
		atomic_store(&g_carina_running, 0);
		pthread_join(g_carina_thread, NULL);
	}
	if (g_handle) {
		if (g_active_type == XR_DEVICE_TYPE_VITURE_GEN1 || g_active_type == XR_DEVICE_TYPE_VITURE_GEN2) {
			g_sdk.close_imu(g_handle, VITURE_IMU_MODE_POSE);
		}
		g_sdk.stop(g_handle);
		g_sdk.shutdown(g_handle);
		g_sdk.destroy(g_handle);
		g_handle = NULL;
	}
	g_active_pid = 0;
	g_active_type = -1;
	pthread_mutex_lock(&g_pose_lock);
	reset_pose_state_locked(0);
	pthread_mutex_unlock(&g_pose_lock);
}

static int start_session(int pid) {
	XRDeviceProviderHandle h = g_sdk.create(pid);
	if (!h) return 0;

	int dev_type = g_sdk.get_device_type(h);
	if (dev_type == XR_DEVICE_TYPE_VITURE_CARINA && g_sdk.set_dof_carina) {
		g_sdk.set_dof_carina(h, 0); // 3DoF mode (no camera/6DoF overhead)
	}

	if (g_sdk.initialize(h, NULL, NULL) != VITURE_SUCCESS) {
		g_sdk.destroy(h);
		return 0;
	}

	if (g_sdk.start(h) != VITURE_SUCCESS) {
		g_sdk.shutdown(h);
		g_sdk.destroy(h);
		return 0;
	}

	int chosen_freq = -1;
	if (dev_type != XR_DEVICE_TYPE_VITURE_CARINA) {
		g_sdk.reg_imu_pose(h, on_sdk_pose);
		int freq = VITURE_IMU_FREQ_HIGH;
		if (g_sdk.is_freq_supported) {
			while (freq > VITURE_IMU_FREQ_LOW && !g_sdk.is_freq_supported(pid, VITURE_IMU_MODE_POSE, freq)) {
				freq--;
			}
		}
		if (g_sdk.open_imu(h, VITURE_IMU_MODE_POSE, (uint8_t)freq) != VITURE_SUCCESS) {
			g_sdk.stop(h);
			g_sdk.shutdown(h);
			g_sdk.destroy(h);
			return 0;
		}
		chosen_freq = freq;
	}

	g_handle = h;
	g_active_pid = pid;
	g_active_type = dev_type;

	pthread_mutex_lock(&g_pose_lock);
	reset_pose_state_locked(1);
	char name_copy[64];
	strncpy(name_copy, g_market_name, sizeof(name_copy) - 1);
	name_copy[sizeof(name_copy) - 1] = '\0';
	pthread_mutex_unlock(&g_pose_lock);

	if (dev_type == XR_DEVICE_TYPE_VITURE_CARINA) {
		atomic_store(&g_carina_running, 1);
		if (pthread_create(&g_carina_thread, NULL, carina_poll_main, NULL) != 0) {
			atomic_store(&g_carina_running, 0);
			teardown_session();
			return 0;
		}
	}

	static const char *const kTypeNames[] = {"Gen1", "Gen2", "Carina"};
	static const int kFreqHz[] = {60, 90, 120, 240, 500, 1000};
	const char *tname = (dev_type >= 0 && dev_type <= 2) ? kTypeNames[dev_type] : "Unknown";
	if (chosen_freq >= 0 && chosen_freq <= 5) {
		printf("[mcopt] shade: XR tracking VITURE %s (PID 0x%04X, %s, %d Hz pose)\n",
			name_copy[0] ? name_copy : "Glasses", pid, tname, kFreqHz[chosen_freq]);
	} else {
		printf("[mcopt] shade: XR tracking VITURE %s (PID 0x%04X, %s 3DoF)\n",
			name_copy[0] ? name_copy : "Glasses", pid, tname);
	}
	fflush(stdout);
	return 1;
}

static void refresh_presence(void) {
	int prev_pid = atomic_load(&g_present_pid);
	int pid = find_first_viture_pid();
	if (pid != prev_pid) {
		char name[64] = {0};
		if (pid != 0 && g_sdk.get_market_name) {
			int len = (int)sizeof(name);
			if (g_sdk.get_market_name(pid, name, &len) != VITURE_SUCCESS) name[0] = '\0';
		}
		pthread_mutex_lock(&g_pose_lock);
		strncpy(g_market_name, name, sizeof(g_market_name) - 1);
		g_market_name[sizeof(g_market_name) - 1] = '\0';
		pthread_mutex_unlock(&g_pose_lock);

		atomic_store(&g_present_pid, pid);
		g_last_fail_ns = 0; // allow immediate connect on newly attached glasses
		if (pid != 0) {
			printf("[mcopt] shade: XR detected VITURE %s (PID 0x%04X)\n", name[0] ? name : "Glasses", pid);
		} else if (prev_pid != 0) {
			printf("[mcopt] shade: XR glasses disconnected\n");
		}
		fflush(stdout);
	}
}

static void *xr_monitor_main(void *arg) {
	(void)arg;
	CFRunLoopRef rl = CFRunLoopGetCurrent();
	pthread_mutex_lock(&g_ctl_lock);
	g_runloop = rl;
	CFRetain(g_runloop);
	char dir_copy[1024];
	strncpy(dir_copy, g_sdk_dir, sizeof(dir_copy) - 1);
	dir_copy[sizeof(dir_copy) - 1] = '\0';
	int still_running = atomic_load(&g_monitor_running);
	pthread_mutex_unlock(&g_ctl_lock);

	if (still_running && load_viture_sdk(dir_copy)) {
		IONotificationPortRef port = IONotificationPortCreate(kIOMainPortDefault);
		io_iterator_t it_add = 0, it_rem = 0;
		if (port) {
			CFRunLoopAddSource(rl, IONotificationPortGetRunLoopSource(port), kCFRunLoopDefaultMode);
			CFMutableDictionaryRef m1 = IOServiceMatching(kIOUSBDeviceClassName);
			if (m1 && IOServiceAddMatchingNotification(port, kIOFirstMatchNotification, m1, on_usb_hotplug, NULL, &it_add) == KERN_SUCCESS) {
				drain_iterator(it_add);
			}
			CFMutableDictionaryRef m2 = IOServiceMatching(kIOUSBDeviceClassName);
			if (m2 && IOServiceAddMatchingNotification(port, kIOTerminatedNotification, m2, on_usb_hotplug, NULL, &it_rem) == KERN_SUCCESS) {
				drain_iterator(it_rem);
			}
		}

		uint64_t last_scan_ns = 0;
		atomic_store(&g_rescan_needed, 1);

		while (atomic_load(&g_monitor_running)) {
			uint64_t now_ns = monotonic_ns();
			if (atomic_exchange(&g_rescan_needed, 0) || (now_ns - last_scan_ns) >= 1000000000ULL) {
				refresh_presence();
				last_scan_ns = now_ns;
			}

			int present = atomic_load(&g_present_pid);
			int want = atomic_load(&g_want_tracking);

			if (g_active_pid != 0 && (!want || g_active_pid != present)) {
				teardown_session();
			}

			if (want && present != 0 && g_active_pid == 0) {
				if (g_last_fail_ns == 0 || (now_ns - g_last_fail_ns) >= 500000000ULL) {
					if (!start_session(present)) {
						g_last_fail_ns = monotonic_ns();
					} else {
						g_last_fail_ns = 0;
					}
				}
			}

			double wait_sec = (want && present != 0 && g_active_pid == 0) ? 0.15 : 0.25;
			CFRunLoopRunInMode(kCFRunLoopDefaultMode, wait_sec, false);
		}

		teardown_session();
		if (it_add) IOObjectRelease(it_add);
		if (it_rem) IOObjectRelease(it_rem);
		if (port) {
			CFRunLoopRemoveSource(rl, IONotificationPortGetRunLoopSource(port), kCFRunLoopDefaultMode);
			IONotificationPortDestroy(port);
		}
	}

	atomic_store(&g_present_pid, 0);
	pthread_mutex_lock(&g_pose_lock);
	g_market_name[0] = '\0';
	reset_pose_state_locked(0);
	pthread_mutex_unlock(&g_pose_lock);

	pthread_mutex_lock(&g_ctl_lock);
	if (g_runloop) {
		CFRelease(g_runloop);
		g_runloop = NULL;
	}
	pthread_mutex_unlock(&g_ctl_lock);
	return NULL;
}

// ---- Exported C API (called via Java FFM from ShadeStereoXr.java) ----------------------------------------------------

int mc_xr_init(const char *sdk_dir) {
	if (!sdk_dir || !sdk_dir[0]) return 0;
	pthread_mutex_lock(&g_ctl_lock);
	if (!atomic_load(&g_monitor_running)) {
		strncpy(g_sdk_dir, sdk_dir, sizeof(g_sdk_dir) - 1);
		g_sdk_dir[sizeof(g_sdk_dir) - 1] = '\0';
		atomic_store(&g_monitor_running, 1);
		if (pthread_create(&g_monitor_thread, NULL, xr_monitor_main, NULL) != 0) {
			atomic_store(&g_monitor_running, 0);
			pthread_mutex_unlock(&g_ctl_lock);
			return 0;
		}
	}
	pthread_mutex_unlock(&g_ctl_lock);
	return 1;
}

void mc_xr_set_tracking(int enable) {
	int want = enable ? 1 : 0;
	int prev = atomic_exchange(&g_want_tracking, want);
	if (prev != want) {
		pthread_mutex_lock(&g_ctl_lock);
		if (g_runloop) CFRunLoopStop(g_runloop);
		pthread_mutex_unlock(&g_ctl_lock);
	}
}

void mc_xr_stop(void) {
	pthread_t thr;
	int join = 0;
	atomic_store(&g_want_tracking, 0);
	pthread_mutex_lock(&g_ctl_lock);
	if (atomic_load(&g_monitor_running)) {
		atomic_store(&g_monitor_running, 0);
		thr = g_monitor_thread;
		join = 1;
		if (g_runloop) CFRunLoopStop(g_runloop);
	}
	pthread_mutex_unlock(&g_ctl_lock);
	if (join) pthread_join(thr, NULL);
}

int mc_xr_is_device_present(void) {
	return atomic_load(&g_present_pid) != 0 ? 1 : 0;
}

int mc_xr_device_name(char *out_buf, int cap) {
	if (!out_buf || cap <= 0) return 0;
	pthread_mutex_lock(&g_pose_lock);
	size_t n = strlen(g_market_name);
	if (n >= (size_t)cap) n = (size_t)cap - 1;
	memcpy(out_buf, g_market_name, n);
	out_buf[n] = '\0';
	pthread_mutex_unlock(&g_pose_lock);
	return (int)n;
}

void mc_xr_reset_drift(void) {
	pthread_mutex_lock(&g_pose_lock);
	g_yaw_drift_accum = 0.0;
	pthread_mutex_unlock(&g_pose_lock);
}

// Writes latest predicted OpenGL unit quaternion (w, x, y, z) to out_quat4 and connection epoch to out_epoch.
// lead_sec: forward motion-to-photon prediction horizon in seconds (ramped smoothly by angular speed).
// Returns 1 if a VITURE device is streaming valid poses, 0 otherwise.
int mc_xr_poll(float lead_sec, float *out_quat4, int *out_epoch) {
	float q[4], w[3];
	uint64_t host_ns;
	uint32_t epoch;
	int ok = 0;

	pthread_mutex_lock(&g_pose_lock);
	if (g_has_sample && atomic_load(&g_present_pid) != 0) {
		memcpy(q, g_q_filt, sizeof(q));
		memcpy(w, g_omega, sizeof(w));
		host_ns = g_last_host_ns;
		epoch = g_epoch;
		ok = 1;
	}
	pthread_mutex_unlock(&g_pose_lock);

	if (!ok) return 0;

	uint64_t now_ns = monotonic_ns();
	float age = (now_ns > host_ns) ? (float)((double)(now_ns - host_ns) * 1e-9) : 0.0f;
	if (age < 0.0f) age = 0.0f;
	if (age > 0.025f) age = 0.025f;

	float spd = sqrtf(w[0] * w[0] + w[1] * w[1] + w[2] * w[2]);
	float u = (spd - 0.015f) / (0.080f - 0.015f);
	if (u < 0.0f) u = 0.0f;
	else if (u > 1.0f) u = 1.0f;
	float ramp = u * u * (3.0f - 2.0f * u);

	float lead = lead_sec;
	if (!isfinite(lead) || lead < 0.0f) lead = 0.0f;
	else if (lead > 0.050f) lead = 0.050f;

	float t_extrap = age + lead * ramp;
	float rx = w[0] * t_extrap, ry = w[1] * t_extrap, rz = w[2] * t_extrap;
	float rlen = sqrtf(rx * rx + ry * ry + rz * rz);
	const float max_rot = 0.12f; // ~6.9 deg cap prevents overshoot on sudden stops
	if (rlen > max_rot) {
		float s = max_rot / rlen;
		rx *= s; ry *= s; rz *= s;
		rlen = max_rot;
	}

	float q_out[4];
	if (rlen > 1e-6f) {
		float half = 0.5f * rlen;
		float sh = sinf(half) / rlen;
		float dq[4] = {cosf(half), rx * sh, ry * sh, rz * sh};
		quat_mul(q_out, q, dq);
		quat_norm(q_out);
	} else {
		memcpy(q_out, q, sizeof(q_out));
	}

	if (out_quat4) {
		out_quat4[0] = q_out[0];
		out_quat4[1] = q_out[1];
		out_quat4[2] = q_out[2];
		out_quat4[3] = q_out[3];
	}
	if (out_epoch) *out_epoch = (int)epoch;
	return 1;
}
