package dev.framewarp;

import static org.lwjgl.opengl.GL45C.*;

/**
 * AMD FidelityFX Super Resolution 1 (EASU upscale + RCAS sharpen), float path, ported to GLSL from the FidelityFX SDK's
 * ffx_fsr1.h. The shader code below is a derivative of AMD's and keeps its license:
 *
 * Copyright (C) 2026 Advanced Micro Devices, Inc.
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
 * documentation files (the "Software"), to deal in the Software without restriction, including without limitation the
 * rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to
 * permit persons to whom the Software is furnished to do so, subject to the following conditions: The above copyright
 * notice and this permission notice shall be included in all copies or substantial portions of the Software.
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
 * WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
 * OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
final class Fsr1 {
	private static int easu, rcas, mid, midFbo, midW, midH, clampSampler;

	private Fsr1() {}

	/** Upscales srcTex (srcW x srcH) into dstFbo (dstW x dstH). sharpness01: 0 softest, 1 sharpest. */
	static void upscale(int srcTex, int srcW, int srcH, int dstFbo, int dstW, int dstH, float sharpness01) {
		if (easu == 0) {
			easu = program(EASU);
			rcas = program(RCAS);
			// textureGather at the screen edge must not wrap to the opposite edge, whatever the target's own wrap mode.
			clampSampler = glCreateSamplers();
			glSamplerParameteri(clampSampler, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
			glSamplerParameteri(clampSampler, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
			glSamplerParameteri(clampSampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
			glSamplerParameteri(clampSampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
		}
		FrameWarp.unit0Sampler = clampSampler;
		if (mid == 0 || midW != dstW || midH != dstH) {
			if (mid != 0) glDeleteTextures(mid);
			mid = glCreateTextures(GL_TEXTURE_2D);
			glTextureStorage2D(mid, 1, GL_RGBA8, dstW, dstH);
			if (midFbo == 0) midFbo = glCreateFramebuffers();
			glNamedFramebufferTexture(midFbo, GL_COLOR_ATTACHMENT0, mid, 0);
			midW = dstW;
			midH = dstH;
		}
		// ffxFsrPopulateEasuConstants with viewport = input size.
		float rx = srcW / (float) dstW, ry = srcH / (float) dstH, ix = 1f / srcW, iy = 1f / srcH;
		glProgramUniform4f(easu, glGetUniformLocation(easu, "con0"), rx, ry, 0.5f * rx - 0.5f, 0.5f * ry - 0.5f);
		glProgramUniform4f(easu, glGetUniformLocation(easu, "con1"), ix, iy, ix, -iy);
		glProgramUniform4f(easu, glGetUniformLocation(easu, "con2"), -ix, 2 * iy, ix, 2 * iy);
		glProgramUniform4f(easu, glGetUniformLocation(easu, "con3"), 0, 4 * iy, 0, 0);
		FrameWarp.fullscreenPass(midFbo, easu, dstW, dstH, srcTex, 0, 0);
		// FsrRcasCon: sharpness in stops, 0 = sharpest.
		glProgramUniform1f(rcas, glGetUniformLocation(rcas, "con"), (float) Math.pow(2, -(1 - sharpness01) * 2));
		FrameWarp.fullscreenPass(dstFbo, rcas, dstW, dstH, mid, 0, 0);
		FrameWarp.unit0Sampler = 0;
	}

	private static int program(String fragment) {
		int vs = FrameWarp.shader(GL_VERTEX_SHADER, """
				#version 400 core
				void main() {
				    vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
				    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
				}""");
		int fs = FrameWarp.shader(GL_FRAGMENT_SHADER, fragment);
		int p = glCreateProgram();
		glAttachShader(p, vs);
		glAttachShader(p, fs);
		glLinkProgram(p);
		if (glGetProgrami(p, GL_LINK_STATUS) != GL_TRUE) throw new IllegalStateException("FSR 1 link: " + glGetProgramInfoLog(p));
		glDeleteShader(vs);
		glDeleteShader(fs);
		return p;
	}

	private static final String EASU = """
			#version 400 core
			uniform sampler2D src;
			uniform vec4 con0, con1, con2, con3;
			out vec4 outColor;
			float rcp(float x) { return 1.0 / x; }
			float min3(float a, float b, float c) { return min(a, min(b, c)); }
			vec3 min3(vec3 a, vec3 b, vec3 c) { return min(a, min(b, c)); }
			vec3 max3(vec3 a, vec3 b, vec3 c) { return max(a, max(b, c)); }
			void tap(inout vec3 aC, inout float aW, vec2 off, vec2 dir, vec2 len, float lob, float clp, vec3 c) {
			    vec2 v = vec2(off.x * dir.x + off.y * dir.y, off.x * -dir.y + off.y * dir.x) * len;
			    float d2 = min(v.x * v.x + v.y * v.y, clp);
			    float wB = 2.0 / 5.0 * d2 - 1.0, wA = lob * d2 - 1.0;
			    wB *= wB; wA *= wA;
			    wB = 25.0 / 16.0 * wB - (25.0 / 16.0 - 1.0);
			    float w = wB * wA;
			    aC += c * w; aW += w;
			}
			void set(inout vec2 dir, inout float len, vec2 pp, bool biS, bool biT, bool biU, bool biV,
			         float lA, float lB, float lC, float lD, float lE) {
			    float w = 0.0;
			    if (biS) w = (1.0 - pp.x) * (1.0 - pp.y);
			    if (biT) w = pp.x * (1.0 - pp.y);
			    if (biU) w = (1.0 - pp.x) * pp.y;
			    if (biV) w = pp.x * pp.y;
			    float dc = lD - lC, cb = lC - lB;
			    float lenX = rcp(max(abs(dc), abs(cb)));
			    float dirX = lD - lB;
			    dir.x += dirX * w;
			    lenX = clamp(abs(dirX) * lenX, 0.0, 1.0); lenX *= lenX;
			    len += lenX * w;
			    float ec = lE - lC, ca = lC - lA;
			    float lenY = rcp(max(abs(ec), abs(ca)));
			    float dirY = lE - lA;
			    dir.y += dirY * w;
			    lenY = clamp(abs(dirY) * lenY, 0.0, 1.0); lenY *= lenY;
			    len += lenY * w;
			}
			void main() {
			    vec2 pp = floor(gl_FragCoord.xy) * con0.xy + con0.zw;
			    vec2 fp = floor(pp);
			    pp -= fp;
			    vec2 p0 = fp * con1.xy + con1.zw;
			    vec2 p1 = p0 + con2.xy, p2 = p0 + con2.zw, p3 = p0 + con3.xy;
			    vec4 bczzR = textureGather(src, p0, 0), bczzG = textureGather(src, p0, 1), bczzB = textureGather(src, p0, 2);
			    vec4 ijfeR = textureGather(src, p1, 0), ijfeG = textureGather(src, p1, 1), ijfeB = textureGather(src, p1, 2);
			    vec4 klhgR = textureGather(src, p2, 0), klhgG = textureGather(src, p2, 1), klhgB = textureGather(src, p2, 2);
			    vec4 zzonR = textureGather(src, p3, 0), zzonG = textureGather(src, p3, 1), zzonB = textureGather(src, p3, 2);
			    vec4 bczzL = bczzB * 0.5 + (bczzR * 0.5 + bczzG);
			    vec4 ijfeL = ijfeB * 0.5 + (ijfeR * 0.5 + ijfeG);
			    vec4 klhgL = klhgB * 0.5 + (klhgR * 0.5 + klhgG);
			    vec4 zzonL = zzonB * 0.5 + (zzonR * 0.5 + zzonG);
			    float bL = bczzL.x, cL = bczzL.y, iL = ijfeL.x, jL = ijfeL.y, fL = ijfeL.z, eL = ijfeL.w;
			    float kL = klhgL.x, lL = klhgL.y, hL = klhgL.z, gL = klhgL.w, oL = zzonL.z, nL = zzonL.w;
			    vec2 dir = vec2(0.0);
			    float len = 0.0;
			    set(dir, len, pp, true, false, false, false, bL, eL, fL, gL, jL);
			    set(dir, len, pp, false, true, false, false, cL, fL, gL, hL, kL);
			    set(dir, len, pp, false, false, true, false, fL, iL, jL, kL, nL);
			    set(dir, len, pp, false, false, false, true, gL, jL, kL, lL, oL);
			    vec2 dir2 = dir * dir;
			    float dirR = dir2.x + dir2.y;
			    bool zro = dirR < 1.0 / 32768.0;
			    dirR = inversesqrt(dirR);
			    dirR = zro ? 1.0 : dirR;
			    dir.x = zro ? 1.0 : dir.x;
			    dir *= vec2(dirR);
			    len = len * 0.5;
			    len *= len;
			    float stretch = (dir.x * dir.x + dir.y * dir.y) * rcp(max(abs(dir.x), abs(dir.y)));
			    vec2 len2 = vec2(1.0 + (stretch - 1.0) * len, 1.0 - 0.5 * len);
			    float lob = 0.5 + ((1.0 / 4.0 - 0.04) - 0.5) * len;
			    float clp = rcp(lob);
			    vec3 min4 = min(min3(vec3(ijfeR.z, ijfeG.z, ijfeB.z), vec3(klhgR.w, klhgG.w, klhgB.w), vec3(ijfeR.y, ijfeG.y, ijfeB.y)), vec3(klhgR.x, klhgG.x, klhgB.x));
			    vec3 max4 = max(max3(vec3(ijfeR.z, ijfeG.z, ijfeB.z), vec3(klhgR.w, klhgG.w, klhgB.w), vec3(ijfeR.y, ijfeG.y, ijfeB.y)), vec3(klhgR.x, klhgG.x, klhgB.x));
			    vec3 aC = vec3(0.0);
			    float aW = 0.0;
			    tap(aC, aW, vec2(0.0, -1.0) - pp, dir, len2, lob, clp, vec3(bczzR.x, bczzG.x, bczzB.x));
			    tap(aC, aW, vec2(1.0, -1.0) - pp, dir, len2, lob, clp, vec3(bczzR.y, bczzG.y, bczzB.y));
			    tap(aC, aW, vec2(-1.0, 1.0) - pp, dir, len2, lob, clp, vec3(ijfeR.x, ijfeG.x, ijfeB.x));
			    tap(aC, aW, vec2(0.0, 1.0) - pp, dir, len2, lob, clp, vec3(ijfeR.y, ijfeG.y, ijfeB.y));
			    tap(aC, aW, vec2(0.0, 0.0) - pp, dir, len2, lob, clp, vec3(ijfeR.z, ijfeG.z, ijfeB.z));
			    tap(aC, aW, vec2(-1.0, 0.0) - pp, dir, len2, lob, clp, vec3(ijfeR.w, ijfeG.w, ijfeB.w));
			    tap(aC, aW, vec2(1.0, 1.0) - pp, dir, len2, lob, clp, vec3(klhgR.x, klhgG.x, klhgB.x));
			    tap(aC, aW, vec2(2.0, 1.0) - pp, dir, len2, lob, clp, vec3(klhgR.y, klhgG.y, klhgB.y));
			    tap(aC, aW, vec2(2.0, 0.0) - pp, dir, len2, lob, clp, vec3(klhgR.z, klhgG.z, klhgB.z));
			    tap(aC, aW, vec2(1.0, 0.0) - pp, dir, len2, lob, clp, vec3(klhgR.w, klhgG.w, klhgB.w));
			    tap(aC, aW, vec2(1.0, 2.0) - pp, dir, len2, lob, clp, vec3(zzonR.z, zzonG.z, zzonB.z));
			    tap(aC, aW, vec2(0.0, 2.0) - pp, dir, len2, lob, clp, vec3(zzonR.w, zzonG.w, zzonB.w));
			    outColor = vec4(min(max4, max(min4, aC * vec3(rcp(aW)))), 1.0);
			}""";

	private static final String RCAS = """
			#version 400 core
			uniform sampler2D src;
			uniform float con;
			out vec4 outColor;
			float min3(float a, float b, float c) { return min(a, min(b, c)); }
			float max3(float a, float b, float c) { return max(a, max(b, c)); }
			const float LIMIT = 0.25 - 1.0 / 16.0;
			void main() {
			    ivec2 sp = ivec2(gl_FragCoord.xy);
			    ivec2 hi = textureSize(src, 0) - 1;
			    vec3 b = texelFetch(src, clamp(sp + ivec2(0, -1), ivec2(0), hi), 0).rgb;
			    vec3 d = texelFetch(src, clamp(sp + ivec2(-1, 0), ivec2(0), hi), 0).rgb;
			    vec3 e = texelFetch(src, sp, 0).rgb;
			    vec3 f = texelFetch(src, clamp(sp + ivec2(1, 0), ivec2(0), hi), 0).rgb;
			    vec3 h = texelFetch(src, clamp(sp + ivec2(0, 1), ivec2(0), hi), 0).rgb;
			    float bL = b.b * 0.5 + (b.r * 0.5 + b.g), dL = d.b * 0.5 + (d.r * 0.5 + d.g), eL = e.b * 0.5 + (e.r * 0.5 + e.g);
			    float fL = f.b * 0.5 + (f.r * 0.5 + f.g), hL = h.b * 0.5 + (h.r * 0.5 + h.g);
			    vec3 mn4 = min(min(b, d), min(f, h)), mx4 = max(max(b, d), max(f, h));
			    vec2 peakC = vec2(1.0, -4.0);
			    float lowerLimiter = clamp(eL / min(min3(bL, dL, fL), hL), 0.0, 1.0);
			    vec3 hitMin = mn4 / (4.0 * mx4) * lowerLimiter;
			    vec3 hitMax = (peakC.x - mx4) / (4.0 * mn4 + peakC.y);
			    vec3 lobeRGB = max(-hitMin, hitMax);
			    float lobe = max(-LIMIT, min(max3(lobeRGB.r, lobeRGB.g, lobeRGB.b), 0.0)) * con;
			    float rcpL = 1.0 / (4.0 * lobe + 1.0);
			    outColor = vec4((lobe * b + lobe * d + lobe * h + lobe * f + e) * rcpL, 1.0);
			}""";
}
