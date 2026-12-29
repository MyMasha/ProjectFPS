package dev.purefps.core;

import net.minecraft.client.renderer.GlStateManager;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GLContext;

import java.lang.reflect.Field;

/**
 * Shader GLSL minimal (#version 120, Compatibility Profile Mesa 26.3 Zink) pour les arènes terrain :
 * - Élimine les appels glPushMatrix / glTranslatef / glPopMatrix par arène (remplacés par uRegionOrigin).
 * - Évite les recherches de variantes shader fixed-function sous Zink.
 * - Reproduit à l'identique le pipeline MC 1.8.9 : uTexTerrain (unit 0), uTexLightmap (unit 1 via
 *   gl_TextureMatrix[1]), couleur sommet (biome + AO), alpha-test cutout (discard) et fog linéaire/exp/exp2.
 * - Lit les états GlStateManager côté CPU (zéro glGet* / glIsEnabled -> zéro sync mesa_glthread).
 * - Retombe proprement sur le chemin fixed-function si compilation/link/réflexion échoue ou si un état
 *   spécial (blend, lighting, colorLogic, alphaFunc != GL_GREATER) est actif.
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

    private static final String FS_SRC =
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
            + "    vec4 tex = texture2D(uTexTerrain, vTexCoord);\n"
            + "    vec4 color = tex * vColor;\n"
            + "    if (uAlphaTestRef >= 0.0 && color.a <= uAlphaTestRef) {\n"
            + "        discard;\n"
            + "    }\n"
            + "    vec3 light = texture2D(uTexLightmap, vLightCoord).rgb;\n"
            + "    color.rgb *= light;\n"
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
    private static int programId = 0;
    private static int uRegionOriginLoc = -1;
    private static int uAlphaTestRefLoc = -1;
    private static int uFogModeLoc = -1;

    private static float cachedOriginX = Float.NaN;
    private static float cachedOriginY = Float.NaN;
    private static float cachedOriginZ = Float.NaN;
    private static float cachedAlphaTestRef = Float.NaN;
    private static int cachedFogMode = Integer.MIN_VALUE;

    // Cache de réflexion CPU sur les objets d'état statiques de GlStateManager (zéro stall glGet*/glIsEnabled)
    private static int reflectState = 0; // 0 = non résolu, 1 = prêt, -1 = indisponible
    private static Object alphaStateObj;
    private static Object alphaBoolObj;
    private static Field alphaFuncField;
    private static Field alphaRefField;

    private static Object fogStateObj;
    private static Object fogBoolObj;
    private static Field fogModeField;

    private static Object blendBoolObj;
    private static Object lightingBoolObj;
    private static Object colorLogicBoolObj;
    private static Field boolCurrentStateField;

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
            reflectState = 1;
            return true;
        } catch (Exception | LinkageError ignored) {
            reflectState = -1;
            return false;
        }
    }

    private static boolean ensureShaderReady() {
        if (shaderState != 0) {
            return shaderState == 1;
        }
        int prog = 0;
        boolean bound = false;
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            if (caps == null || !caps.OpenGL20) {
                shaderState = -1;
                return false;
            }
            prog = GlStateCache.linkProgram(VS_SRC, FS_SRC, "TerrainShader",
                    TranslucentBatch.OFFSET_ATTRIB, "aSectionOffset");
            if (prog <= 0) {
                shaderState = -1;
                return false;
            }

            int texTerrainLoc = GL20.glGetUniformLocation(prog, "uTexTerrain");
            int texLightmapLoc = GL20.glGetUniformLocation(prog, "uTexLightmap");
            int useRadialFogLoc = GL20.glGetUniformLocation(prog, "uUseRadialFog");
            int originLoc = GL20.glGetUniformLocation(prog, "uRegionOrigin");
            int alphaLoc = GL20.glGetUniformLocation(prog, "uAlphaTestRef");
            int fogLoc = GL20.glGetUniformLocation(prog, "uFogMode");
            if (originLoc < 0) {
                GlStateCache.deleteProgramSafe(prog);
                shaderState = -1;
                return false;
            }

            GL20.glUseProgram(prog);
            bound = true;
            if (texTerrainLoc >= 0) {
                GL20.glUniform1i(texTerrainLoc, 0);
            }
            if (texLightmapLoc >= 0) {
                GL20.glUniform1i(texLightmapLoc, 1);
            }
            if (useRadialFogLoc >= 0) {
                GL20.glUniform1i(useRadialFogLoc, caps.GL_NV_fog_distance ? 1 : 0);
            }
            GL20.glUseProgram(0);
            bound = false;

            programId = prog;
            uRegionOriginLoc = originLoc;
            uAlphaTestRefLoc = alphaLoc;
            uFogModeLoc = fogLoc;
            cachedOriginX = Float.NaN;
            cachedOriginY = Float.NaN;
            cachedOriginZ = Float.NaN;
            cachedAlphaTestRef = Float.NaN;
            cachedFogMode = Integer.MIN_VALUE;
            shaderState = 1;
            return true;
        } catch (Exception | LinkageError ignored) {
            if (bound) {
                try {
                    GL20.glUseProgram(0);
                } catch (Exception | LinkageError ignored2) {
                }
            }
            GlStateCache.deleteProgramSafe(prog);
            shaderState = -1;
            return false;
        }
    }

    /**
     * Active le shader terrain pour la passe courante si le contexte GL et les états actifs sont compatibles.
     * Retourne false pour basculer proprement sur le chemin fixed-function existant.
     */
    public static boolean beginLayer() {
        return beginLayer(false);
    }

    /**
     * Active le shader terrain pour la passe courante.
     * Lorsque allowBlend est true (couche TRANSLUCENT), GL_BLEND reste autorisé :
     * VS_SRC/FS_SRC préservent intégralement color.a = tex.a * vColor.a et discard <= uAlphaTestRef.
     */
    public static boolean beginLayer(boolean allowBlend) {
        if (!ensureStateReflectionReady() || !ensureShaderReady() || programId <= 0) {
            return false;
        }
        try {
            // Garde de sécurité : si un état spécial est actif (blend si non autorisé / lighting / logicOp), fallback fixed-function
            if ((!allowBlend && boolCurrentStateField.getBoolean(blendBoolObj))
                    || boolCurrentStateField.getBoolean(lightingBoolObj)
                    || boolCurrentStateField.getBoolean(colorLogicBoolObj)) {
                return false;
            }

            boolean fogEnabled = boolCurrentStateField.getBoolean(fogBoolObj);
            int fogMode = resolveFogMode(fogEnabled, fogModeField.getInt(fogStateObj));
            if (fogMode < 0) {
                return false;
            }

            boolean alphaEnabled = boolCurrentStateField.getBoolean(alphaBoolObj);
            float alphaRef = resolveAlphaTestRef(
                    alphaEnabled,
                    alphaFuncField.getInt(alphaStateObj),
                    alphaRefField.getFloat(alphaStateObj)
            );
            if (Float.isNaN(alphaRef)) {
                return false;
            }

            GL20.glUseProgram(programId);
            if (uAlphaTestRefLoc >= 0 && alphaRef != cachedAlphaTestRef) {
                GL20.glUniform1f(uAlphaTestRefLoc, alphaRef);
                cachedAlphaTestRef = alphaRef;
            }
            if (uFogModeLoc >= 0 && fogMode != cachedFogMode) {
                GL20.glUniform1i(uFogModeLoc, fogMode);
                cachedFogMode = fogMode;
            }
            return true;
        } catch (Exception | LinkageError ignored) {
            try {
                GL20.glUseProgram(0);
            } catch (Exception | LinkageError ignored2) {
            }
            return false;
        }
    }

    public static void setRegionOrigin(float tx, float ty, float tz) {
        if (programId <= 0 || uRegionOriginLoc < 0) {
            return;
        }
        if (tx == cachedOriginX && ty == cachedOriginY && tz == cachedOriginZ) {
            return;
        }
        GL20.glUniform3f(uRegionOriginLoc, tx, ty, tz);
        cachedOriginX = tx;
        cachedOriginY = ty;
        cachedOriginZ = tz;
    }

    public static void endLayer() {
        try {
            GL20.glUseProgram(0);
        } catch (Exception | LinkageError ignored) {
        }
    }

    public static void cleanup() {
        programId = GlStateCache.deleteProgramSafe(programId);
        uRegionOriginLoc = -1;
        uAlphaTestRefLoc = -1;
        uFogModeLoc = -1;
        cachedOriginX = Float.NaN;
        cachedOriginY = Float.NaN;
        cachedOriginZ = Float.NaN;
        cachedAlphaTestRef = Float.NaN;
        cachedFogMode = Integer.MIN_VALUE;
        shaderState = 0;
    }
}
