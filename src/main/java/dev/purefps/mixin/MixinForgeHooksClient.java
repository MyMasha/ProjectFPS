package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.SkyColorCache;
import net.minecraft.client.Minecraft;
import net.minecraft.util.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.client.ForgeHooksClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Délègue ForgeHooksClient.getSkyBlendColour à SkyColorCache (corrige skyZ = center.getY()
 * et élimine les allocations BlockPos).
 */
@Mixin(value = ForgeHooksClient.class, remap = false)
public class MixinForgeHooksClient {

    @Inject(method = "getSkyBlendColour", at = @At("HEAD"), cancellable = true, remap = false)
    private static void purefps$cachedSkyBlendColour(World world, BlockPos center, CallbackInfoReturnable<Integer> cir) {
        if (!PureFPSConfig.enabled || world == null || center == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.gameSettings == null || !mc.isCallingFromMinecraftThread()) {
            return;
        }
        cir.setReturnValue(SkyColorCache.getSkyBlendColour(world, center));
    }
}
