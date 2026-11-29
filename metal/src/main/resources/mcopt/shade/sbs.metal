// Copyright 2026 mcopt-shade contributors
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with the
// License. You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable
// law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES
// OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific language governing permissions and
// limitations under the License.
//
// Side-by-side (SBS) stereoscopic 3D composition passes (mcopt.metal.shade.ShadeStereo), including optional 3DoF
// anchored flat virtual screen projection in Full-SBS mode. Compiled on first use when 3D SBS mode is enabled.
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
constexpr sampler sbsNearestClamp(filter::nearest, address::clamp_to_edge);

// Anchored 3DoF flat virtual viewport parameters (64 bytes, 16-byte aligned).
struct SbsViewportParams {
	float4 r0;   // xyz = head-to-anchor rotation col 0, w = enabled (1.0 or 0.0)
	float4 r1;   // xyz = head-to-anchor rotation col 1, w = screenDist (meters)
	float4 r2;   // xyz = head-to-anchor rotation col 2, w = halfEyeSep (meters)
	float4 geom; // x = tanHalfFovX, y = tanHalfFovY, z = screenW (meters), w = screenH (meters)
};

// Maps an SBS eye fragment UV onto either the full eye panel (anchored off) or an anchored flat 2D virtual display in
// 3D space (anchored on). Derivatives are evaluated unconditionally before branching for clean anti-aliased edges.
static inline bool sbsViewportMap(float2 inUv, constant SbsViewportParams &vp, float swapSign,
	thread bool &outRight, thread float2 &outUv, thread float2 &outDx, thread float2 &outDy, thread float &outEdgeAlpha) {
	bool right = inUv.x >= 0.5;
	outRight = right;
	float u = right ? (inUv.x - 0.5) * 2.0 : inUv.x * 2.0;
	if (vp.r0.w < 0.5) {
		outUv = float2(u, inUv.y);
		outDx = float2(0.0);
		outDy = float2(0.0);
		outEdgeAlpha = 1.0;
		return true;
	}
	// mainRenderTarget uses GL bottom-up row order (inUv.y = 1 at screen top, 0 at bottom).
	float ndcX = u * 2.0 - 1.0;
	float ndcY = inUv.y * 2.0 - 1.0;
	float eyeSign = (right ? 1.0 : -1.0) * swapSign;
	float3 oHead = float3(eyeSign * vp.r2.w, 0.0, 0.0);
	float3 dHead = float3(ndcX * vp.geom.x, ndcY * vp.geom.y, -1.0);
	float3 o = vp.r0.xyz * oHead.x + vp.r1.xyz * oHead.y + vp.r2.xyz * oHead.z;
	float3 d = vp.r0.xyz * dHead.x + vp.r1.xyz * dHead.y + vp.r2.xyz * dHead.z;
	bool front = d.z < -1e-4;
	float safeDz = front ? d.z : -1e-4;
	float t = (-vp.r1.w - o.z) / safeDz;
	float2 hit = o.xy + t * d.xy;
	float2 suv = float2(hit.x / vp.geom.z + 0.5, hit.y / vp.geom.w + 0.5);
	float2 dx = dfdx(suv);
	float2 dy = dfdy(suv);
	float2 fw = max(abs(dx) + abs(dy), float2(1e-5));
	outUv = suv;
	outDx = dx;
	outDy = dy;
	if (!front || t <= 0.0) {
		outEdgeAlpha = 0.0;
		return false;
	}
	float2 edge = smoothstep(float2(0.0), fw, suv) * smoothstep(float2(0.0), fw, 1.0 - suv);
	float a = edge.x * edge.y;
	outEdgeAlpha = a;
	return a > 0.0;
}

// 4-tap rotated-grid supersampling (RGSS) when sampling a minified/tilted virtual screen; single bilinear tap at ~1:1.
static inline float4 sbsSampleSharp(texture2d<float> tex, float2 uv, float2 dx, float2 dy, bool anchored) {
	if (!anchored) return tex.sample(sbsLinearClamp, uv);
	float2 ts = float2(tex.get_width(), tex.get_height());
	float mag = max(length(dx * ts), length(dy * ts));
	if (mag <= 1.15) return tex.sample(sbsLinearClamp, uv);
	float4 s = tex.sample(sbsLinearClamp, uv + 0.35 * dx + 0.12 * dy)
		+ tex.sample(sbsLinearClamp, uv - 0.35 * dx - 0.12 * dy)
		+ tex.sample(sbsLinearClamp, uv - 0.12 * dx + 0.35 * dy)
		+ tex.sample(sbsLinearClamp, uv + 0.12 * dx - 0.35 * dy);
	return s * 0.25;
}

