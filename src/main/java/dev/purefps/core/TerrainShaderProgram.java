package dev.purefps.core;

import net.minecraft.client.renderer.GlStateManager;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GLContext;
import sun.misc.Unsafe;

import java.lang.reflect.Field;

/**
 * Shader GLSL minimal (#version 120, Compatibility Profile OpenGL 2.1–4.6 & Mesa 26.3 Zink) pour les arènes terrain :
 * - Sépare strictement 2 programmes GLSL :
 *   1. {@code solidProgramId} : ZERO {@code discard} -> Hardware Early-Z / Hi-Z 100 % actif sur la passe SOLID !
 *   2. {@code cutoutProgramId} : avec {@code discard} pour CUTOUT_MIPPED, CUTOUT et TRANSLUCENT (alpha-test actif).
 * - Élimine les appels glPushMatrix / glTranslatef / glPopMatrix par arène (remplacés par uRegionOrigin).
 * - Évite les recherches de variantes shader fixed-function sous Zink et évite tout glUseProgram redondant
 *   entre CUTOUT_MIPPED et CUTOUT grâce au cache par programme.
 * - Lit les états GlStateManager côté CPU via Unsafe.objectFieldOffset (0 appel réflexif Field.get* par frame,
 *   0 glGet* / glIsEnabled -> 0 sync mesa_glthread).
 * - Garantit inconditionnellement glUseProgram(0) en sortie de la passe opaque ou dans tout finally/fallback.
 */
public final class TerrainShaderProgram {

    private static final String VS_SRC =
            "#version 120\n"
            + "uniform vec3 uRegionOrigin;\n"
            + "attribute vec3 aSectionOffset;\n"
            + "uniform int uUseRadialFog;\n"
            + "varying vec2 vTexCoord;\n"
            + "varying vec2 vLightCoord;\n"
            + "varying vec4 vColor;\n"
            + "varying float vFogDist;\n"
            + "void main() {\n"
            + "    vec4 eyePos = gl_ModelViewMatrix * vec4(gl_Vertex.xyz + aSectionOffset + uRegionOrigin, 1.0);\n"
            + "    gl_Position = gl_ProjectionMatrix * eyePos;\n"
            + "    vTexCoord = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;\n"
            + "    vLightCoord = (gl_TextureMatrix[1] * gl_MultiTexCoord1).xy;\n"
            + "    vColor = gl_Color;\n"
            + "    vFogDist = (uUseRadialFog != 0) ? length(eyePos.xyz) : abs(eyePos.z);\n"
            + "}\n";

    /**
     * Variante SOLID strictement sans {@code discard} ni écriture {@code gl_FragDepth} :
     * réactive le Hardware Early-Z / Hi-Z sur 100 % du terrain opaque (NVIDIA / AMD / Intel / Zink SPIR-V).
     */
    private static final String FS_SOLID_SRC =
            "#version 120\n"
            + "uniform sampler2D uTexTerrain;\n"
            + "uniform sampler2D uTexLightmap;\n"
            + "uniform int uFogMode;\n"
            + "varying vec2 vTexCoord;\n"
            + "varying vec2 vLightCoord;\n"
            + "varying vec4 vColor;\n"
            + "varying float vFogDist;\n"
            + "void main() {\n"
            + "    vec4 color = texture2D(uTexTerrain, vTexCoord) * vColor;\n"
            + "    color.rgb *= texture2D(uTexLightmap, vLightCoord).rgb;\n"
            + "    if (uFogMode != 0) {\n"
            + "        float fogFactor = 1.0;\n"
            + "        if (uFogMode == 1) {\n"
            + "            float denom = gl_Fog.end - gl_Fog.start;\n"
            + "            fogFactor = (abs(denom) > 0.000001) ? clamp((gl_Fog.end - vFogDist) / denom, 0.0, 1.0) : 1.0;\n"
            + "        } else if (uFogMode == 2) {\n"
            + "            fogFactor = clamp(exp(-gl_Fog.density * vFogDist), 0.0, 1.0);\n"
            + "        } else if (uFogMode == 3) {\n"
            + "            float d = gl_Fog.density * vFogDist;\n"
            + "            fogFactor = clamp(exp(-d * d), 0.0, 1.0);\n"
            + "        }\n"
            + "        color.rgb = mix(gl_Fog.color.rgb, color.rgb, fogFactor);\n"
            + "    }\n"
            + "    gl_FragColor = color;\n"
            + "}\n";

