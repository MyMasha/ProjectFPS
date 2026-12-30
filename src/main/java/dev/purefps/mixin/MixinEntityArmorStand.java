package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityModelBatcher;
import net.minecraft.block.material.Material;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 1. Cache O(1) 2-bits d'état visibilité/équipement ({@link EntityModelBatcher.ArmorStandStateCache})
 *    maintenu via un bitmask 5-bits sans allocation et invalidé sur setCurrentItemOrArmor / readEntityFromNBT.
 * 2. Court-circuite onUpdate (hologrammes statiques sans équipement ni mouvement), moveEntity, handleWaterMovement
 *    et collideWithNearbyEntities sur les EntityArmorStand invisibles côté client (hologrammes/marqueurs Hypixel),
 *    éliminant des centaines de requêtes AABB/eau/DataWatcher/LivingUpdateEvent par tick.
 */
@Mixin(EntityArmorStand.class)
public abstract class MixinEntityArmorStand extends EntityLivingBase implements EntityModelBatcher.ArmorStandStateCache {

    @Shadow
    @Final
    private ItemStack[] contents;

    @Shadow
    private boolean field_181028_bj;

    @Shadow
    public abstract boolean hasMarker();

    // Bitmask 5-bits des slots équipés (bits 0..4), -1 = sale / à recalculer
    @Unique
    private byte purefps$equipMask = -1;

    @Unique
    private int purefps$equipMaskTick = Integer.MIN_VALUE;

    // Cache 2-bits (0 = FULL, 1 = EMPTY_MARKER, 2 = TEXT_HOLOGRAM, 3 = HEAD_ONLY)
    @Unique
    private byte purefps$cachedKind = -1;

    @Unique
    private boolean purefps$cachedKindInvis = false;

    @Unique
    private boolean purefps$cachedKindAlwaysTag = false;

    public MixinEntityArmorStand(World worldIn) {
        super(worldIn);
    }

    @Unique
    private int purefps$readEquipMask() {
        int mask = this.purefps$equipMask;
        int tick = this.ticksExisted;
        if (mask >= 0 && tick == this.purefps$equipMaskTick) {
            return mask;
        }
        int computed = 0;
        ItemStack[] eq = this.contents;
        if (eq != null) {
            int len = eq.length;
            if (len > 0 && eq[0] != null) computed |= 1;
            if (len > 1 && eq[1] != null) computed |= 2;
            if (len > 2 && eq[2] != null) computed |= 4;
            if (len > 3 && eq[3] != null) computed |= 8;
            if (len > 4 && eq[4] != null) computed |= 16;
        }
        if (computed != mask) {
            this.purefps$cachedKind = -1;
        }
        this.purefps$equipMask = (byte) computed;
        this.purefps$equipMaskTick = tick;
        return computed;
    }

    @Override
    public int purefps$getArmorStandKind() {
        boolean invis = this.isInvisible();
        if (!invis) {
            this.purefps$cachedKindInvis = false;
            this.purefps$cachedKind = (byte) KIND_FULL;
            return KIND_FULL;
        }
        int mask = this.purefps$readEquipMask();
        boolean alwaysTag = this.getAlwaysRenderNameTag();
        byte kind = this.purefps$cachedKind;
        if (kind >= 0
                && this.purefps$cachedKindInvis
                && this.purefps$cachedKindAlwaysTag == alwaysTag) {
            return kind;
        }
        int computed;
        if (mask == 0) {
            computed = alwaysTag ? KIND_TEXT_HOLOGRAM : KIND_EMPTY_MARKER;
        } else if ((mask & 0x0F) == 0) {
            computed = KIND_HEAD_ONLY;
        } else {
            computed = KIND_FULL;
        }
        this.purefps$cachedKindInvis = true;
        this.purefps$cachedKindAlwaysTag = alwaysTag;
        this.purefps$cachedKind = (byte) computed;
        return computed;
    }

    @Override
    public void purefps$invalidateArmorStandKind() {
        this.purefps$equipMask = -1;
        this.purefps$cachedKind = -1;
    }

