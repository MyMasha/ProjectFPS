package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.ParticleBatcher;
import dev.purefps.core.ParticlePhysicsHelper;
import dev.purefps.module.MashFlags;
import net.minecraft.client.particle.EntityFX;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.entity.Entity;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Optimisations directes sur {@link EntityFX} (particules purement client, zéro impact sur entités normales) :
 * 1. Surcharge directe de {@code moveEntity} via {@link ParticlePhysicsHelper} (0 CallbackInfo).
 * 2. {@code @Overwrite} sur {@code renderParticle} : écrit directement les 4 sommets 28o dans {@link ParticleBatcher}
 *    lorsque le batcher est actif (élimine 20 appels virtuels {@code WorldRenderer}/particule et la double copie RAM),
 *    avec fast-path Fullbright 100 % et repli 100 % identique à Vanilla si le batcher est inactif.
 */
@Mixin(EntityFX.class)
public abstract class MixinEntityFX extends Entity {

    @Shadow
    protected int particleTextureIndexX;

    @Shadow
    protected int particleTextureIndexY;

    @Shadow
    protected float particleScale;

    @Shadow
    protected float particleRed;

    @Shadow
    protected float particleGreen;

    @Shadow
    protected float particleBlue;

    @Shadow
    protected float particleAlpha;

    @Shadow
    protected TextureAtlasSprite particleIcon;

    public MixinEntityFX(World worldIn) {
        super(worldIn);
    }

    @Override
    public void moveEntity(double x, double y, double z) {
        if (PureFPSConfig.enabled && PureFPSConfig.fastParticlePhysics) {
            ParticlePhysicsHelper.moveParticleFast((EntityFX) (Object) this, x, y, z);
            return;
        }
        super.moveEntity(x, y, z);
    }

    /**
     * @author PureFPS
     * @reason Chemin direct zéro-WorldRenderer via ParticleBatcher lorsque la passe particules capture les quads
     */
    @Overwrite
    public void renderParticle(
            WorldRenderer worldRendererIn,
            Entity entityIn,
            float partialTicks,
            float rotationX,
            float rotationZ,
            float rotationYZ,
            float rotationXY,
            float rotationXZ
    ) {
        float u0;
        float u1;
        float v0;
        float v1;
        TextureAtlasSprite icon = this.particleIcon;
        if (icon != null) {
            u0 = icon.getMinU();
            u1 = icon.getMaxU();
            v0 = icon.getMinV();
            v1 = icon.getMaxV();
        } else {
            u0 = (float) this.particleTextureIndexX / 16.0F;
            u1 = u0 + 0.0624375F;
            v0 = (float) this.particleTextureIndexY / 16.0F;
            v1 = v0 + 0.0624375F;
        }

        float scale = 0.1F * this.particleScale;
        float cx = (float) (this.prevPosX + (this.posX - this.prevPosX) * (double) partialTicks - EntityFX.interpPosX);
        float cy = (float) (this.prevPosY + (this.posY - this.prevPosY) * (double) partialTicks - EntityFX.interpPosY);
        float cz = (float) (this.prevPosZ + (this.posZ - this.prevPosZ) * (double) partialTicks - EntityFX.interpPosZ);

        int combined;
        if (PureFPSConfig.enabled
                && (MashFlags.fullbrightEnabled || PureFPSConfig.fullbright)
                && MashFlags.fullbrightStrength >= 99.0F
                && (this.worldObj == null || this.worldObj.getLastLightningBolt() == 0)) {
            combined = 0x00F000F0;
        } else {
            combined = this.getBrightnessForRender(partialTicks);
        }

        if (ParticleBatcher.isCapturing()) {
            ParticleBatcher.appendQuad(
                    cx, cy, cz,
                    scale,
                    rotationX, rotationZ, rotationYZ, rotationXY, rotationXZ,
                    u0, v0, u1, v1,
                    this.particleRed, this.particleGreen, this.particleBlue, this.particleAlpha,
                    combined
            );
            return;
        }

        int sky = (combined >> 16) & 65535;
        int blk = combined & 65535;
        float rx = rotationX * scale;
        float rxz = rotationZ * scale;
        float rz = rotationYZ * scale;
        float ryz = rotationXY * scale;
        float rxy = rotationXZ * scale;

        worldRendererIn.pos((double) (cx - rx - ryz), (double) (cy - rxz), (double) (cz - rz - rxy))
                .tex((double) u1, (double) v1)
                .color(this.particleRed, this.particleGreen, this.particleBlue, this.particleAlpha)
                .lightmap(sky, blk)
                .endVertex();
        worldRendererIn.pos((double) (cx - rx + ryz), (double) (cy + rxz), (double) (cz - rz + rxy))
                .tex((double) u1, (double) v0)
                .color(this.particleRed, this.particleGreen, this.particleBlue, this.particleAlpha)
                .lightmap(sky, blk)
                .endVertex();
        worldRendererIn.pos((double) (cx + rx + ryz), (double) (cy + rxz), (double) (cz + rz + rxy))
                .tex((double) u0, (double) v0)
                .color(this.particleRed, this.particleGreen, this.particleBlue, this.particleAlpha)
                .lightmap(sky, blk)
                .endVertex();
        worldRendererIn.pos((double) (cx + rx - ryz), (double) (cy - rxz), (double) (cz + rz - rxy))
                .tex((double) u0, (double) v1)
                .color(this.particleRed, this.particleGreen, this.particleBlue, this.particleAlpha)
                .lightmap(sky, blk)
                .endVertex();
    }
}
