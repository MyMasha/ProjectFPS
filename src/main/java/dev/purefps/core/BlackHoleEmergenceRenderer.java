package dev.purefps.core;

import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.client.ui.UiThemePalette;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.shader.Framebuffer;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Rendu 3D Géodésique de Schwarzschild Haute-Fréquence (MashClient 4.1) :
 * - UN SEUL disque d'accrétion équatorial 3D (`y = 0`) traversé par intégration RK2 adaptative
 *   le long des géodésiques nulles de Schwarzschild : produit la vraie courbure gravitationnelle
 *   d'un trou noir de Schwarzschild SANS aucune double aura artificielle !
 * - Espace profond #000000 pur + étoiles 3D analytiques circulaires (ZÉRO lecture de texture de bruit
 *   dans l'espace = ZÉRO point blanc/noir parasite).
 * - Texture procédurale périodique 512×512 (coarse/fine/ridge FBM) dédiée exclusivement aux filaments
 *   du disque d'accrétion (120+ FPS constants sans aucun freeze).
 */
public final class BlackHoleEmergenceRenderer {

    private static final float MAX_SPLASH_EMERGENCE = 0.68F;
    private static final float MENU_REMAINING_MS = 1550.0F;
    private static final float BOOT_EMERGENCE_MS = 2150.0F;
    private static final int NOISE_SIZE = 512;
    private static final int MAX_MENU_FBO_HEIGHT = 820;

    private static final String VERTEX_SHADER_SRC =
            "#version 120\n"
            + "void main() {\n"
            + "    gl_Position = vec4(gl_Vertex.xy, 0.0, 1.0);\n"
            + "}\n";

