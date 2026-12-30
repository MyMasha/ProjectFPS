package dev.purefps.core;

import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.util.Vec3;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GLContext;

import java.nio.Buffer;
import java.nio.FloatBuffer;

/**
 * Cache d'upload unique par contexte OpenGL pour les paramètres invariants de
 * RenderHelper.enableStandardItemLighting() (GL_LIGHT_MODEL_AMBIENT, GL_DIFFUSE/GL_AMBIENT/GL_SPECULAR
 * de GL_LIGHT0 et GL_LIGHT1). Seul GL_POSITION (dépendant de la matrice GL_MODELVIEW courante) est
 * ré-uploadé à chaque appel depuis des buffers directs pré-alloués (0 écriture buffer / 0 alloc).
 */
public final class RenderHelperCache {

    private static final FloatBuffer LIGHT0_POS_BUF;
    private static final FloatBuffer LIGHT1_POS_BUF;
    private static final FloatBuffer DIFFUSE_BUF;
    private static final FloatBuffer AMBIENT_BUF;
    private static final FloatBuffer SPECULAR_BUF;
    private static final FloatBuffer MODEL_AMBIENT_BUF;

    private static Thread cachedThread = null;
    private static volatile boolean invariantsUploaded = false;

    static {
        Vec3 light0Pos = new Vec3(0.20000000298023224D, 1.0D, -0.699999988079071D).normalize();
        Vec3 light1Pos = new Vec3(-0.20000000298023224D, 1.0D, 0.699999988079071D).normalize();

        LIGHT0_POS_BUF = createVec4Buffer((float) light0Pos.xCoord, (float) light0Pos.yCoord, (float) light0Pos.zCoord, 0.0F);
        LIGHT1_POS_BUF = createVec4Buffer((float) light1Pos.xCoord, (float) light1Pos.yCoord, (float) light1Pos.zCoord, 0.0F);
        DIFFUSE_BUF = createVec4Buffer(0.6F, 0.6F, 0.6F, 1.0F);
        AMBIENT_BUF = createVec4Buffer(0.0F, 0.0F, 0.0F, 1.0F);
        SPECULAR_BUF = createVec4Buffer(0.0F, 0.0F, 0.0F, 1.0F);
        MODEL_AMBIENT_BUF = createVec4Buffer(0.4F, 0.4F, 0.4F, 1.0F);
    }

    private RenderHelperCache() {
    }

    private static FloatBuffer createVec4Buffer(float x, float y, float z, float w) {
        FloatBuffer buf = GLAllocation.createDirectFloatBuffer(4);
        buf.put(x).put(y).put(z).put(w);
        ((Buffer) buf).flip();
        return buf;
    }

    public static void reset() {
        cachedThread = null;
        invariantsUploaded = false;
    }

    public static void enableStandardItemLighting() {
        GlStateManager.enableLighting();
        GlStateManager.enableLight(0);
        GlStateManager.enableLight(1);
        GlStateManager.enableColorMaterial();
        GlStateManager.colorMaterial(GL11.GL_FRONT_AND_BACK, GL11.GL_AMBIENT_AND_DIFFUSE);

        // Évite le lookup ThreadLocal GLContext.getCapabilities() sur chaque appel du thread principal
        // une fois les invariants uploadés (invalidé par reset() à la création/fermeture du Display).
        Thread curThread = Thread.currentThread();
        if (!invariantsUploaded || curThread != cachedThread) {
            Object caps = null;
            try {
                caps = GLContext.getCapabilities();
            } catch (Throwable ignored) {
                caps = null;
            }
            GL11.glLight(GL11.GL_LIGHT0, GL11.GL_DIFFUSE, DIFFUSE_BUF);
            GL11.glLight(GL11.GL_LIGHT0, GL11.GL_AMBIENT, AMBIENT_BUF);
            GL11.glLight(GL11.GL_LIGHT0, GL11.GL_SPECULAR, SPECULAR_BUF);
            GL11.glLight(GL11.GL_LIGHT1, GL11.GL_DIFFUSE, DIFFUSE_BUF);
            GL11.glLight(GL11.GL_LIGHT1, GL11.GL_AMBIENT, AMBIENT_BUF);
            GL11.glLight(GL11.GL_LIGHT1, GL11.GL_SPECULAR, SPECULAR_BUF);
            GL11.glLightModel(GL11.GL_LIGHT_MODEL_AMBIENT, MODEL_AMBIENT_BUF);
            if (caps != null) {
                cachedThread = curThread;
                invariantsUploaded = true;
            }
        }

        GL11.glLight(GL11.GL_LIGHT0, GL11.GL_POSITION, LIGHT0_POS_BUF);
        GL11.glLight(GL11.GL_LIGHT1, GL11.GL_POSITION, LIGHT1_POS_BUF);
        GlStateManager.shadeModel(GL11.GL_FLAT);
    }
}
