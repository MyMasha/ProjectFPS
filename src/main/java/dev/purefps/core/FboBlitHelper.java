package dev.purefps.core;

import dev.purefps.module.MashFlags;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import java.nio.FloatBuffer;

/**
 * Présentation matérielle haute-fréquence de framebufferMc vers le Backbuffer 0 :
 * - Sur OpenGL natif (non-Vulkan/Zink) : utilise directement le transfert DMA matériel GL30.glBlitFramebuffer
 *   en 1 passe (zéro shader fragment, zéro sampler, zéro transition VAO/VBO, zéro 2e passe RMW alpha ;
 *   sous Win32 natif sans WS_EX_LAYERED ni DWM blur, DWM ignore l'alpha du Backbuffer 0 même si GL_ALPHA_BITS == 8).
 * - Sur Vulkan (Mesa3D Zink / Kopper Win32 WSI) ou si GL30.glBlitFramebuffer est indisponible / échoue :
 *   utilise un triangle plein écran 1-passe via VAO GL30 pré-compilé forçant Alpha = 1.0 afin que
 *   DirectComposition/Kopper (VK_FORMAT_B8G8R8A8_UNORM) reste 100 % opaque.
 */
public final class FboBlitHelper {

    private static final String OPAQUE_VS_SRC =
            "#version 120\n"
            + "uniform vec2 uUvScale;\n"
            + "varying vec2 vUv;\n"
            + "void main() {\n"
            + "    gl_Position = vec4(gl_Vertex.xy, 0.0, 1.0);\n"
            + "    vUv = (gl_Vertex.xy * 0.5 + 0.5) * uUvScale;\n"
            + "}\n";

    private static final String OPAQUE_FS_SRC =
            "#version 120\n"
            + "uniform sampler2D uTex;\n"
            + "varying vec2 vUv;\n"
            + "void main() {\n"
            + "    gl_FragColor = vec4(texture2D(uTex, vUv).rgb, 1.0);\n"
            + "}\n";

    private static final int MAX_BLIT_PROBES = 4;

    private static int gl30State = 0;            // 0 = inconnu, 1 = supporté, -1 = non supporté
    private static int blitProbeState = 0;       // 0 = non vérifié, 1 = vérifié OK, -1 = échec -> fallback shader
    private static int blitProbeAttempts = 0;
    private static int backbufferAlphaState = 0; // 0 = inconnu, 1 = 0 bit alpha, 2 = canal alpha présent
    private static int opaqueShaderState = 0;    // 0 = inconnu, 1 = prêt, -1 = indisponible
    private static int opaqueProgram = 0;
    private static int uUvScaleLoc = -1;
    private static int fullscreenTriVbo = -1;
    private static int fullscreenTriVao = -1;
    private static float cachedUScale = -1.0F;
    private static float cachedVScale = -1.0F;

    private FboBlitHelper() {
    }