struct SbsCrosshairSprite {
	float4 rect; // x0, y0, x1, y1 in top-down normalized eye UV [0, 1]
	float4 uv;   // atlas u0, v0, u1, v1
};

struct SbsWorldParams {
	float4 p; // x = crosshairShiftU, y = swapSign (+1 normal, -1 swapped), z = spriteCount (0..3), w = 0
	SbsCrosshairSprite sprites[3];
	SbsViewportParams vp;
};

// Stitches the left-eye and right-eye RGBA8 world+hand renders into a side-by-side frame (or onto an anchored 3DoF
// virtual display in a black empty space), preserving alpha for XDR and compositing the depth-matched crosshair.
fragment float4 sbs_world_fs(SbsFsOut in [[stage_in]], texture2d<float> leftEye [[texture(0)]],
	texture2d<float> rightEye [[texture(1)]], texture2d<float> guiAtlas [[texture(2)]],
	constant SbsWorldParams &uParams [[buffer(0)]]) {
	bool right;
	float2 uv, dx, dy;
	float edgeAlpha;
	bool anchored = uParams.vp.r0.w >= 0.5;
	if (!sbsViewportMap(in.uv, uParams.vp, uParams.p.y, right, uv, dx, dy, edgeAlpha)) {
		return float4(0.0, 0.0, 0.0, 1.0);
	}
	float4 col = right ? sbsSampleSharp(rightEye, uv, dx, dy, anchored) : sbsSampleSharp(leftEye, uv, dx, dy, anchored);
	int count = int(uParams.p.z + 0.5);
	if (count > 0) {
		float dir = (right ? -1.0 : 1.0) * uParams.p.y;
		float2 guiUv = float2(uv.x + uParams.p.x * dir, 1.0 - uv.y);
		for (int i = 0; i < count; i++) {
			float4 r = uParams.sprites[i].rect;
			if (guiUv.x >= r.x && guiUv.x < r.z && guiUv.y >= r.y && guiUv.y < r.w) {
				float2 t = (guiUv - r.xy) / (r.zw - r.xy);
				float4 auv = uParams.sprites[i].uv;
				float4 sp = guiAtlas.sample(sbsNearestClamp, mix(auv.xy, auv.zw, t));
				if (sp.a > 0.001) {
					// Vanilla BlendFunction.INVERT: src * (1 - dst) + dst * (1 - src)
					float3 s = sp.rgb * sp.a;
					col.rgb = s * (1.0 - col.rgb) + col.rgb * (1.0 - s);
					col.a = max(col.a, sp.a);
				}
			}
		}
	}
	if (anchored) {
		col.rgb *= edgeAlpha;
		col.a = mix(1.0, col.a, edgeAlpha);
	}
	return col;
}

struct SbsXdrParams {
	float4 p; // x = swapSign (+1 normal, -1 swapped)
	SbsViewportParams vp;
};

// Stitches the left-eye and right-eye XDR highlight excess or full-scene HDR images side by side (or onto the anchored screen).
fragment half4 sbs_xdr_fs(SbsFsOut in [[stage_in]], texture2d<half> leftEye [[texture(0)]],
	texture2d<half> rightEye [[texture(1)]], constant SbsXdrParams &uParams [[buffer(0)]]) {
	bool right;
	float2 uv, dx, dy;
	float edgeAlpha;
	if (!sbsViewportMap(in.uv, uParams.vp, uParams.p.x, right, uv, dx, dy, edgeAlpha)) {
		return half4(0.0);
	}
	half4 col = right ? rightEye.sample(sbsLinearClamp, uv) : leftEye.sample(sbsLinearClamp, uv);
	return col * half(edgeAlpha);
}