    /**
     * Variante CUTOUT / TRANSLUCENT avec alpha-test {@code discard} pour CUTOUT_MIPPED, CUTOUT et TRANSLUCENT.
     */
    private static final String FS_CUTOUT_SRC =
            "#version 120\n"
            + "uniform sampler2D uTexTerrain;\n"
            + "uniform sampler2D uTexLightmap;\n"
            + "uniform float uAlphaTestRef;\n"
            + "uniform int uFogMode;\n"
            + "varying vec2 vTexCoord;\n"
            + "varying vec2 vLightCoord;\n"
            + "varying vec4 vColor;\n"
            + "varying float vFogDist;\n"
            + "void main() {\n"
            + "    vec4 color = texture2D(uTexTerrain, vTexCoord) * vColor;\n"
            + "    if (color.a <= uAlphaTestRef) {\n"
            + "        discard;\n"
            + "    }\n"
            + "    color.rgb *= texture2D(uTexLightmap, vLightCoord).rgb;\n"
            + "    if (uFogMode != 0) {\n"
            + "        float fogFactor = 1.0;\n"
            + "        if (uFogMode == 1) {\n"
            + "            float denom = gl_Fog.end - gl_Fog.start;\n"
            + "            fogFactor = (abs(denom) > 0.000001) ? clamp((gl_Fog.end - vFogDist) / denom, 0.0, 1.0) : 1.0;\n"
            + "        } else if (uFogMode == 2) {\n"
            + "            fogFactor = clamp(exp(-gl_Fog.density * vFogDist), 0.0, 1.0);\n"
            + "        } else if (uFogMode == 3) {\n"
            + "            float d = gl_Fog.density * vFogDist;\n"
            + "            fogFactor = clamp(exp(-d * d), 0.0, 1.0);\n"
            + "        }\n"
            + "        color.rgb = mix(gl_Fog.color.rgb, color.rgb, fogFactor);\n"
            + "    }\n"
            + "    gl_FragColor = color;\n"
            + "}\n";

    private static int shaderState = 0; // 0 = non initialisé, 1 = prêt, -1 = indisponible

    // Programme SOLID (sans discard -> Early-Z matériel 100 % actif) + cache uniformes propre
    private static int solidProgramId = 0;
    private static int solidOriginLoc = -1;
    private static int solidFogModeLoc = -1;
    private static float solidCachedOriginX = Float.NaN;
    private static float solidCachedOriginY = Float.NaN;
    private static float solidCachedOriginZ = Float.NaN;
    private static int solidCachedFogMode = Integer.MIN_VALUE;

    // Programme CUTOUT (avec discard -> CUTOUT_MIPPED / CUTOUT / TRANSLUCENT) + cache uniformes propre
    private static int cutoutProgramId = 0;
    private static int cutoutOriginLoc = -1;
    private static int cutoutAlphaTestRefLoc = -1;
    private static int cutoutFogModeLoc = -1;
    private static float cutoutCachedOriginX = Float.NaN;
    private static float cutoutCachedOriginY = Float.NaN;
    private static float cutoutCachedOriginZ = Float.NaN;
    private static float cutoutCachedAlphaTestRef = Float.NaN;
    private static int cutoutCachedFogMode = Integer.MIN_VALUE;

    // 0 = aucun programme lié, solidProgramId / cutoutProgramId = actif, -1 = inconnu (force glUseProgram(0))
    private static int boundProgramId = 0;
    private static boolean keepBoundAcrossOpaqueLayers = false;

    // Accès CPU direct (Unsafe.objectFieldOffset) sur les objets d'état statiques de GlStateManager
    // (0 appel réflexif Field.get* par frame, 0 stall glGet*/glIsEnabled)
    private static int reflectState = 0; // 0 = non résolu, 1 = prêt, -1 = indisponible
    private static Unsafe stateUnsafe;
    private static Object alphaStateObj;
    private static Object alphaBoolObj;
    private static Field alphaFuncField;
    private static Field alphaRefField;
    private static long alphaFuncOffset = -1L;
    private static long alphaRefOffset = -1L;