    public static boolean canHardwareBlit() {
        if (gl30State == 0) {
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                gl30State = (caps != null && caps.OpenGL30) ? 1 : -1;
            } catch (Exception | LinkageError t) {
                gl30State = -1;
            }
        }
        return gl30State == 1 && blitProbeState != -1;
    }

    /**
     * Retourne true lorsque la présentation doit privilégier le transfert DMA {@code GL30.glBlitFramebuffer} :
     * toujours sur OpenGL natif si GL 3.0 est disponible ; jamais sur Vulkan (Mesa3D Zink) où DirectComposition
     * requiert la passe shader forçant {@code Alpha = 1.0}.
     */
    public static boolean shouldPreferHardwareBlit(boolean vulkanActive) {
        return shouldPreferHardwareBlit(vulkanActive, canHardwareBlit());
    }

    static boolean shouldPreferHardwareBlit(boolean vulkanActive, boolean hardwareBlitSupported) {
        return !vulkanActive && hardwareBlitSupported;
    }

    /**
     * Conservé pour compatibilité API : indique si le Backbuffer 0 rapporte {@code GL_ALPHA_BITS == 0}.
     * Note : sous OpenGL natif Win32 (sans WS_EX_LAYERED / DWM blur), DWM ignore l'alpha du Backbuffer 0
     * même lorsque {@code GL_ALPHA_BITS == 8}, donc {@link #shouldPreferHardwareBlit(boolean)} ne bloque plus
     * le blit DMA matériel sur ce critère.
     */
    public static boolean isBackbufferOpaqueWithoutAlphaClear() {
        if (backbufferAlphaState == 0) {
            try {
                OpenGlHelper.glBindFramebuffer(OpenGlHelper.GL_FRAMEBUFFER, 0);
                int alphaBits = GL11.glGetInteger(GL11.GL_ALPHA_BITS);
                backbufferAlphaState = (alphaBits <= 0) ? 1 : 2;
            } catch (Exception | LinkageError t) {
                backbufferAlphaState = 2;
            }
        }
        return backbufferAlphaState == 1;
    }

    private static boolean ensureOpaqueShaderReady() {
        if (opaqueShaderState != 0) {
            return opaqueShaderState == 1;
        }
        int prog = 0;
        int vbo = -1;
        int vao = -1;
        boolean boundProg = false;
        boolean boundVao = false;
        boolean boundVbo = false;
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            if (caps == null || !caps.OpenGL20 || !OpenGlHelper.vboSupported) {
                opaqueShaderState = -1;
                return false;
            }

            prog = GlStateCache.linkProgram(OPAQUE_VS_SRC, OPAQUE_FS_SRC, null);
            if (prog <= 0) {
                opaqueShaderState = -1;
                return false;
            }

            int texLoc = GL20.glGetUniformLocation(prog, "uTex");
            int uvLoc = GL20.glGetUniformLocation(prog, "uUvScale");
            GL20.glUseProgram(prog);
            boundProg = true;
            if (texLoc >= 0) {
                GL20.glUniform1i(texLoc, 0);
            }
            GL20.glUseProgram(0);
            boundProg = false;

            FloatBuffer triBuf = BufferUtils.createFloatBuffer(6);
            triBuf.put(-1.0F).put(-1.0F);
            triBuf.put(3.0F).put(-1.0F);
            triBuf.put(-1.0F).put(3.0F);
            triBuf.flip();

            vbo = OpenGlHelper.glGenBuffers();
            if (vbo <= 0) {
                prog = GlStateCache.deleteProgramSafe(prog);
                opaqueShaderState = -1;
                return false;
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
            boundVbo = true;
            GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, triBuf, GL15.GL_STATIC_DRAW);

            if (caps.OpenGL30) {
                vao = GL30.glGenVertexArrays();
                if (vao > 0) {
                    GlStateCache.bindVertexArray(vao);
                    boundVao = true;
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
                    GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                    GL11.glVertexPointer(2, GL11.GL_FLOAT, 0, 0L);
                    GlStateCache.unbindVertexArray();
                    boundVao = false;
                } else {
                    vao = -1;
                }
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            boundVbo = false;

            opaqueProgram = prog;
            uUvScaleLoc = uvLoc;
            fullscreenTriVbo = vbo;
            fullscreenTriVao = vao;
            cachedUScale = -1.0F;
            cachedVScale = -1.0F;
            opaqueShaderState = 1;
            return true;
        } catch (Exception | LinkageError t) {
            if (boundVao) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (boundVbo) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (boundProg) {
                try {
                    GL20.glUseProgram(0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            GlStateCache.deleteVaoSafe(vao);
            GlStateCache.deleteBufferSafe(vbo);
            GlStateCache.deleteProgramSafe(prog);
            opaqueShaderState = -1;
            return false;
        }
    }

    /**
     * Copie framebufferTexture vers le Backbuffer 0 en forçant matériellement Alpha = 1.0 sur 100 % des pixels (Vulkan/Zink).
     */
    public static boolean blitOpaqueFullscreen(
            int fboTexId,
            int srcW,
            int srcH,
            int texW,
            int texH,
            int dstW,
            int dstH
    ) {
        if (fboTexId <= 0 || srcW <= 0 || srcH <= 0 || texW <= 0 || texH <= 0 || dstW <= 0 || dstH <= 0) {
            return false;
        }
        if (!ensureOpaqueShaderReady() || opaqueProgram <= 0 || (fullscreenTriVao <= 0 && fullscreenTriVbo <= 0)) {
            if (VulkanBackendHelper.isVulkanActive()) {
                OpenGlHelper.glBindFramebuffer(OpenGlHelper.GL_FRAMEBUFFER, 0);
                GlStateManager.colorMask(false, false, false, true);
                GlStateManager.clearColor(0.0F, 0.0F, 0.0F, 1.0F);
                GlStateManager.clear(GL11.GL_COLOR_BUFFER_BIT);
                GlStateManager.colorMask(true, true, true, true);
            }
            return false;
        }

        OpenGlHelper.glBindFramebuffer(OpenGlHelper.GL_FRAMEBUFFER, 0);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GlStateManager.viewport(0, 0, dstW, dstH);
        GlStateManager.disableDepth();
        GlStateManager.depthMask(false);
        GlStateManager.disableBlend();
        GlStateManager.disableAlpha();
        GlStateManager.disableLighting();
        GlStateManager.disableFog();
        GlStateManager.disableCull();
        GlStateManager.colorMask(true, true, true, true);

        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        GlStateManager.enableTexture2D();
        GlStateManager.bindTexture(fboTexId);
        boolean linearOverride = !MashFlags.fboLinearScale && (srcW != dstW || srcH != dstH);
        if (linearOverride) {
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        }

        float uScale = (float) srcW / (float) texW;
        float vScale = (float) srcH / (float) texH;

        boolean vaoBound = false;
        boolean clientArrayEnabled = false;
        boolean vboBound = false;
        try {
            GL20.glUseProgram(opaqueProgram);
            if (uUvScaleLoc >= 0 && (uScale != cachedUScale || vScale != cachedVScale)) {
                GL20.glUniform2f(uUvScaleLoc, uScale, vScale);
                cachedUScale = uScale;
                cachedVScale = vScale;
            }

            if (fullscreenTriVao > 0) {
                GlStateCache.bindVertexArray(fullscreenTriVao);
                vaoBound = true;
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            } else {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, fullscreenTriVbo);
                vboBound = true;
                GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                clientArrayEnabled = true;
                GL11.glVertexPointer(2, GL11.GL_FLOAT, 0, 0L);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            }
        } finally {
            if (vaoBound) {
                GlStateCache.unbindVertexArray();
            }
            if (clientArrayEnabled) {
                GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            }
            if (vboBound) {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
            GL20.glUseProgram(0);
            if (linearOverride) {
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            }
            GlStateManager.bindTexture(0);
            applyVanillaPostRenderState(dstW, dstH);
        }
        return true;
    }

    /**
     * Copie matérielle directe DMA {@code GL30.glBlitFramebuffer} vers le Backbuffer 0 en 1 seule passe
     * (zéro shader fragment, zéro 2e passe RMW alpha) avec respect de {@link MashFlags#fboLinearScale}.
     * Sonde l'erreur GL une seule fois au démarrage (0 {@code glGetError} en régime établi) et bascule
     * automatiquement sur {@link #blitOpaqueFullscreen} si le pilote rejette le blit.
     */
    public static boolean blitToBackbuffer(int fboId, int srcW, int srcH, int dstW, int dstH) {
        if (fboId <= 0 || srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0 || !canHardwareBlit()) {
            return false;
        }
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GlStateManager.colorMask(true, true, true, true);
        boolean probe = (blitProbeState == 0);
        int preErr = probe ? GL11.glGetError() : GL11.GL_NO_ERROR;
        boolean success = false;
        try {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fboId);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, 0);
            // MashFlags.fboLinearScale == true ("Rendu net / Crisp Scaling") -> GL_NEAREST sans flou ;
            // false -> GL_LINEAR lors d'un redimensionnement.
            int filter = (srcW == dstW && srcH == dstH)
                    ? GL11.GL_NEAREST
                    : (MashFlags.fboLinearScale ? GL11.GL_NEAREST : GL11.GL_LINEAR);
            GL30.glBlitFramebuffer(0, 0, srcW, srcH, 0, 0, dstW, dstH, GL11.GL_COLOR_BUFFER_BIT, filter);
            if (probe) {
                if (preErr == GL11.GL_NO_ERROR) {
                    int postErr = GL11.glGetError();
                    if (postErr != GL11.GL_NO_ERROR) {
                        blitProbeState = -1;
                        gl30State = -1;
                        return false;
                    }
                    blitProbeState = 1;
                } else if (++blitProbeAttempts >= MAX_BLIT_PROBES) {
                    blitProbeState = 1;
                }
            }
            success = true;
            return true;
        } catch (Exception | LinkageError ignored) {
            blitProbeState = -1;
            gl30State = -1;
            return false;
        } finally {
            GlStateCache.invalidateFramebuffer();
            OpenGlHelper.glBindFramebuffer(OpenGlHelper.GL_FRAMEBUFFER, 0);
            if (success) {
                applyVanillaPostRenderState(dstW, dstH);
            }
        }
    }

    /**
     * Aligne l'état OpenGL de sortie sur {@code Framebuffer.framebufferRenderExt(width, height, true)} Vanilla.
     */
    private static void applyVanillaPostRenderState(int dstW, int dstH) {
        GlStateManager.disableDepth();
        GlStateManager.depthMask(true);
        GlStateManager.matrixMode(GL11.GL_PROJECTION);
        GlStateManager.loadIdentity();
        GlStateManager.ortho(0.0D, (double) dstW, (double) dstH, 0.0D, 1000.0D, 3000.0D);
        GlStateManager.matrixMode(GL11.GL_MODELVIEW);
        GlStateManager.loadIdentity();
        GlStateManager.translate(0.0F, 0.0F, -2000.0F);
        GlStateManager.viewport(0, 0, dstW, dstH);
        GlStateManager.enableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableAlpha();
        GlStateManager.disableBlend();
        GlStateManager.enableColorMaterial();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.colorMask(true, true, true, true);
    }

    public static void release() {
        fullscreenTriVao = GlStateCache.deleteVaoSafe(fullscreenTriVao);
        fullscreenTriVbo = GlStateCache.deleteBufferSafe(fullscreenTriVbo);
        opaqueProgram = GlStateCache.deleteProgramSafe(opaqueProgram);
        uUvScaleLoc = -1;
        cachedUScale = -1.0F;
        cachedVScale = -1.0F;
        opaqueShaderState = 0;
        gl30State = 0;
        blitProbeState = 0;
        blitProbeAttempts = 0;
        backbufferAlphaState = 0;
    }

    public static void cleanup() {
        release();
    }

    /**
     * Test P-Vertex mathématiquement exact équivalent au test des 8 sommets de ClippingHelper.isBoxInFrustum,
     * en 1 produit scalaire par plan au lieu de 8 (soit jusqu'à 8x moins de multiplications).
     */
    public static boolean isBoxInFrustumPVertex(
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            double f0x, double f0y, double f0z, double f0w,
            double f1x, double f1y, double f1z, double f1w,
            double f2x, double f2y, double f2z, double f2w,
            double f3x, double f3y, double f3z, double f3w,
            double f4x, double f4y, double f4z, double f4w,
            double f5x, double f5y, double f5z, double f5w
    ) {
        if (f0x * (f0x >= 0.0D ? maxX : minX) + f0y * (f0y >= 0.0D ? maxY : minY) + f0z * (f0z >= 0.0D ? maxZ : minZ) + f0w <= 0.0D) {
            return false;
        }
        if (f1x * (f1x >= 0.0D ? maxX : minX) + f1y * (f1y >= 0.0D ? maxY : minY) + f1z * (f1z >= 0.0D ? maxZ : minZ) + f1w <= 0.0D) {
            return false;
        }
        if (f2x * (f2x >= 0.0D ? maxX : minX) + f2y * (f2y >= 0.0D ? maxY : minY) + f2z * (f2z >= 0.0D ? maxZ : minZ) + f2w <= 0.0D) {
            return false;
        }
        if (f3x * (f3x >= 0.0D ? maxX : minX) + f3y * (f3y >= 0.0D ? maxY : minY) + f3z * (f3z >= 0.0D ? maxZ : minZ) + f3w <= 0.0D) {
            return false;
        }
        if (f4x * (f4x >= 0.0D ? maxX : minX) + f4y * (f4y >= 0.0D ? maxY : minY) + f4z * (f4z >= 0.0D ? maxZ : minZ) + f4w <= 0.0D) {
            return false;
        }
        return !(f5x * (f5x >= 0.0D ? maxX : minX) + f5y * (f5y >= 0.0D ? maxY : minY) + f5z * (f5z >= 0.0D ? maxZ : minZ) + f5w <= 0.0D);
    }
}