    private static final String FRAGMENT_SHADER_SRC =
            "#version 120\n"
            + "uniform vec2 uRes;\n"
            + "uniform float uTime;\n"
            + "uniform float uEmergence;\n"
            + "uniform vec2 uMouse;\n"
            + "uniform float uOffsetX;\n"
            + "uniform vec3 uThemeTint;\n"
            + "uniform float uLightMode;\n"
            + "uniform sampler2D uNoiseTex;\n"
            + "\n"
            + "// Hash Without Sine (hash33) by David Hoskins — MIT License\n"
            + "vec3 hash33(vec3 p) {\n"
            + "    p = fract(p * vec3(0.1031, 0.1030, 0.0973));\n"
            + "    p += dot(p, p.yxz + vec3(33.33, 33.33, 33.33));\n"
            + "    return fract((p.xxy + p.yxx) * p.zyx);\n"
            + "}\n"
            + "\n"
            + "vec3 renderStarfield(vec3 dir, float emerge) {\n"
            + "    vec3 d = normalize(dir);\n"
            + "    vec3 col = vec3(0.0, 0.0, 0.0);\n"
            + "    vec3 grid1 = d * 78.0;\n"
            + "    vec3 id1 = floor(grid1);\n"
            + "    vec3 f1 = fract(grid1) - vec3(0.5, 0.5, 0.5);\n"
            + "    vec3 rnd1 = hash33(id1);\n"
            + "    if (rnd1.x > 0.968) {\n"
            + "        vec3 jitter = (rnd1 - vec3(0.5, 0.5, 0.5)) * 0.52;\n"
            + "        vec3 diff = f1 - jitter;\n"
            + "        float dist2 = dot(diff, diff);\n"
            + "        float core = exp(-dist2 * 95.0) * smoothstep(0.968, 0.999, rnd1.x);\n"
            + "        vec3 tint = mix(vec3(0.84, 0.90, 1.0), vec3(1.0, 0.90, 0.74), rnd1.y);\n"
            + "        col += tint * core * (1.35 - 0.35 * emerge);\n"
            + "    }\n"
            + "    vec3 grid2 = d * 142.0 + vec3(19.3, 19.3, 19.3);\n"
            + "    vec3 id2 = floor(grid2);\n"
            + "    vec3 f2 = fract(grid2) - vec3(0.5, 0.5, 0.5);\n"
            + "    vec3 rnd2 = hash33(id2);\n"
            + "    if (rnd2.x > 0.976) {\n"
            + "        vec3 jitter2 = (rnd2 - vec3(0.5, 0.5, 0.5)) * 0.48;\n"
            + "        vec3 diff2 = f2 - jitter2;\n"
            + "        float dist2 = dot(diff2, diff2);\n"
            + "        float core2 = exp(-dist2 * 125.0) * smoothstep(0.976, 0.999, rnd2.x);\n"
            + "        col += vec3(0.92, 0.94, 0.98) * core2 * 0.56;\n"
            + "    }\n"
            + "    return col;\n"
            + "}\n"
            + "\n"
            + "vec3 geodesicAccel(vec3 p, float h2) {\n"
            + "    float r2 = max(dot(p, p), 0.04);\n"
            + "    float r = sqrt(r2);\n"
            + "    return (-1.5 * h2 / (r2 * r2 * r)) * p;\n"
            + "}\n"
            + "\n"
            + "vec3 computeThemeChroma(vec3 tint) {\n"
            + "    vec3 clamped = clamp(tint, vec3(0.0, 0.0, 0.0), vec3(1.0, 1.0, 1.0));\n"
            + "    float maxC = max(max(clamped.r, clamped.g), clamped.b);\n"
            + "    if (maxC < 0.05) {\n"
            + "        return vec3(1.0, 0.82, 0.52);\n"
            + "    }\n"
            + "    vec3 chroma = clamped / maxC;\n"
            + "    vec3 subtle = mix(vec3(0.92, 0.90, 0.88), chroma, 0.72);\n"
            + "    float luma = max(dot(subtle, vec3(0.299, 0.587, 0.114)), 0.20);\n"
            + "    return clamp(subtle / luma, vec3(0.32, 0.32, 0.32), vec3(1.75, 1.75, 1.75));\n"
            + "}\n"
            + "\n"
            + "vec4 evaluateAccretionDisk(vec3 hit, vec3 rayDir, float spinPhase, vec3 themeCol) {\n"
            + "    float r = length(hit.xz);\n"
            + "    float rIn = 1.82;\n"
            + "    float rOut = 9.60;\n"
            + "    if (r < rIn || r > rOut) {\n"
            + "        return vec4(0.0, 0.0, 0.0, 0.0);\n"
            + "    }\n"
            + "    float normR = clamp((r - rIn) / (rOut - rIn), 0.0, 1.0);\n"
            + "    float angle = atan(hit.z, hit.x);\n"
            + "    float omega = 2.70 / pow(max(r, 1.5), 1.35);\n"
            + "    float theta = angle + spinPhase * omega;\n"
            + "    vec2 uv1 = vec2(normR * 2.35 - spinPhase * 0.032, theta * 0.318309886);\n"
            + "    vec2 uv2 = vec2(normR * 5.20 + spinPhase * 0.021, theta * 0.795774715);\n"
            + "    vec3 tex1 = texture2D(uNoiseTex, uv1).rgb;\n"
            + "    vec3 tex2 = texture2D(uNoiseTex, uv2).rgb;\n"
            + "    float filaments = smoothstep(0.16, 0.88, tex1.r * 0.56 + tex2.g * 0.30 + tex1.b * 0.14);\n"
            + "    float innerFade = smoothstep(rIn, rIn + 0.56, r);\n"
            + "    float outerFade = pow(max(1.0 - normR, 0.0), 1.95);\n"
            + "    float dIsco = (r - 2.26) / 0.42;\n"
            + "    float iscoRing = exp(-dIsco * dIsco) * 0.86;\n"
            + "    float density = (innerFade * outerFade * (0.38 + 0.86 * filaments) + iscoRing) * 0.94;\n"
            + "    vec3 tangent = normalize(vec3(-hit.z, 0.0, hit.x));\n"
            + "    float beta = clamp(0.66 / sqrt(max(r - 0.85, 0.40)), 0.0, 0.78);\n"
            + "    float cosTheta = dot(tangent, -normalize(rayDir));\n"
            + "    float gamma = inversesqrt(max(1.0 - beta * beta, 0.12));\n"
            + "    float doppler = 1.0 / max(gamma * (1.0 - beta * cosTheta), 0.24);\n"
            + "    float beaming = pow(clamp(doppler, 0.28, 2.35), 2.50);\n"
            + "    vec3 cHot = mix(vec3(1.38, 1.36, 1.32), themeCol * 1.24, 0.34);\n"
            + "    vec3 cMid = themeCol * 0.78;\n"
            + "    vec3 cOuter = mix(themeCol * 0.28, themeCol * themeCol * 0.24, 0.55);\n"
            + "    vec3 baseCol = mix(cHot, cMid, smoothstep(0.0, 0.35, normR));\n"
            + "    baseCol = mix(baseCol, cOuter, smoothstep(0.33, 0.94, normR));\n"
            + "    float shiftT = clamp((doppler - 0.74) * 0.64, 0.0, 1.0);\n"
            + "    vec3 beamedCol = mix(baseCol * vec3(0.92, 0.62, 0.48), mix(baseCol, vec3(1.16, 1.20, 1.26), 0.34), shiftT);\n"
            + "    float alpha = clamp(density * clamp(0.42 + 0.50 * beaming, 0.22, 1.55), 0.0, 0.96);\n"
            + "    return vec4(beamedCol * density * beaming * 1.10, alpha);\n"
            + "}\n"
            + "\n"
            + "void main() {\n"
            + "    vec2 uv = (gl_FragCoord.xy - 0.5 * uRes) / max(min(uRes.x, uRes.y), 1.0);\n"
            + "    float e = clamp(uEmergence, 0.0, 1.0);\n"
            + "    float easeOut = 1.0 - pow(1.0 - e, 2.05);\n"
            + "    float menuSettle = smoothstep(0.42, 1.0, e);\n"
            + "    uv.x -= uOffsetX * menuSettle;\n"
            + "\n"
            + "    // Sortie continue depuis l'intérieur de l'Horizon (r = 0.92 #000000 -> orbite éditoriale r = 15.6)\n"
            + "    float camDist = mix(0.92, 15.6, easeOut);\n"
            + "    float elev = mix(0.052, 0.176 + uMouse.y * 0.04 * menuSettle, easeOut);\n"
            + "    float azim = uTime * 0.032 + (1.0 - easeOut) * 0.65 + uMouse.x * 0.07 * menuSettle;\n"
            + "\n"
            + "    vec3 ro = vec3(\n"
            + "        camDist * cos(elev) * sin(azim),\n"
            + "        camDist * sin(elev),\n"
            + "        camDist * cos(elev) * cos(azim)\n"
            + "    );\n"
            + "\n"
            + "    vec3 forward = normalize(-ro);\n"
            + "    vec3 worldUp = vec3(0.0, 1.0, 0.0);\n"
            + "    float roll = mix(0.32, -0.155, easeOut);\n"
            + "    vec3 right0 = normalize(cross(forward, worldUp));\n"
            + "    vec3 up0 = cross(right0, forward);\n"
            + "    vec3 right = right0 * cos(roll) + up0 * sin(roll);\n"
            + "    vec3 up = -right0 * sin(roll) + up0 * cos(roll);\n"
            + "\n"
            + "    float focal = mix(0.64, 1.56, easeOut);\n"
            + "    vec3 rd = normalize(forward * focal + uv.x * right + uv.y * up);\n"
            + "\n"
            + "    vec3 pos = ro;\n"
            + "    vec3 vel = rd;\n"
            + "    vec3 hVec = cross(pos, vel);\n"
            + "    float h2 = dot(hVec, hVec);\n"
            + "\n"
            + "    vec3 accumColor = vec3(0.0, 0.0, 0.0);\n"
            + "    float transmittance = 1.0;\n"
            + "    float captured = 0.0;\n"
            + "    float closestR = 100.0;\n"
            + "    float spinPhase = uTime * 0.56 + (1.0 - easeOut) * 1.95;\n"
            + "    vec3 themeCol = computeThemeChroma(uThemeTint);\n"
            + "\n"
            + "    for (int i = 0; i < 44; i++) {\n"
            + "        float r = length(pos);\n"
            + "        closestR = min(closestR, r);\n"
            + "        if (r <= 1.015) {\n"
            + "            captured = 1.0;\n"
            + "            break;\n"
            + "        }\n"
            + "        if (r > 26.0 && i > 8) {\n"
            + "            break;\n"
            + "        }\n"
            + "        float dt = clamp(0.172 * (r - 0.90), 0.058, 0.96);\n"
            + "        vec3 a1 = geodesicAccel(pos, h2);\n"
            + "        vec3 midPos = pos + vel * (0.5 * dt);\n"
            + "        vec3 midVel = vel + a1 * (0.5 * dt);\n"
            + "        vec3 a2 = geodesicAccel(midPos, h2);\n"
            + "        vec3 prevPos = pos;\n"
            + "        pos += midVel * dt;\n"
            + "        vel = normalize(vel + a2 * dt);\n"
            + "        if (prevPos.y * pos.y <= 0.0) {\n"
            + "            float frac = abs(prevPos.y) / (abs(prevPos.y) + abs(pos.y) + 0.000001);\n"
            + "            vec3 hit = mix(prevPos, pos, frac);\n"
            + "            if (length(hit) > 1.03) {\n"
            + "                vec4 disk = evaluateAccretionDisk(hit, vel, spinPhase, themeCol);\n"
            + "                accumColor += disk.rgb * transmittance;\n"
            + "                transmittance *= (1.0 - disk.a);\n"
            + "                if (transmittance < 0.028) {\n"
            + "                    break;\n"
            + "                }\n"
            + "            }\n"
            + "        }\n"
            + "    }\n"
            + "\n"
            + "    vec3 diskColorRaw = accumColor;\n"
            + "    float diskCoverage = clamp(1.0 - transmittance, 0.0, 1.0);\n"
            + "    float photonGlow = exp(-max(closestR - 1.50, 0.0) * 8.4) * (1.0 - captured);\n"
            + "    vec3 photonCol = mix(vec3(1.05, 1.02, 0.98), themeCol * 0.96, 0.65);\n"
            + "    accumColor += photonCol * photonGlow * 0.42 * transmittance;\n"
            + "\n"
            + "    if (captured < 0.5 && transmittance > 0.01) {\n"
            + "        accumColor += renderStarfield(vel, easeOut) * transmittance;\n"
            + "    }\n"
            + "\n"
            + "    // ACES Filmic Tone Mapping Curve fit by Krzysztof Narkowicz\n"
            + "    vec3 x = max(vec3(0.0, 0.0, 0.0), accumColor);\n"
            + "    vec3 mapped = (x * (2.51 * x + vec3(0.03, 0.03, 0.03))) / (x * (2.43 * x + vec3(0.59, 0.59, 0.59)) + vec3(0.14, 0.14, 0.14));\n"
            + "    mapped = pow(clamp(mapped, 0.0, 1.0), vec3(0.92, 0.92, 0.92));\n"
            + "\n"
            + "    float lightMix = clamp(uLightMode, 0.0, 1.0);\n"
            + "    if (lightMix > 0.001) {\n"
            + "        // Horizon Daylight atmosphérique (#E6ECF6 -> #D7E2F2) + éclipse lumineuse cobalt/argent\n"
            + "        float screenY = clamp(gl_FragCoord.y / max(uRes.y, 1.0), 0.0, 1.0);\n"
            + "        vec3 daySky = mix(vec3(0.843, 0.886, 0.949), vec3(0.902, 0.925, 0.965), smoothstep(0.0, 1.0, screenY));\n"
            + "        float radDist = length(uv);\n"
            + "        float sunHalo = exp(-radDist * radDist * 2.35);\n"
            + "        daySky = mix(daySky, vec3(0.945, 0.965, 0.992), sunHalo * 0.44);\n"
            + "\n"
            + "        float impactNorm = clamp(sqrt(max(h2, 0.0)) / 2.598, 0.0, 1.0);\n"
            + "        float limbPow = pow(max(impactNorm, 0.0001), 2.15);\n"
            + "        vec3 eclipseCore = mix(vec3(0.765, 0.827, 0.914), vec3(0.545, 0.675, 0.870), limbPow);\n"
            + "        vec3 dayCol = mix(daySky, eclipseCore, captured * transmittance * 0.64);\n"
            + "\n"
            + "        float coronaMist = exp(-max(closestR - 1.50, 0.0) * 2.2) * (1.0 - captured);\n"
            + "        dayCol = mix(dayCol, vec3(0.955, 0.975, 1.000), coronaMist * 0.34 * transmittance);\n"
            + "\n"
            + "        vec3 dSilver = vec3(0.580, 0.639, 0.722);\n"
            + "        vec3 dSky = vec3(0.376, 0.647, 0.980);\n"
            + "        vec3 dRoyal = vec3(0.145, 0.388, 0.922);\n"
            + "        vec3 dGleam = vec3(0.875, 0.930, 1.000);\n"
            + "        float diskLum = clamp(dot(diskColorRaw, vec3(0.299, 0.587, 0.114)), 0.0, 2.6);\n"
            + "        float diskHeat = clamp(diskLum / (0.62 + diskLum), 0.0, 1.0);\n"
            + "        vec3 ringCol = mix(dSilver, dSky, smoothstep(0.08, 0.46, diskHeat));\n"
            + "        ringCol = mix(ringCol, dRoyal, smoothstep(0.40, 0.82, diskHeat));\n"
            + "        ringCol = mix(ringCol, dGleam, smoothstep(0.82, 1.0, diskHeat) * 0.38);\n"
            + "        float ringAlpha = clamp(diskCoverage * (0.34 + 0.42 * diskHeat), 0.0, 0.66);\n"
            + "        dayCol = mix(dayCol, ringCol, ringAlpha);\n"
            + "\n"
            + "        float eclipseRing = exp(-max(closestR - 1.50, 0.0) * 9.2) * (1.0 - captured);\n"
            + "        vec3 photonDayCol = mix(dSky, dRoyal, clamp(eclipseRing * 1.15, 0.0, 1.0));\n"
            + "        dayCol = mix(dayCol, photonDayCol, clamp(eclipseRing * 0.62, 0.0, 0.62) * transmittance);\n"
            + "        float innerRim = smoothstep(0.85, 0.995, impactNorm) * captured;\n"
            + "        dayCol = mix(dayCol, dRoyal, innerRim * 0.24 * transmittance);\n"
            + "\n"
            + "        mapped = mix(mapped, clamp(dayCol, 0.0, 1.0), lightMix);\n"
            + "    }\n"
            + "    mapped *= smoothstep(0.01, 0.16, e);\n"
            + "    gl_FragColor = vec4(mapped, 1.0);\n"
            + "}\n";

