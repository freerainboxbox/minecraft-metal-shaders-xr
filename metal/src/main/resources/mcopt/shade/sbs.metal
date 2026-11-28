// Copyright 2026 mcopt-shade contributors
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with the
// License. You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable
// law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES
// OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific language governing permissions and
// limitations under the License.
//
// Side-by-side (SBS) stereoscopic 3D composition passes (mcopt.metal.shade.ShadeStereo).
// Compiled on first use when 3D SBS mode is enabled.
#include <metal_stdlib>
using namespace metal;

struct SbsFsOut { float4 position [[position]]; float2 uv; };

vertex SbsFsOut sbs_vs(uint vid [[vertex_id]]) {
	SbsFsOut o;
	float2 p = float2(vid == 1 ? 3.0 : -1.0, vid == 2 ? 3.0 : -1.0);
	o.position = float4(p, 0.0, 1.0);
	o.uv = float2(p.x * 0.5 + 0.5, 0.5 - p.y * 0.5);
	return o;
}

constexpr sampler sbsLinearClamp(filter::linear, address::clamp_to_edge);

// Stitches the left-eye and right-eye RGBA8 world+hand renders into a side-by-side frame, preserving alpha for XDR.
fragment float4 sbs_world_fs(SbsFsOut in [[stage_in]], texture2d<float> leftEye [[texture(0)]], texture2d<float> rightEye [[texture(1)]]) {
	bool right = in.uv.x >= 0.5;
	float u = right ? (in.uv.x - 0.5) * 2.0 : in.uv.x * 2.0;
	float2 uv = float2(u, in.uv.y);
	return right ? rightEye.sample(sbsLinearClamp, uv) : leftEye.sample(sbsLinearClamp, uv);
}

// Stitches the left-eye and right-eye XDR highlight excess or full-scene HDR images side by side.
fragment half4 sbs_xdr_fs(SbsFsOut in [[stage_in]], texture2d<half> leftEye [[texture(0)]], texture2d<half> rightEye [[texture(1)]]) {
	bool right = in.uv.x >= 0.5;
	float u = right ? (in.uv.x - 0.5) * 2.0 : in.uv.x * 2.0;
	float2 uv = float2(u, in.uv.y);
	return right ? rightEye.sample(sbsLinearClamp, uv) : leftEye.sample(sbsLinearClamp, uv);
}

// Duplicates the premultiplied-alpha GUI texture onto both eye halves with horizontal depth parallax.
// p.x = hudShiftU (positive pushes deeper behind screen plane), p.y = swapSign (+1 normal, -1 swapped), p.z = opaque (1 = no world behind).
fragment float4 sbs_hud_fs(SbsFsOut in [[stage_in]], texture2d<float> gui [[texture(0)]], constant float4 &p [[buffer(0)]]) {
	bool right = in.uv.x >= 0.5;
	float u = right ? (in.uv.x - 0.5) * 2.0 : in.uv.x * 2.0;
	// Positive shift moves the left eye's GUI left (+u sample) and the right eye's GUI right (-u sample) -> deeper.
	float dir = (right ? -1.0 : 1.0) * p.y;
	float us = u + p.x * dir;
	if (us < 0.0 || us > 1.0) return p.z > 0.5 ? float4(0.0, 0.0, 0.0, 1.0) : float4(0.0);
	float4 g = gui.sample(sbsLinearClamp, float2(us, in.uv.y));
	return p.z > 0.5 ? float4(g.rgb, 1.0) : g;
}