    @Inject(method = "setCurrentItemOrArmor", at = @At("RETURN"))
    private void purefps$updateEquipMaskBit(int slotIn, ItemStack stack, CallbackInfo ci) {
        int mask = this.purefps$equipMask;
        if (mask >= 0 && slotIn >= 0 && slotIn < 5) {
            int bit = 1 << slotIn;
            int updated = (stack != null) ? (mask | bit) : (mask & ~bit);
            if (updated != mask) {
                this.purefps$equipMask = (byte) updated;
                this.purefps$cachedKind = -1;
            }
            this.purefps$equipMaskTick = this.ticksExisted;
        } else {
            this.purefps$equipMask = -1;
            this.purefps$cachedKind = -1;
        }
    }

    @Inject(method = "readEntityFromNBT", at = @At("RETURN"))
    private void purefps$invalidateEquipMaskOnNbt(NBTTagCompound tagCompund, CallbackInfo ci) {
        this.purefps$equipMask = -1;
        this.purefps$cachedKind = -1;
    }

    @Inject(method = "onUpdate", at = @At("HEAD"), cancellable = true)
    private void purefps$fastStaticHologramTick(CallbackInfo ci) {
        if (!PureFPSConfig.enabled || !PureFPSConfig.fastArmorStands
                || this.worldObj == null || !this.worldObj.isRemote) {
            return;
        }
        // Laisse les 20 premiers ticks vanilla pour la synchronisation initiale (marker, taille, pose, équipement)
        if (this.ticksExisted <= 20
                || !this.isInvisible()
                || this.ridingEntity != null
                || this.riddenByEntity != null
                || this.newPosRotationIncrements > 0
                || this.motionX != 0.0D || this.motionY != 0.0D || this.motionZ != 0.0D
                || this.posX != this.prevPosX || this.posY != this.prevPosY || this.posZ != this.prevPosZ
                || this.hurtTime > 0 || this.deathTime > 0 || this.isBurning()
                || this.posY < -64.0D
                || this.hasMarker() != this.field_181028_bj
                || !this.getActivePotionEffects().isEmpty()) {
            return;
        }
        if (this.purefps$readEquipMask() != 0) {
            return;
        }
        this.ticksExisted++;
        this.purefps$equipMaskTick = this.ticksExisted;
        this.prevPosX = this.posX;
        this.prevPosY = this.posY;
        this.prevPosZ = this.posZ;
        this.lastTickPosX = this.posX;
        this.lastTickPosY = this.posY;
        this.lastTickPosZ = this.posZ;
        this.prevRotationYaw = this.rotationYaw;
        this.prevRotationPitch = this.rotationPitch;
        this.prevRenderYawOffset = this.renderYawOffset;
        this.prevRotationYawHead = this.rotationYawHead;
        ci.cancel();
    }

    @Override
    public void moveEntity(double x, double y, double z) {
        if (PureFPSConfig.enabled && PureFPSConfig.fastArmorStands
                && this.worldObj != null && this.worldObj.isRemote
                && x == 0.0D && y == 0.0D && z == 0.0D && this.isInvisible()) {
            return;
        }
        super.moveEntity(x, y, z);
    }

    @Override
    public boolean handleWaterMovement() {
        if (PureFPSConfig.enabled && PureFPSConfig.fastArmorStands
                && this.worldObj != null && this.worldObj.isRemote
                && this.isInvisible()) {
            return false;
        }
        return super.handleWaterMovement();
    }

    @Override
    public boolean isEntityInsideOpaqueBlock() {
        if (PureFPSConfig.enabled && PureFPSConfig.fastArmorStands
                && this.worldObj != null && this.worldObj.isRemote
                && this.isInvisible()) {
            return false;
        }
        return super.isEntityInsideOpaqueBlock();
    }

    @Override
    public boolean isInsideOfMaterial(Material materialIn) {
        if (PureFPSConfig.enabled && PureFPSConfig.fastArmorStands
                && this.worldObj != null && this.worldObj.isRemote
                && this.isInvisible()) {
            return false;
        }
        return super.isInsideOfMaterial(materialIn);
    }

    @Inject(method = "collideWithNearbyEntities", at = @At("HEAD"), cancellable = true)
    private void purefps$skipHologramCollisions(CallbackInfo ci) {
        if (PureFPSConfig.enabled && PureFPSConfig.fastArmorStands
                && this.worldObj != null && this.worldObj.isRemote
                && this.isInvisible()) {
            ci.cancel();
        }
    }
}