    private static Object fogStateObj;
    private static Object fogBoolObj;
    private static Field fogModeField;
    private static long fogModeOffset = -1L;

    private static Object blendBoolObj;
    private static Object lightingBoolObj;
    private static Object colorLogicBoolObj;
    private static Field boolCurrentStateField;
    private static long boolCurrentStateOffset = -1L;

    private TerrainShaderProgram() {
    }

    static int resolveFogMode(boolean fogEnabled, int glFogMode) {
        if (!fogEnabled) {
            return 0;
        }
        if (glFogMode == GL11.GL_LINEAR) {
            return 1;
        }
        if (glFogMode == GL11.GL_EXP) {
            return 2;
        }
        if (glFogMode == GL11.GL_EXP2) {
            return 3;
        }
        return -1;
    }

    static float resolveAlphaTestRef(boolean alphaEnabled, int alphaFunc, float alphaRef) {
        if (!alphaEnabled) {
            return -1.0F;
        }
        if (alphaFunc == GL11.GL_GREATER && Float.isFinite(alphaRef)) {
            return alphaRef;
        }
        return Float.NaN;
    }

    /**
     * Retourne true lorsque la passe ne nécessite aucun alpha-test ({@code alphaRef < 0.0F})
     * et peut utiliser la variante SOLID sans {@code discard} (Early-Z matériel 100 % actif).
     */
    static boolean shouldUseSolidVariant(float alphaTestRef) {
        return alphaTestRef < 0.0F;
    }

    private static Field findField(Class<?> cls, String mcpName, String srgName) throws NoSuchFieldException {
        try {
            Field f = cls.getDeclaredField(mcpName);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException ignored) {
            Field f = cls.getDeclaredField(srgName);
            f.setAccessible(true);
            return f;
        }
    }

    private static boolean ensureStateReflectionReady() {
        if (reflectState != 0) {
            return reflectState == 1;
        }
        try {
            Class<?> gsm = GlStateManager.class;
            alphaStateObj = findField(gsm, "alphaState", "field_179160_a").get(null);
            fogStateObj = findField(gsm, "fogState", "field_179155_g").get(null);
            Object blendStateObj = findField(gsm, "blendState", "field_179157_e").get(null);
            lightingBoolObj = findField(gsm, "lightingState", "field_179158_b").get(null);
            Object colorLogicStateObj = findField(gsm, "colorLogicState", "field_179165_j").get(null);
            if (alphaStateObj == null || fogStateObj == null || blendStateObj == null
                    || lightingBoolObj == null || colorLogicStateObj == null) {
                reflectState = -1;
                return false;
            }

            Class<?> alphaCls = alphaStateObj.getClass();
            alphaBoolObj = findField(alphaCls, "alphaTest", "field_179208_a").get(alphaStateObj);
            alphaFuncField = findField(alphaCls, "func", "field_179206_b");
            alphaRefField = findField(alphaCls, "ref", "field_179207_c");

            Class<?> fogCls = fogStateObj.getClass();
            fogBoolObj = findField(fogCls, "fog", "field_179049_a").get(fogStateObj);
            fogModeField = findField(fogCls, "mode", "field_179047_b");

            blendBoolObj = findField(blendStateObj.getClass(), "blend", "field_179213_a").get(blendStateObj);
            colorLogicBoolObj = findField(colorLogicStateObj.getClass(), "colorLogicOp", "field_179197_a").get(colorLogicStateObj);
            if (alphaBoolObj == null || fogBoolObj == null || blendBoolObj == null || colorLogicBoolObj == null) {
                reflectState = -1;
                return false;
            }

            boolCurrentStateField = findField(alphaBoolObj.getClass(), "currentState", "field_179201_b");

            // Résolution unique des offsets Unsafe pour lecture directe sans réflexion par frame
            try {
                Field uf = Unsafe.class.getDeclaredField("theUnsafe");
                uf.setAccessible(true);
                Unsafe u = (Unsafe) uf.get(null);
                if (u != null) {
                    boolCurrentStateOffset = u.objectFieldOffset(boolCurrentStateField);
                    fogModeOffset = u.objectFieldOffset(fogModeField);
                    alphaFuncOffset = u.objectFieldOffset(alphaFuncField);
                    alphaRefOffset = u.objectFieldOffset(alphaRefField);
                    stateUnsafe = u;
                }
            } catch (Throwable ignored) {
                stateUnsafe = null;
                boolCurrentStateOffset = -1L;
                fogModeOffset = -1L;
                alphaFuncOffset = -1L;
                alphaRefOffset = -1L;
            }

            reflectState = 1;
            return true;
        } catch (Exception | LinkageError ignored) {
            reflectState = -1;
            return false;
        }
    }

