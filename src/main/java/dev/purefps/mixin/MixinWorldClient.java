package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.ClientLightQueue;
import dev.purefps.core.SmartChunkUpdateScheduler;
import net.minecraft.world.World;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.boss.EntityDragon;
import net.minecraft.entity.boss.EntityWither;
import net.minecraft.entity.item.EntityFallingBlock;
import net.minecraft.entity.item.EntityTNTPrimed;
import net.minecraft.entity.projectile.EntityFireball;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.MathHelper;
import net.minecraft.world.WorldSettings;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;
import java.util.Set;

/**
 * 1. Élimine la boucle inutile de 1 000 itérations aléatoires dans WorldClient.doVoidFogParticles.
 * 2. Détecte l'apparition de projectiles/explosifs (Fireball, TNT, FallingBlock, Dragon, Wither visible)
 *    pour dégeler instantanément les chunks concernés dans SmartChunkUpdateScheduler.
 *    (Les changements de blocs S23/S22 sont déjà interceptés une seule fois dans MixinWorld.setBlockState.)
 * 3. Évite previousActiveChunkSet.retainAll(activeChunkSet) (289 lookups + Iterator/tick) lorsque
 *    mc.thePlayer n'a changé ni de chunk ni de renderDistance.
 */
@Mixin(WorldClient.class)
public class MixinWorldClient {

    @Shadow
    @Final
    private Minecraft mc;

    @Unique
    private boolean purefps$retainCacheValid = false;

    @Unique
    private int purefps$retainLastCx = Integer.MIN_VALUE;

    @Unique
    private int purefps$retainLastCz = Integer.MIN_VALUE;

    @Unique
    private int purefps$retainLastRd = Integer.MIN_VALUE;

    @Unique
    private int purefps$retainLastActiveSize = -1;

    @Redirect(
            method = "updateBlocks",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Set;retainAll(Ljava/util/Collection;)Z",
                    remap = false
            )
    )
    private boolean purefps$skipRedundantRetainAll(Set<?> previousActiveSet, Collection<?> activeSet) {
        if (PureFPSConfig.enabled && this.mc != null && this.mc.thePlayer != null && this.mc.gameSettings != null && activeSet != null) {
            EntityPlayer p = this.mc.thePlayer;
            int cx = MathHelper.floor_double(p.posX) >> 4;
            int cz = MathHelper.floor_double(p.posZ) >> 4;
            int rd = this.mc.gameSettings.renderDistanceChunks;
            int activeSize = activeSet.size();
            if (this.purefps$retainCacheValid
                    && activeSize > 0
                    && cx == this.purefps$retainLastCx
                    && cz == this.purefps$retainLastCz
                    && rd == this.purefps$retainLastRd
                    && activeSize == this.purefps$retainLastActiveSize) {
                return false;
            }
            this.purefps$retainLastCx = cx;
            this.purefps$retainLastCz = cz;
            this.purefps$retainLastRd = rd;
            this.purefps$retainLastActiveSize = activeSize;
            this.purefps$retainCacheValid = true;
        } else {
            this.purefps$retainCacheValid = false;
        }
        return previousActiveSet.retainAll(activeSet);
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void purefps$drainClientLightQueue(CallbackInfo ci) {
        if (PureFPSConfig.enabled) {
            ClientLightQueue.drainBudget((World) (Object) this, ClientLightQueue.DEFAULT_TICK_BUDGET_NS);
        } else if (ClientLightQueue.size() > 0) {
            ClientLightQueue.clear();
        }
    }

    @Inject(method = "sendQuittingDisconnectingPacket", at = @At("HEAD"))
    private void purefps$clearClientLightQueueOnQuit(CallbackInfo ci) {
        this.purefps$retainCacheValid = false;
        ClientLightQueue.clear();
    }

    @Inject(method = "doVoidFogParticles", at = @At("HEAD"), cancellable = true)
    private void purefps$skipUselessVoidBarrierLoop(int posX, int posY, int posZ, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || !PureFPSConfig.skipVoidFogLoop) {
            return;
        }
        if (this.mc == null || this.mc.playerController == null || this.mc.thePlayer == null) {
            ci.cancel();
            return;
        }
        if (this.mc.playerController.getCurrentGameType() != WorldSettings.GameType.CREATIVE) {
            ci.cancel();
            return;
        }
        ItemStack held = this.mc.thePlayer.getHeldItem();
        if (held == null || held.getItem() != Item.getItemFromBlock(Blocks.barrier)) {
            ci.cancel();
        }
    }

    @Inject(method = "onEntityAdded", at = @At("HEAD"))
    private void purefps$trackDestructiveEntityAdded(Entity entityIn, CallbackInfo ci) {
        SmartChunkUpdateScheduler.onEntityAdded(entityIn);
    }

    @Inject(method = "onEntityRemoved", at = @At("HEAD"))
    private void purefps$trackDestructiveEntityRemoved(Entity entityIn, CallbackInfo ci) {
        SmartChunkUpdateScheduler.onEntityRemoved(entityIn);
    }

    @Inject(method = "addEntityToWorld", at = @At("HEAD"))
    private void purefps$markExplosiveOrDestructiveEntityUrgent(int entityID, Entity entityToSpawn, CallbackInfo ci) {
        if (PureFPSConfig.enabled && PureFPSConfig.smartChunkUpdates && entityToSpawn != null) {
            if (entityToSpawn instanceof EntityWither && entityToSpawn.isInvisible()) {
                return;
            }
            if (entityToSpawn instanceof EntityFireball
                    || entityToSpawn instanceof EntityTNTPrimed
                    || entityToSpawn instanceof EntityFallingBlock
                    || entityToSpawn instanceof EntityDragon
                    || entityToSpawn instanceof EntityWither) {
                SmartChunkUpdateScheduler.markDestructiveEntityActivity(
                        entityToSpawn.posX,
                        entityToSpawn.posY,
                        entityToSpawn.posZ
                );
            }
        }
    }
}