    private static final class ShaderBundle {
        int prog;
        int noiseTex;
        int triVaoId = -1;
        int triVboId = -1;
        int geomState = 0; // 0 = non init, 1 = VAO+VBO, 2 = VBO, 3 = client array
        FloatBuffer triBuf = null;
        int uRes = -1;
        int uTime = -1;
        int uEmergence = -1;
        int uMouse = -1;
        int uOffsetX = -1;
        int uThemeTint = -1;
        int uLightMode = -1;
        int uNoise = -1;

        boolean init() {
            int p = 0;
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                if (caps == null || !caps.OpenGL20) {
                    return false;
                }
                p = compileProgram();
                if (p == 0) {
                    return false;
                }
                int tex = createNoiseGlTexture();
                if (tex == 0) {
                    GlStateCache.deleteProgramSafe(p);
                    return false;
                }
                this.prog = p;
                this.noiseTex = tex;
                this.uRes = GL20.glGetUniformLocation(p, "uRes");
                this.uTime = GL20.glGetUniformLocation(p, "uTime");
                this.uEmergence = GL20.glGetUniformLocation(p, "uEmergence");
                this.uMouse = GL20.glGetUniformLocation(p, "uMouse");
                this.uOffsetX = GL20.glGetUniformLocation(p, "uOffsetX");
                this.uThemeTint = GL20.glGetUniformLocation(p, "uThemeTint");
                this.uLightMode = GL20.glGetUniformLocation(p, "uLightMode");
                this.uNoise = GL20.glGetUniformLocation(p, "uNoiseTex");
                return true;
            } catch (Exception | LinkageError t) {
                if (p != 0 && this.prog == 0) {
                    GlStateCache.deleteProgramSafe(p);
                }
                return false;
            }
        }

