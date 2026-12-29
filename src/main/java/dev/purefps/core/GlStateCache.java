package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.opengl.ARBVertexArrayObject;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

/**
 * Cache d'état OpenGL centralisé (zéro allocation) et utilitaires partagés de cycle de vie GL
 * (lightmap GL_TEXTURE1, compilation/link shaders GLSL, destruction sûre de VBO/VAO/programmes)
 * partagés entre MixinOpenGlHelper, MixinGlStateManager, FboBlitHelper et les moteurs VBO/VAO.
 */
public final class GlStateCache {

    public static final int MAX_TEXTURE_UNITS = 32;

    public static int boundArrayBuffer = -1;
    public static int boundVao = -1;
    public static int clientActiveTexture = -1;
    public static int boundFramebuffer = -1;

    private static volatile int vaoCapsState = 0; // 0 = inconnu, 1 = OpenGL30, 2 = ARB_vertex_array_object, -1 = non supporté
    private static int lightmapEnabled = -1;      // tristate : -1 = inconnu, 0 = désactivé, 1 = activé
    private static boolean lightmapMatrixReady = false;

    public static int matrixMode = GL11.GL_MODELVIEW;
    public static boolean matrixModeKnown = false;

    public static int vpX = Integer.MIN_VALUE;
    public static int vpY = Integer.MIN_VALUE;
    public static int vpW = -1;
    public static int vpH = -1;

    public static float fogR = Float.NaN;
    public static float fogG = Float.NaN;
    public static float fogB = Float.NaN;
    public static float fogA = Float.NaN;

    private static float lightmapX = Float.NaN;
    private static float lightmapY = Float.NaN;

    private GlStateCache() {
    }

    public static boolean isValidTextureUnit(int textureUnit) {
        return textureUnit >= 0 && textureUnit < MAX_TEXTURE_UNITS;
    }

    public static void invalidateArrayBuffer() {
        boundArrayBuffer = -1;
    }

    public static void onBufferDeleted(int bufferId) {
        if (bufferId >= 0 && boundArrayBuffer == bufferId) {
            boundArrayBuffer = -1;
        }
    }