    private static void initStaticSamplers(int prog, boolean radialFog) {
        int texTerrainLoc = GL20.glGetUniformLocation(prog, "uTexTerrain");
        int texLightmapLoc = GL20.glGetUniformLocation(prog, "uTexLightmap");
        int useRadialFogLoc = GL20.glGetUniformLocation(prog, "uUseRadialFog");
        GL20.glUseProgram(prog);
        if (texTerrainLoc >= 0) {
            GL20.glUniform1i(texTerrainLoc, 0);
        }
        if (texLightmapLoc >= 0) {
            GL20.glUniform1i(texLightmapLoc, 1);
        }
        if (useRadialFogLoc >= 0) {
            GL20.glUniform1i(useRadialFogLoc, radialFog ? 1 : 0);
        }
    }

    private static boolean ensureShaderReady() {
        if (shaderState != 0) {
            return shaderState == 1;
        }
        int sProg = 0;
        int cProg = 0;
        boolean bound = false;
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            if (caps == null || !caps.OpenGL20) {
                shaderState = -1;
                return false;
            }
            sProg = GlStateCache.linkProgram(VS_SRC, FS_SOLID_SRC, "TerrainShaderSolid",
                    TranslucentBatch.OFFSET_ATTRIB, "aSectionOffset");
            if (sProg <= 0) {
                shaderState = -1;
                return false;
            }
            cProg = GlStateCache.linkProgram(VS_SRC, FS_CUTOUT_SRC, "TerrainShaderCutout",
                    TranslucentBatch.OFFSET_ATTRIB, "aSectionOffset");
            if (cProg <= 0) {
                GlStateCache.deleteProgramSafe(sProg);
                shaderState = -1;
                return false;
            }

            int sOriginLoc = GL20.glGetUniformLocation(sProg, "uRegionOrigin");
            int sFogLoc = GL20.glGetUniformLocation(sProg, "uFogMode");
            int cOriginLoc = GL20.glGetUniformLocation(cProg, "uRegionOrigin");
            int cAlphaLoc = GL20.glGetUniformLocation(cProg, "uAlphaTestRef");
            int cFogLoc = GL20.glGetUniformLocation(cProg, "uFogMode");
            if (sOriginLoc < 0 || cOriginLoc < 0) {
                GlStateCache.deleteProgramSafe(sProg);
                GlStateCache.deleteProgramSafe(cProg);
                shaderState = -1;
                return false;
            }

            boolean radialFog = caps.GL_NV_fog_distance;
            bound = true;
            initStaticSamplers(sProg, radialFog);
            initStaticSamplers(cProg, radialFog);
            GL20.glUseProgram(0);
            bound = false;

            solidProgramId = sProg;
            solidOriginLoc = sOriginLoc;
            solidFogModeLoc = sFogLoc;
            solidCachedOriginX = Float.NaN;
            solidCachedOriginY = Float.NaN;
            solidCachedOriginZ = Float.NaN;
            solidCachedFogMode = Integer.MIN_VALUE;

            cutoutProgramId = cProg;
            cutoutOriginLoc = cOriginLoc;
            cutoutAlphaTestRefLoc = cAlphaLoc;
            cutoutFogModeLoc = cFogLoc;
            cutoutCachedOriginX = Float.NaN;
            cutoutCachedOriginY = Float.NaN;
            cutoutCachedOriginZ = Float.NaN;
            cutoutCachedAlphaTestRef = Float.NaN;
            cutoutCachedFogMode = Integer.MIN_VALUE;

            boundProgramId = 0;
            shaderState = 1;
            return true;
        } catch (Exception | LinkageError ignored) {
            if (bound) {
                try {
                    GL20.glUseProgram(0);
                } catch (Exception | LinkageError ignored2) {
                }
            }
            GlStateCache.deleteProgramSafe(sProg);
            GlStateCache.deleteProgramSafe(cProg);
            shaderState = -1;
            return false;
        }
    }

    /**
     * Ouvre la portée de réutilisation du programme shader sur les 3 couches opaques consécutives
     * (SOLID -> CUTOUT_MIPPED -> CUTOUT) pour éviter les bascules glUseProgram(0)/glUseProgram(prog) inutiles
     * (en particulier zéro bascule entre CUTOUT_MIPPED et CUTOUT).
     */
    public static void beginOpaqueTerrainPass() {
        keepBoundAcrossOpaqueLayers = true;
    }

    /**
     * Ferme la portée opaque et garantit inconditionnellement glUseProgram(0) si un programme était lié.
     */
    public static void endOpaqueTerrainPass() {
        keepBoundAcrossOpaqueLayers = false;
        forceUnbind();
    }

    private static void forceUnbind() {
        if (boundProgramId != 0) {
            boundProgramId = 0;
            try {
                GL20.glUseProgram(0);
            } catch (Exception | LinkageError ignored) {
            }
        }
    }

    /**
     * Active le shader terrain adapté à la passe courante (SOLID sans discard ou CUTOUT avec discard)
     * si le contexte GL et les états actifs sont compatibles.
     * Retourne false (après déliaison garantie) pour basculer proprement sur le chemin fixed-function existant.
     */
    public static boolean beginLayer() {
        return beginLayer(false);
    }

    /**
     * Active le shader terrain adapté à la passe courante.
     * Lorsque allowBlend est true (couche TRANSLUCENT), GL_BLEND reste autorisé :
     * les deux variantes préservent intégralement {@code color.a = tex.a * vColor.a}.
     */
    public static boolean beginLayer(boolean allowBlend) {
        if (!ensureStateReflectionReady() || !ensureShaderReady() || solidProgramId <= 0 || cutoutProgramId <= 0) {
            forceUnbind();
            return false;
        }
        try {
            boolean blendOn;
            boolean lightingOn;
            boolean colorLogicOn;
            boolean fogEnabled;
            int glFogMode;
            boolean alphaEnabled;
            int alphaFunc;
            float alphaRefVal;

            Unsafe u = stateUnsafe;
            if (u != null && boolCurrentStateOffset >= 0L) {
                blendOn = u.getBoolean(blendBoolObj, boolCurrentStateOffset);
                lightingOn = u.getBoolean(lightingBoolObj, boolCurrentStateOffset);
                colorLogicOn = u.getBoolean(colorLogicBoolObj, boolCurrentStateOffset);
                if ((!allowBlend && blendOn) || lightingOn || colorLogicOn) {
                    forceUnbind();
                    return false;
                }
                fogEnabled = u.getBoolean(fogBoolObj, boolCurrentStateOffset);
                glFogMode = fogEnabled ? u.getInt(fogStateObj, fogModeOffset) : 0;
                alphaEnabled = u.getBoolean(alphaBoolObj, boolCurrentStateOffset);
                alphaFunc = alphaEnabled ? u.getInt(alphaStateObj, alphaFuncOffset) : 0;
                alphaRefVal = alphaEnabled ? u.getFloat(alphaStateObj, alphaRefOffset) : 0.0F;
            } else {
                blendOn = boolCurrentStateField.getBoolean(blendBoolObj);
                lightingOn = boolCurrentStateField.getBoolean(lightingBoolObj);
                colorLogicOn = boolCurrentStateField.getBoolean(colorLogicBoolObj);
                if ((!allowBlend && blendOn) || lightingOn || colorLogicOn) {
                    forceUnbind();
                    return false;
                }
                fogEnabled = boolCurrentStateField.getBoolean(fogBoolObj);
                glFogMode = fogEnabled ? fogModeField.getInt(fogStateObj) : 0;
                alphaEnabled = boolCurrentStateField.getBoolean(alphaBoolObj);
                alphaFunc = alphaEnabled ? alphaFuncField.getInt(alphaStateObj) : 0;
                alphaRefVal = alphaEnabled ? alphaRefField.getFloat(alphaStateObj) : 0.0F;
            }

            int fogMode = resolveFogMode(fogEnabled, glFogMode);
            if (fogMode < 0) {
                forceUnbind();
                return false;
            }

            float alphaRef = resolveAlphaTestRef(alphaEnabled, alphaFunc, alphaRefVal);
            if (Float.isNaN(alphaRef)) {
                forceUnbind();
                return false;
            }

            if (shouldUseSolidVariant(alphaRef)) {
                if (boundProgramId != solidProgramId) {
                    GL20.glUseProgram(solidProgramId);
                    boundProgramId = solidProgramId;
                }
                if (solidFogModeLoc >= 0 && fogMode != solidCachedFogMode) {
                    GL20.glUniform1i(solidFogModeLoc, fogMode);
                    solidCachedFogMode = fogMode;
                }
            } else {
                if (boundProgramId != cutoutProgramId) {
                    GL20.glUseProgram(cutoutProgramId);
                    boundProgramId = cutoutProgramId;
                }
                if (cutoutAlphaTestRefLoc >= 0 && alphaRef != cutoutCachedAlphaTestRef) {
                    GL20.glUniform1f(cutoutAlphaTestRefLoc, alphaRef);
                    cutoutCachedAlphaTestRef = alphaRef;
                }
                if (cutoutFogModeLoc >= 0 && fogMode != cutoutCachedFogMode) {
                    GL20.glUniform1i(cutoutFogModeLoc, fogMode);
                    cutoutCachedFogMode = fogMode;
                }
            }
            return true;
        } catch (Exception | LinkageError ignored) {
            boundProgramId = -1;
            forceUnbind();
            return false;
        }
    }

    public static void setRegionOrigin(float tx, float ty, float tz) {
        int active = boundProgramId;
        if (active == solidProgramId && active > 0) {
            if (solidOriginLoc < 0
                    || (tx == solidCachedOriginX && ty == solidCachedOriginY && tz == solidCachedOriginZ)) {
                return;
            }
            GL20.glUniform3f(solidOriginLoc, tx, ty, tz);
            solidCachedOriginX = tx;
            solidCachedOriginY = ty;
            solidCachedOriginZ = tz;
        } else if (active == cutoutProgramId && active > 0) {
            if (cutoutOriginLoc < 0
                    || (tx == cutoutCachedOriginX && ty == cutoutCachedOriginY && tz == cutoutCachedOriginZ)) {
                return;
            }
            GL20.glUniform3f(cutoutOriginLoc, tx, ty, tz);
            cutoutCachedOriginX = tx;
            cutoutCachedOriginY = ty;
            cutoutCachedOriginZ = tz;
        }
    }

    /**
     * Termine une couche terrain : conserve le programme lié si {@code allowKeepBound && keepBoundAcrossOpaqueLayers},
     * sinon exécute immédiatement {@code glUseProgram(0)}.
     */
    public static void endLayer(boolean allowKeepBound) {
        if (allowKeepBound && keepBoundAcrossOpaqueLayers) {
            return;
        }
        forceUnbind();
    }

    public static void endLayer() {
        forceUnbind();
    }

    public static void cleanup() {
        keepBoundAcrossOpaqueLayers = false;
        forceUnbind();
        solidProgramId = GlStateCache.deleteProgramSafe(solidProgramId);
        solidOriginLoc = -1;
        solidFogModeLoc = -1;
        solidCachedOriginX = Float.NaN;
        solidCachedOriginY = Float.NaN;
        solidCachedOriginZ = Float.NaN;
        solidCachedFogMode = Integer.MIN_VALUE;

        cutoutProgramId = GlStateCache.deleteProgramSafe(cutoutProgramId);
        cutoutOriginLoc = -1;
        cutoutAlphaTestRefLoc = -1;
        cutoutFogModeLoc = -1;
        cutoutCachedOriginX = Float.NaN;
        cutoutCachedOriginY = Float.NaN;
        cutoutCachedOriginZ = Float.NaN;
        cutoutCachedAlphaTestRef = Float.NaN;
        cutoutCachedFogMode = Integer.MIN_VALUE;

        shaderState = 0;
    }
}