struct SbsHudParams {
	float4 p; // x = hudShiftU, y = swapSign (+1 normal, -1 swapped), z = opaque (1 = no world behind), w = cursorScale (0 = hidden)
	float4 c; // x = cursorU, y = cursorV, z = guiW (px), w = guiH (px)
	SbsViewportParams vp;
};

// Exact Euclidean signed distance to a 7-vertex simple polygon (negative inside, positive outside).
static inline float sbsSdPoly7(float2 p, thread const float2 *v) {
	float d = dot(p - v[0], p - v[0]);
	float s = 1.0;
	for (int i = 0, j = 6; i < 7; j = i, i++) {
		float2 e = v[j] - v[i];
		float2 w = p - v[i];
		float2 b = w - e * clamp(dot(w, e) / dot(e, e), 0.0, 1.0);
		d = min(d, dot(b, b));
		bool3 c = bool3(p.y >= v[i].y, p.y < v[j].y, e.x * w.y > e.y * w.x);
		if (all(c) || all(!c)) s = -s;
	}
	return s * sqrt(d);
}

// Crisp anti-aliased arrow pointer with white outline and soft drop shadow (premultiplied RGBA), hotspot at q = (0, 0).
static inline float4 sbsCursor(float2 q, float scale) {
	if (q.x < -3.0 || q.x > 14.5 || q.y < -3.0 || q.y > 22.5) return float4(0.0);
	const float2 v[7] = {
		float2(0.0, 0.0),
		float2(0.0, 15.6),
		float2(3.6, 12.1),
		float2(6.3, 18.4),
		float2(8.5, 17.45),
		float2(5.8, 11.2),
		float2(11.1, 11.2)
	};
	float sd = sbsSdPoly7(q, v);
	float aa = 0.65 / max(scale, 1.0);
	float sdSh = sbsSdPoly7(q - float2(0.75, 1.25), v);
	float shA = smoothstep(2.4, 0.2, sdSh) * 0.35;
	float outerA = smoothstep(1.25 + aa, 1.25 - aa, sd);
	float innerA = smoothstep(aa, -aa, sd);
	float3 rgb = float3(1.0 - innerA);
	float4 cur = float4(rgb * outerA, outerA);
	return cur + float4(0.0, 0.0, 0.0, shA) * (1.0 - cur.a);
}

// Duplicates the premultiplied-alpha GUI texture onto both eye halves (or onto the anchored 3DoF virtual screen)
// with horizontal depth parallax and optional stereo software cursor.
fragment float4 sbs_hud_fs(SbsFsOut in [[stage_in]], texture2d<float> gui [[texture(0)]], constant SbsHudParams &uParams [[buffer(0)]]) {
	float4 p = uParams.p;
	bool right;
	float2 uv, dx, dy;
	float edgeAlpha;
	bool anchored = uParams.vp.r0.w >= 0.5;
	if (!sbsViewportMap(in.uv, uParams.vp, p.y, right, uv, dx, dy, edgeAlpha)) {
		return p.z > 0.5 ? float4(0.0, 0.0, 0.0, 1.0) : float4(0.0);
	}
	// Positive shift moves the left eye's GUI left (+u sample) and the right eye's GUI right (-u sample) -> deeper.
	float dir = (right ? -1.0 : 1.0) * p.y;
	float us = uv.x + p.x * dir;
	float4 g;
	if (us < 0.0 || us > 1.0) {
		g = p.z > 0.5 ? float4(0.0, 0.0, 0.0, 1.0) : float4(0.0);
	} else {
		g = sbsSampleSharp(gui, float2(us, uv.y), dx, dy, anchored);
		if (p.z > 0.5) g = float4(g.rgb, 1.0);
	}
	if (p.w > 0.0) {
		// mainRenderTarget/guiTarget use GL bottom-up row order (uv.y = 1 at screen top; mc_present flips to top-down).
		float2 q = (float2(us, 1.0 - uv.y) - uParams.c.xy) * uParams.c.zw / p.w;
		float4 cur = sbsCursor(q, p.w);
		if (cur.a > 0.0) {
			g = cur + g * (1.0 - cur.a);
		}
	}
	if (anchored) {
		if (p.z > 0.5) {
			g = float4(g.rgb * edgeAlpha, 1.0);
		} else {
			g *= edgeAlpha;
		}
	}
	return g;
}