    private static int resolveVaoCaps() {
        int s = vaoCapsState;
        if (s != 0) {
            return s;
        }
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            if (caps == null) {
                return -1;
            }
            if (caps.OpenGL30) {
                vaoCapsState = 1;
                return 1;
            }
            if (caps.GL_ARB_vertex_array_object) {
                vaoCapsState = 2;
                return 2;
            }
            vaoCapsState = -1;
            return -1;
        } catch (Exception | LinkageError ignored) {
            return -1;
        }
    }

    public static void bindVertexArray(int vaoId) {
        if (vaoId < 0) {
            return;
        }
        if (PureFPSConfig.enabled && boundVao == vaoId) {
            return;
        }
        int caps = resolveVaoCaps();
        if (caps == 1) {
            GL30.glBindVertexArray(vaoId);
            boundVao = vaoId;
        } else if (caps == 2) {
            ARBVertexArrayObject.glBindVertexArray(vaoId);
            boundVao = vaoId;
        }
    }

    public static void unbindVertexArray() {
        if (PureFPSConfig.enabled && boundVao == 0) {
            return;
        }
        int caps = resolveVaoCaps();
        if (caps == 1) {
            try {
                GL30.glBindVertexArray(0);
                boundVao = 0;
            } catch (Exception | LinkageError ignored) {
                boundVao = -1;
            }
        } else if (caps == 2) {
            try {
                ARBVertexArrayObject.glBindVertexArray(0);
                boundVao = 0;
            } catch (Exception | LinkageError ignored) {
                boundVao = -1;
            }
        }
    }

    public static void onVaoDeleted(int vaoId) {
        if (vaoId > 0 && boundVao == vaoId) {
            boundVao = 0;
        }
    }

    public static boolean isLightmapEnabled() {
        return lightmapEnabled == 1;
    }

    public static boolean isLightmapKnownDisabled() {
        return lightmapEnabled == 0;
    }

    public static void setLightmapEnabled(boolean enabled) {
        lightmapEnabled = enabled ? 1 : 0;
    }

    public static boolean isLightmapMatrixReady() {
        return lightmapMatrixReady;
    }

    public static void setLightmapMatrixReady(boolean ready) {
        lightmapMatrixReady = ready;
    }

    public static void onPopAttrib() {
        boundVao = -1;
        lightmapEnabled = -1;
        lightmapMatrixReady = false;
    }

    public static void invalidateFramebuffer() {
        boundFramebuffer = -1;
    }

    public static void onFramebufferDeleted(int framebufferId) {
        if (framebufferId >= 0 && boundFramebuffer == framebufferId) {
            boundFramebuffer = -1;
        }
    }

    public static void invalidateViewportAndMatrixMode() {
        vpX = Integer.MIN_VALUE;
        vpY = Integer.MIN_VALUE;
        vpW = -1;
        vpH = -1;
        matrixMode = GL11.GL_MODELVIEW;
        matrixModeKnown = false;
        clientActiveTexture = -1;
        fogR = Float.NaN;
        fogG = Float.NaN;
        fogB = Float.NaN;
        fogA = Float.NaN;
        lightmapX = Float.NaN;
        lightmapY = Float.NaN;
    }

    /**
     * Mémorise les dernières coordonnées de lightmap envoyées à OpenGL sur l'unité GL_TEXTURE1
     * durant la frame courante pour éviter les transitions JNI glMultiTexCoord2f identiques.
     */
    public static boolean checkAndUpdateLightmap(float x, float y) {
        if (x == lightmapX && y == lightmapY) {
            return true;
        }
        lightmapX = x;
        lightmapY = y;
        return false;
    }

    public static void invalidateLightmap() {
        lightmapX = Float.NaN;
        lightmapY = Float.NaN;
    }

    public static void invalidateAll() {
        boundArrayBuffer = -1;
        boundVao = -1;
        boundFramebuffer = -1;
        lightmapEnabled = -1;
        lightmapMatrixReady = false;
        vaoCapsState = 0;
        matrixMode = GL11.GL_MODELVIEW;
        invalidateViewportAndMatrixMode();
    }

    /**
     * Compile un shader OpenGL 2.0 (GL_VERTEX_SHADER / GL_FRAGMENT_SHADER).
     * Retourne 0 en cas d'échec après libération immédiate de l'objet shader.
     */
    public static int compileShader(int type, String src, String logTag) {
        if (src == null) {
            return 0;
        }
        int id = GL20.glCreateShader(type);
        if (id <= 0) {
            return 0;
        }
        try {
            GL20.glShaderSource(id, src);
            GL20.glCompileShader(id);
            if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
                if (logTag != null) {
                    System.err.println("[MashClient] " + logTag + " error: " + GL20.glGetShaderInfoLog(id, 2048));
                }
                GL20.glDeleteShader(id);
                return 0;
            }
            return id;
        } catch (RuntimeException | Error t) {
            try {
                GL20.glDeleteShader(id);
            } catch (Exception | LinkageError ignored) {
            }
            throw t;
        }
    }

    /**
     * Compile et lie un programme GLSL (vertex + fragment), avec liaison d'attribut optionnelle avant le link.
     * Retourne 0 en cas d'échec après nettoyage de tous les objets temporaires.
     */
    public static int linkProgram(String vertexSrc, String fragmentSrc, String logTag, int bindAttribIndex, String bindAttribName) {
        if (vertexSrc == null || fragmentSrc == null) {
            return 0;
        }
        int vs = compileShader(GL20.GL_VERTEX_SHADER, vertexSrc, logTag != null ? logTag + " VS" : null);
        if (vs <= 0) {
            return 0;
        }
        int fs = 0;
        int prog = 0;
        try {
            fs = compileShader(GL20.GL_FRAGMENT_SHADER, fragmentSrc, logTag != null ? logTag + " FS" : null);
            if (fs <= 0) {
                return 0;
            }
            prog = GL20.glCreateProgram();
            if (prog <= 0) {
                return 0;
            }
            GL20.glAttachShader(prog, vs);
            GL20.glAttachShader(prog, fs);
            if (bindAttribName != null && bindAttribIndex >= 0) {
                GL20.glBindAttribLocation(prog, bindAttribIndex, bindAttribName);
            }
            GL20.glLinkProgram(prog);
            int status = GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS);
            GL20.glDetachShader(prog, vs);
            GL20.glDetachShader(prog, fs);
            if (status == GL11.GL_FALSE) {
                if (logTag != null) {
                    System.err.println("[MashClient] " + logTag + " Link error: " + GL20.glGetProgramInfoLog(prog, 2048));
                }
                GL20.glDeleteProgram(prog);
                prog = 0;
                return 0;
            }
            int linkedProg = prog;
            prog = 0;
            return linkedProg;
        } finally {
            if (prog > 0) {
                try {
                    GL20.glDeleteProgram(prog);
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (vs > 0) {
                try {
                    GL20.glDeleteShader(vs);
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (fs > 0) {
                try {
                    GL20.glDeleteShader(fs);
                } catch (Exception | LinkageError ignored) {
                }
            }
        }
    }

    public static int linkProgram(String vertexSrc, String fragmentSrc, String logTag) {
        return linkProgram(vertexSrc, fragmentSrc, logTag, -1, null);
    }

    public static int deleteBufferSafe(int bufferId) {
        if (bufferId > 0) {
            onBufferDeleted(bufferId);
            try {
                OpenGlHelper.glDeleteBuffers(bufferId);
            } catch (Exception | LinkageError ignored) {
            }
        }
        return -1;
    }

    public static int deleteVaoSafe(int vaoId) {
        if (vaoId > 0) {
            onVaoDeleted(vaoId);
            try {
                int caps = resolveVaoCaps();
                if (caps == 1) {
                    GL30.glDeleteVertexArrays(vaoId);
                } else if (caps == 2) {
                    ARBVertexArrayObject.glDeleteVertexArrays(vaoId);
                }
            } catch (Exception | LinkageError ignored) {
            }
        }
        return -1;
    }

    public static int deleteProgramSafe(int programId) {
        if (programId > 0) {
            try {
                GL20.glDeleteProgram(programId);
            } catch (Exception | LinkageError ignored) {
            }
        }
        return 0;
    }

    public static int deleteTextureSafe(int textureId) {
        if (textureId > 0) {
            try {
                GL11.glDeleteTextures(textureId);
            } catch (Exception | LinkageError ignored) {
            }
        }
        return 0;
    }
}