        private int ensureTriGeometry() {
            if (this.geomState != 0) {
                return this.geomState;
            }
            FloatBuffer buf = BufferUtils.createFloatBuffer(6);
            buf.put(-1.0F).put(-1.0F);
            buf.put(3.0F).put(-1.0F);
            buf.put(-1.0F).put(3.0F);
            buf.flip();
            this.triBuf = buf;

            int vbo = -1;
            int vao = -1;
            boolean boundVao = false;
            boolean boundVbo = false;
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                if (caps != null && caps.OpenGL15) {
                    vbo = GL15.glGenBuffers();
                    if (vbo > 0) {
                        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
                        boundVbo = true;
                        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, buf, GL15.GL_STATIC_DRAW);
                        if (caps.OpenGL30) {
                            vao = GL30.glGenVertexArrays();
                            if (vao > 0) {
                                GlStateCache.bindVertexArray(vao);
                                boundVao = true;
                                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
                                GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                                GL11.glVertexPointer(2, GL11.GL_FLOAT, 0, 0L);
                                GlStateCache.unbindVertexArray();
                                boundVao = false;
                            } else {
                                vao = -1;
                            }
                        }
                        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
                        boundVbo = false;
                        this.triVboId = vbo;
                        this.triVaoId = vao;
                        this.geomState = (vao > 0) ? 1 : 2;
                        return this.geomState;
                    }
                }
            } catch (Exception | LinkageError ignored) {
                if (boundVao) {
                    try {
                        GlStateCache.unbindVertexArray();
                    } catch (Exception | LinkageError ignored2) {
                    }
                }
                if (boundVbo) {
                    try {
                        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
                    } catch (Exception | LinkageError ignored2) {
                    }
                }
                vao = GlStateCache.deleteVaoSafe(vao);
                vbo = deleteGl15BufferSafe(vbo);
            } finally {
                GlStateCache.invalidateArrayBuffer();
            }
            this.geomState = 3;
            return this.geomState;
        }

        void draw(int w, int h, float timeSec, float emergence, float mx, float my, float offsetX,
                  float tintR, float tintG, float tintB, float lightMode) {
            if (this.prog <= 0) {
                return;
            }
            int safeW = Math.max(1, w);
            int safeH = Math.max(1, h);
            float safeTime = Float.isFinite(timeSec) ? timeSec : 0.0F;
            float safeEmergence = PureFPSMath.clamp01(emergence);
            float safeMx = Float.isFinite(mx) ? mx : 0.0F;
            float safeMy = Float.isFinite(my) ? my : 0.0F;
            float safeOffX = Float.isFinite(offsetX) ? offsetX : 0.0F;
            float safeTintR = sanitizeTintChannel(tintR, 0.92F);
            float safeTintG = sanitizeTintChannel(tintG, 0.92F);
            float safeTintB = sanitizeTintChannel(tintB, 0.96F);
            float safeLightMode = PureFPSMath.clamp01(Float.isFinite(lightMode) ? lightMode : 0.0F);

            int geomMode = ensureTriGeometry();

            GL11.glMatrixMode(GL11.GL_PROJECTION);
            GL11.glPushMatrix();
            GL11.glLoadIdentity();
            GL11.glMatrixMode(GL11.GL_MODELVIEW);
            GL11.glPushMatrix();
            GL11.glLoadIdentity();
            try {
                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                GL11.glEnable(GL11.GL_TEXTURE_2D);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, this.noiseTex);

                GL20.glUseProgram(this.prog);
                try {
                    GL20.glUniform2f(this.uRes, (float) safeW, (float) safeH);
                    GL20.glUniform1f(this.uTime, safeTime);
                    GL20.glUniform1f(this.uEmergence, safeEmergence);
                    GL20.glUniform2f(this.uMouse, safeMx, safeMy);
                    GL20.glUniform1f(this.uOffsetX, safeOffX);
                    if (this.uThemeTint >= 0) {
                        GL20.glUniform3f(this.uThemeTint, safeTintR, safeTintG, safeTintB);
                    }
                    if (this.uLightMode >= 0) {
                        GL20.glUniform1f(this.uLightMode, safeLightMode);
                    }
                    GL20.glUniform1i(this.uNoise, 0);

                    if (geomMode == 1 && this.triVaoId > 0) {
                        GlStateCache.bindVertexArray(this.triVaoId);
                        try {
                            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                        } finally {
                            GlStateCache.unbindVertexArray();
                        }
                    } else if (geomMode == 2 && this.triVboId > 0) {
                        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, this.triVboId);
                        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                        try {
                            GL11.glVertexPointer(2, GL11.GL_FLOAT, 0, 0L);
                            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                        } finally {
                            GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
                            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
                            GlStateCache.invalidateArrayBuffer();
                        }
                    } else if (this.triBuf != null) {
                        try {
                            ContextCapabilities caps = GLContext.getCapabilities();
                            if (caps != null && caps.OpenGL15) {
                                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
                                GlStateCache.invalidateArrayBuffer();
                            }
                        } catch (Exception | LinkageError ignored) {
                        }
                        this.triBuf.position(0);
                        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                        try {
                            GL11.glVertexPointer(2, 0, this.triBuf);
                            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                        } finally {
                            GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
                        }
                    }
                } finally {
                    GL20.glUseProgram(0);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
                }
            } finally {
                GL11.glMatrixMode(GL11.GL_MODELVIEW);
                GL11.glPopMatrix();
                GL11.glMatrixMode(GL11.GL_PROJECTION);
                GL11.glPopMatrix();
                GL11.glMatrixMode(GL11.GL_MODELVIEW);
            }
        }

        void deleteNoiseTex() {
            this.noiseTex = GlStateCache.deleteTextureSafe(this.noiseTex);
        }

        void destroy() {
            this.triVaoId = GlStateCache.deleteVaoSafe(this.triVaoId);
            this.triVboId = deleteGl15BufferSafe(this.triVboId);
            this.triBuf = null;
            this.geomState = 0;
            this.prog = GlStateCache.deleteProgramSafe(this.prog);
            deleteNoiseTex();
            this.uRes = -1;
            this.uTime = -1;
            this.uEmergence = -1;
            this.uMouse = -1;
            this.uOffsetX = -1;
            this.uThemeTint = -1;
            this.uLightMode = -1;
            this.uNoise = -1;
        }
    }

    private static float sanitizeTintChannel(float v, float fallback) {
        if (!Float.isFinite(v)) {
            return fallback;
        }
        return PureFPSMath.clamp01(v);
    }

    private static int deleteGl15BufferSafe(int bufferId) {
        if (bufferId > 0) {
            GlStateCache.onBufferDeleted(bufferId);
            try {
                GL15.glDeleteBuffers(bufferId);
            } catch (Exception | LinkageError ignored) {
            }
        }
        return -1;
    }

    // Ressources thread SplashProgress$3 (isolées puis détruites proprement dans clearGL)
    private static final ShaderBundle SPLASH_SHADER = new ShaderBundle();

    // Ressources thread principal (Menu MashClient)
    private static int mainShaderState = 0; // 0 = non init, 1 = prêt, -1 = indisponible
    private static final ShaderBundle MAIN_SHADER = new ShaderBundle();
    private static Framebuffer menuFbo = null;
    private static int blitVaoId = -1;
    private static int blitVboId = -1;
    private static int blitGeomState = 0; // 0 = non init, 1 = VAO+VBO, 2 = VBO, 3 = client array
    private static ByteBuffer blitQuadBuf = null;

    // Continuité temporelle entre le rideau #000000 du Launcher et GuiPureMainMenu
    private static volatile long bootOriginNs = 0L;
    private static volatile float latestEmergence = 0.0F;
    private static long menuAttachMs = -1L;
    private static float menuStartEmergence = 0.0F;
    private static int bootWarmupFrames = 0;
    private static long handoffWaitStartMs = -1L;
    private static boolean bootEmergenceCompleted = false;
    private static float smoothMouseX = 0.0F;
    private static float smoothMouseY = 0.0F;
    private static boolean hasSmoothTint = false;
    private static float smoothTintR = 0.92F;
    private static float smoothTintG = 0.92F;
    private static float smoothTintB = 0.96F;
    private static float smoothLightMode = 0.0F;
    private static long lastMenuFboRenderNs = 0L;

    private static ByteBuffer cachedNoisePixels = null;

    private BlackHoleEmergenceRenderer() {
    }

    public static void resetForBoot() {
        bootOriginNs = System.nanoTime();
        latestEmergence = 0.0F;
        menuAttachMs = -1L;
        menuStartEmergence = 0.0F;
        bootWarmupFrames = 0;
        handoffWaitStartMs = -1L;
        bootEmergenceCompleted = false;
        hasSmoothTint = false;
        smoothLightMode = 0.0F;
        lastMenuFboRenderNs = 0L;
        MashAudioEngine.resetBootState();
    }

    public static boolean hasPresentedInitialBlackFrames() {
        return bootWarmupFrames >= 2 || bootEmergenceCompleted;
    }

    public static boolean isBootEmergenceComplete() {
        return bootEmergenceCompleted;
    }

    public static float computeEmergenceProgress(float startupProgress, long menuElapsedMs) {
        float clampedStartup = PureFPSMath.clamp01(startupProgress);
        if (menuElapsedMs < 0L) {
            return clampedStartup;
        }
        float eased;
        if (clampedStartup <= 0.01F) {
            float t = PureFPSMath.clamp01((float) menuElapsedMs / BOOT_EMERGENCE_MS);
            eased = t * t * (3.0F - 2.0F * t);
        } else {
            float inv = 1.0F - PureFPSMath.clamp01((float) menuElapsedMs / MENU_REMAINING_MS);
            eased = 1.0F - inv * inv * inv;
        }
        return clampedStartup + (1.0F - clampedStartup) * eased;
    }

    public static float computeCameraUiAlpha(float emergence) {
        float e = PureFPSMath.clamp01(emergence);
        if (e <= 0.62F) {
            return 0.0F;
        }
        float x = PureFPSMath.clamp01((e - 0.62F) / 0.36F);
        return x * x * (3.0F - 2.0F * x);
    }

    /**
     * Appelé à 100 FPS constants depuis le thread dédié Forge SplashProgress$3 juste avant Display.update() :
     * aucun blocage pendant la compilation des modèles ni la couture de TextureMap !
     */
    public static void renderSplashThreadFrame(float forgeBarRatio) {
        if (bootOriginNs == 0L) {
            bootOriginNs = System.nanoTime();
            MashAudioEngine.ensurePrewarmed();
        }
        float timeSec = Math.max(0.0F, (float) ((System.nanoTime() - bootOriginNs) * 1.0E-9D));

        float safeBarRatio = PureFPSMath.clamp01(forgeBarRatio);
        float timeCurve = 1.0F - (float) Math.exp(-timeSec * 0.42D);
        float target = Math.min(MAX_SPLASH_EMERGENCE, Math.max(timeCurve * 0.56F, safeBarRatio * MAX_SPLASH_EMERGENCE));
        if (target > latestEmergence) {
            latestEmergence += (target - latestEmergence) * 0.085F;
        } else {
            latestEmergence = Math.min(MAX_SPLASH_EMERGENCE, latestEmergence + 0.0018F);
        }

        int fbW = Math.max(1, Display.getWidth());
        int fbH = Math.max(1, Display.getHeight());

        GL11.glViewport(0, 0, fbW, fbH);
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDisable(GL11.GL_ALPHA_TEST);
        GL11.glDisable(GL11.GL_LIGHTING);
        GL11.glDisable(GL11.GL_BLEND);

        if (ensureSplashShader()) {
            UiThemePalette palette = UiThemePalette.current();
            float tr = palette != null ? sanitizeTintChannel(palette.shaderTintR, 0.92F) : 0.92F;
            float tg = palette != null ? sanitizeTintChannel(palette.shaderTintG, 0.92F) : 0.92F;
            float tb = palette != null ? sanitizeTintChannel(palette.shaderTintB, 0.96F) : 0.96F;
            float lightMode = (palette != null && palette.light) ? 1.0F : 0.0F;
            SPLASH_SHADER.draw(fbW, fbH, timeSec, latestEmergence, 0.0F, 0.0F, 0.0F, tr, tg, tb, lightMode);
        } else {
            GL11.glClearColor(0.0F, 0.0F, 0.0F, 1.0F);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
        }
    }

    /**
     * Libère proprement les objets GL du thread SplashProgress$3 avant que Display.getDrawable() ne revienne au thread principal.
     */
    public static void onSplashThreadFinishing() {
        try {
            GL20.glUseProgram(0);
            SPLASH_SHADER.destroy();
            GL11.glClearColor(0.0F, 0.0F, 0.0F, 1.0F);
        } catch (Exception | LinkageError ignored) {
        }
    }

    /**
     * Maintient la fenêtre OpenGL en #000000 pur pendant drawSplashScreen / startGame()
     * (empêche tout affichage prématuré d'une frame statique du trou noir avant l'entrée dans GuiPureMainMenu).
     */
    public static void renderPureBlackBootFrame(Minecraft mc) {
        if (mc == null || !Display.isCreated()) {
            return;
        }
        if (bootOriginNs == 0L) {
            bootOriginNs = System.nanoTime();
        }
        try {
            GL11.glViewport(0, 0, Math.max(1, mc.displayWidth), Math.max(1, mc.displayHeight));
            GL11.glClearColor(0.0F, 0.0F, 0.0F, 1.0F);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
            Display.update();
        } catch (Exception | LinkageError ignored) {
        }
    }

    /**
     * Rendu 240 FPS dans GuiPureMainMenu :
     * 1. Préchauffe le shader + FBO sur 2 frames #000000 pures avant de signaler MENU_ACTIVE au Launcher.
     * 2. Attend que la fenêtre Minecraft ait le focus (plafond 240 ms) pour démarrer l'émergence à e = 0.0 (#000000).
     * 3. Anime l'émergence de 0.0 -> 1.0 sans aucun saut d'image jusqu'au cadrage éditorial (uOffsetX = 0.14).
     */
    public static float renderMenuBackground(Minecraft mc, int guiWidth, int guiHeight, int mouseX, int mouseY) {
        long nowMs = System.currentTimeMillis();
        if (bootOriginNs == 0L) {
            bootOriginNs = System.nanoTime();
        }

        float emergence;
        if (bootEmergenceCompleted) {
            emergence = 1.0F;
            latestEmergence = 1.0F;
        } else if (bootWarmupFrames < 2) {
            bootWarmupFrames++;
            emergence = 0.0F;
            latestEmergence = 0.0F;
        } else if (SeamlessLaunchTransition.isActive()
                && Display.isCreated()
                && !Display.isActive()
                && (handoffWaitStartMs < 0L || (nowMs - handoffWaitStartMs) < 240L)) {
            if (handoffWaitStartMs < 0L) {
                handoffWaitStartMs = nowMs;
            }
            emergence = 0.0F;
            latestEmergence = 0.0F;
        } else {
            if (menuAttachMs < 0L) {
                menuAttachMs = nowMs;
                menuStartEmergence = latestEmergence;
                MashAudioEngine.playBlackHoleEmergenceOnce();
            }
            long elapsedMenuMs = Math.max(0L, nowMs - menuAttachMs);
            emergence = computeEmergenceProgress(menuStartEmergence, elapsedMenuMs);
            latestEmergence = emergence;
            if (emergence >= 0.999F) {
                bootEmergenceCompleted = true;
            }
        }

        float targetMx = guiWidth > 0 ? PureFPSMath.clamp(((float) mouseX / (float) guiWidth) * 2.0F - 1.0F, -1.5F, 1.5F) : 0.0F;
        float targetMy = guiHeight > 0 ? PureFPSMath.clamp(((float) mouseY / (float) guiHeight) * 2.0F - 1.0F, -1.5F, 1.5F) : 0.0F;
        if (!Float.isFinite(smoothMouseX)) smoothMouseX = 0.0F;
        if (!Float.isFinite(smoothMouseY)) smoothMouseY = 0.0F;
        smoothMouseX += (targetMx - smoothMouseX) * 0.07F;
        smoothMouseY += (targetMy - smoothMouseY) * 0.07F;

        int dispW = mc != null ? Math.max(1, mc.displayWidth) : Math.max(1, guiWidth * 2);
        int dispH = mc != null ? Math.max(1, mc.displayHeight) : Math.max(1, guiHeight * 2);
        long nowNs = System.nanoTime();
        float timeSec = Math.max(0.0F, (float) ((nowNs - bootOriginNs) * 1.0E-9D));

        if (ensureMainShader() && OpenGlHelper.isFramebufferEnabled() && mc != null && mc.getFramebuffer() != null) {
            int fboH = Math.min(dispH, MAX_MENU_FBO_HEIGHT);
            int fboW = Math.max(1, Math.min(4096, Math.round((float) dispW * ((float) fboH / (float) dispH))));
            ensureMenuFbo(fboW, fboH);

            if (menuFbo != null) {
                long minIntervalNs = emergence < 0.999F ? 11_111_111L : 16_666_667L;
                boolean shouldRenderShader = bootWarmupFrames <= 2
                        || lastMenuFboRenderNs == 0L
                        || (nowNs - lastMenuFboRenderNs) >= minIntervalNs;
                if (shouldRenderShader) {
                    lastMenuFboRenderNs = nowNs;
                    UiThemePalette palette = UiThemePalette.current();
                    float targetTintR = palette != null ? sanitizeTintChannel(palette.shaderTintR, 0.92F) : 0.92F;
                    float targetTintG = palette != null ? sanitizeTintChannel(palette.shaderTintG, 0.92F) : 0.92F;
                    float targetTintB = palette != null ? sanitizeTintChannel(palette.shaderTintB, 0.96F) : 0.96F;
                    float targetLight = (palette != null && palette.light) ? 1.0F : 0.0F;
                    if (!hasSmoothTint) {
                        smoothTintR = targetTintR;
                        smoothTintG = targetTintG;
                        smoothTintB = targetTintB;
                        smoothLightMode = targetLight;
                        hasSmoothTint = true;
                    } else {
                        smoothTintR += (targetTintR - smoothTintR) * 0.18F;
                        smoothTintG += (targetTintG - smoothTintG) * 0.18F;
                        smoothTintB += (targetTintB - smoothTintB) * 0.18F;
                        smoothLightMode += (targetLight - smoothLightMode) * 0.18F;
                    }
                    menuFbo.bindFramebuffer(true);
                    try {
                        MAIN_SHADER.draw(
                                fboW, fboH, timeSec, emergence,
                                smoothMouseX, -smoothMouseY, 0.14F,
                                smoothTintR, smoothTintG, smoothTintB, smoothLightMode
                        );
                    } finally {
                        GlStateManager.bindTexture(0);
                        GlStateCache.invalidateViewportAndMatrixMode();
                        mc.getFramebuffer().bindFramebuffer(true);
                    }
                }

                GlStateManager.disableDepth();
                GlStateManager.disableAlpha();
                GlStateManager.disableBlend();
                GlStateManager.enableTexture2D();
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                menuFbo.bindFramebufferTexture();

                GL11.glMatrixMode(GL11.GL_PROJECTION);
                GL11.glPushMatrix();
                GL11.glLoadIdentity();
                GL11.glOrtho(0.0D, 1.0D, 1.0D, 0.0D, -1.0D, 1.0D);
                GL11.glMatrixMode(GL11.GL_MODELVIEW);
                GL11.glPushMatrix();
                GL11.glLoadIdentity();
                try {
                    drawMenuBlitQuad();
                } finally {
                    GL11.glMatrixMode(GL11.GL_MODELVIEW);
                    GL11.glPopMatrix();
                    GL11.glMatrixMode(GL11.GL_PROJECTION);
                    GL11.glPopMatrix();
                    GL11.glMatrixMode(GL11.GL_MODELVIEW);
                    GlStateManager.bindTexture(0);
                    GlStateManager.enableAlpha();
                }
                return computeCameraUiAlpha(emergence);
            }
        }

        UiThemePalette fallbackPal = UiThemePalette.current();
        Gui.drawRect(0, 0, guiWidth, guiHeight, (fallbackPal != null && fallbackPal.light) ? 0xFFE8EDF5 : 0xFF000000);
        return computeCameraUiAlpha(emergence);
    }

    private static int ensureBlitGeometry() {
        if (blitGeomState != 0) {
            return blitGeomState;
        }
        // 6 sommets * 16 octets (XY + UV) = 96 octets, statique GL_STATIC_DRAW
        ByteBuffer buf = ByteBuffer.allocateDirect(6 * 16).order(ByteOrder.nativeOrder());
        buf.putFloat(0.0F).putFloat(1.0F).putFloat(0.0F).putFloat(0.0F);
        buf.putFloat(1.0F).putFloat(1.0F).putFloat(1.0F).putFloat(0.0F);
        buf.putFloat(1.0F).putFloat(0.0F).putFloat(1.0F).putFloat(1.0F);
        buf.putFloat(1.0F).putFloat(0.0F).putFloat(1.0F).putFloat(1.0F);
        buf.putFloat(0.0F).putFloat(0.0F).putFloat(0.0F).putFloat(1.0F);
        buf.putFloat(0.0F).putFloat(1.0F).putFloat(0.0F).putFloat(0.0F);
        buf.flip();
        blitQuadBuf = buf;

        int vbo = -1;
        int vao = -1;
        boolean boundVao = false;
        boolean boundVbo = false;
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            if (OpenGlHelper.vboSupported && caps != null && caps.OpenGL15) {
                vbo = OpenGlHelper.glGenBuffers();
                if (vbo > 0) {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
                    boundVbo = true;
                    GL15.glBufferData(GL15.GL_ARRAY_BUFFER, buf, GL15.GL_STATIC_DRAW);
                    if (caps.OpenGL30) {
                        vao = GL30.glGenVertexArrays();
                        if (vao > 0) {
                            GlStateCache.bindVertexArray(vao);
                            boundVao = true;
                            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
                            OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                            GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                            GL11.glVertexPointer(2, GL11.GL_FLOAT, 16, 0L);
                            GL11.glTexCoordPointer(2, GL11.GL_FLOAT, 16, 8L);
                            GlStateCache.unbindVertexArray();
                            boundVao = false;
                        } else {
                            vao = -1;
                        }
                    }
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                    boundVbo = false;
                    blitVboId = vbo;
                    blitVaoId = vao;
                    blitGeomState = (vao > 0) ? 1 : 2;
                    return blitGeomState;
                }
            }
        } catch (Exception | LinkageError ignored) {
            if (boundVao) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored2) {
                }
            }
            if (boundVbo) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored2) {
                }
            }
            GlStateCache.deleteVaoSafe(vao);
            GlStateCache.deleteBufferSafe(vbo);
        }
        blitGeomState = 3;
        return blitGeomState;
    }

    private static void drawMenuBlitQuad() {
        int mode = ensureBlitGeometry();
        if (mode == 1 && blitVaoId > 0) {
            GlStateCache.bindVertexArray(blitVaoId);
            try {
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 6);
            } finally {
                GlStateCache.unbindVertexArray();
            }
            return;
        }
        if (mode == 2 && blitVboId > 0) {
            OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, blitVboId);
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            try {
                GL11.glVertexPointer(2, GL11.GL_FLOAT, 16, 0L);
                GL11.glTexCoordPointer(2, GL11.GL_FLOAT, 16, 8L);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 6);
            } finally {
                GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
            return;
        }
        if (blitQuadBuf != null) {
            if (OpenGlHelper.vboSupported) {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
            OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            try {
                blitQuadBuf.position(0);
                GL11.glVertexPointer(2, GL11.GL_FLOAT, 16, blitQuadBuf);
                blitQuadBuf.position(8);
                GL11.glTexCoordPointer(2, GL11.GL_FLOAT, 16, blitQuadBuf);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 6);
            } finally {
                blitQuadBuf.position(0);
                GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            }
        }
    }

    public static void releaseMenuFramebuffer() {
        lastMenuFboRenderNs = 0L;
        if (menuFbo != null) {
            try {
                menuFbo.deleteFramebuffer();
            } catch (Exception | LinkageError ignored) {
            }
            menuFbo = null;
        }
    }

    public static void releaseMenuResources() {
        releaseMenuFramebuffer();
        MAIN_SHADER.deleteNoiseTex();
        synchronized (BlackHoleEmergenceRenderer.class) {
            cachedNoisePixels = null;
        }
    }

    public static void cleanup() {
        try {
            GL20.glUseProgram(0);
        } catch (Exception | LinkageError ignored) {
        }
        releaseMenuFramebuffer();
        MAIN_SHADER.destroy();
        SPLASH_SHADER.destroy();
        blitVaoId = GlStateCache.deleteVaoSafe(blitVaoId);
        blitVboId = GlStateCache.deleteBufferSafe(blitVboId);
        blitQuadBuf = null;
        blitGeomState = 0;
        mainShaderState = 0;
        synchronized (BlackHoleEmergenceRenderer.class) {
            cachedNoisePixels = null;
        }
    }

    private static void ensureMenuFbo(int w, int h) {
        if (menuFbo != null && menuFbo.framebufferWidth == w && menuFbo.framebufferHeight == h) {
            return;
        }
        releaseMenuFramebuffer();
        try {
            menuFbo = new Framebuffer(w, h, false);
            menuFbo.setFramebufferFilter(GL11.GL_LINEAR);
        } catch (Exception | LinkageError t) {
            menuFbo = null;
        }
    }

    private static boolean ensureSplashShader() {
        return (SPLASH_SHADER.prog != 0 && SPLASH_SHADER.noiseTex != 0) || SPLASH_SHADER.init();
    }

    private static boolean ensureMainShader() {
        if (mainShaderState == 1) {
            if (MAIN_SHADER.prog <= 0) {
                mainShaderState = 0;
            } else {
                if (MAIN_SHADER.noiseTex == 0) {
                    try {
                        MAIN_SHADER.noiseTex = createNoiseGlTexture();
                    } catch (Exception | LinkageError t) {
                        return false;
                    }
                }
                return MAIN_SHADER.noiseTex != 0;
            }
        }
        if (mainShaderState != 0) {
            return false;
        }
        boolean ok = MAIN_SHADER.init();
        mainShaderState = ok ? 1 : -1;
        return ok;
    }

    private static int compileProgram() {
        return GlStateCache.linkProgram(VERTEX_SHADER_SRC, FRAGMENT_SHADER_SRC, "BlackHole");
    }

    /**
     * Pré-calcule une seule fois sur CPU une texture de plasma périodique 512×512 lisse et sans couture (GL_REPEAT) :
     * uniquement utilisée pour les filaments du disque d'accrétion (ZÉRO bruit aléatoire dans l'espace).
     */
    private static synchronized ByteBuffer getOrBuildSeamlessNoisePixels() {
        if (cachedNoisePixels != null) {
            cachedNoisePixels.position(0);
            return cachedNoisePixels;
        }
        ByteBuffer buf = BufferUtils.createByteBuffer(NOISE_SIZE * NOISE_SIZE * 4);
        final float invSize = 1.0F / (float) NOISE_SIZE;
        for (int y = 0; y < NOISE_SIZE; y++) {
            float ny = y * invSize;
            for (int x = 0; x < NOISE_SIZE; x++) {
                float nx = x * invSize;
                float coarse = tileableFbm(nx, ny, 8, 5, 101);
                float fine = tileableFbm(nx, ny, 20, 5, 409);
                float ridge = 1.0F - Math.abs(tileableFbm(nx, ny, 12, 4, 733) * 2.0F - 1.0F);
                buf.put((byte) PureFPSMath.clampByte(coarse * 255.0F))
                   .put((byte) PureFPSMath.clampByte(fine * 255.0F))
                   .put((byte) PureFPSMath.clampByte(ridge * 255.0F))
                   .put((byte) 255);
            }
        }
        buf.flip();
        cachedNoisePixels = buf;
        return buf;
    }

    private static float tileableFbm(float nx, float ny, int basePeriod, int octaves, int seed) {
        final float inv65535 = 1.0F / 65535.0F;
        float sum = 0.0F;
        float amp = 0.52F;
        float norm = 0.0F;
        int period = basePeriod;
        for (int o = 0; o < octaves; o++) {
            float gx = nx * period;
            float gy = ny * period;
            int x0 = (int) gx;
            int y0 = (int) gy;
            float fx = gx - x0;
            float fy = gy - y0;
            float ux = fx * fx * (3.0F - 2.0F * fx);
            float uy = fy * fy * (3.0F - 2.0F * fy);

            int x1 = x0 + 1;
            if (x1 == period) x1 = 0;
            int y1 = y0 + 1;
            if (y1 == period) y1 = 0;

            int octSeed = seed + o * 31;
            float a = (hash2i(x0, y0, octSeed) & 0xFFFF) * inv65535;
            float b = (hash2i(x1, y0, octSeed) & 0xFFFF) * inv65535;
            float c = (hash2i(x0, y1, octSeed) & 0xFFFF) * inv65535;
            float d = (hash2i(x1, y1, octSeed) & 0xFFFF) * inv65535;

            float top = a + (b - a) * ux;
            float bot = c + (d - c) * ux;
            sum += (top + (bot - top) * uy) * amp;
            norm += amp;
            amp *= 0.5F;
            period <<= 1;
        }
        return norm > 0.0F ? sum / norm : 0.0F;
    }

    private static int hash2i(int x, int y, int seed) {
        int h = x * 374761393 + y * 668265263 + seed * 1442695041;
        h = (h ^ (h >>> 13)) * 1274126177;
        return h ^ (h >>> 16);
    }

    private static int createNoiseGlTexture() {
        int tex = GL11.glGenTextures();
        if (tex <= 0) {
            return 0;
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, NOISE_SIZE, NOISE_SIZE, 0,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, getOrBuildSeamlessNoisePixels());
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        return tex;
    }
}
