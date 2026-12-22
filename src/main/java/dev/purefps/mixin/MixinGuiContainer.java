package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import dev.purefps.core.RenderContexts;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Optimisation extrême des boutiques BedWars / SkyWars / Coffres (GuiContainer) :
 * - Dans une boutique Hypixel de 54 items enchantés, Vanilla exécute 108 passes matricielles GL_TEXTURE
 *   + blend GL_ONE par frame (chute de FPS brutale à l'ouverture du shop PNJ).
 * - Avec Déchargement Menus Max, seul le slot actuellement survolé conserve l'animation de reflet en profil FPS,
 *   éliminant jusqu'à 106 passes GPU par frame dans les menus d'achat !
 * - Protège également les accès inventaire/slots/joueur/hotbar contre les NPE et dépassements d'indice.
 */
@Mixin(GuiContainer.class)
public abstract class MixinGuiContainer extends GuiScreen {

    @Shadow
    public Container inventorySlots;

    @Shadow
    private Slot theSlot;

    @Unique
    private boolean purefps$prevSkipGlint = false;

    @Unique
    private boolean purefps$screenPrevSkipGlint = false;

    @Inject(method = "drawScreen", at = @At("HEAD"), cancellable = true)
    private void purefps$beforeDrawScreen(int mouseX, int mouseY, float partialTicks, CallbackInfo ci) {
        if (this.mc == null || this.mc.thePlayer == null || this.mc.thePlayer.inventory == null
                || this.inventorySlots == null || this.inventorySlots.inventorySlots == null) {
            ci.cancel();
            return;
        }
        this.purefps$screenPrevSkipGlint = RenderContexts.skipGlintForCurrentItem;
    }

    @Inject(method = "drawScreen", at = @At("RETURN"))
    private void purefps$afterDrawScreen(int mouseX, int mouseY, float partialTicks, CallbackInfo ci) {
        RenderContexts.skipGlintForCurrentItem = this.purefps$screenPrevSkipGlint;
    }

    @Inject(method = "drawSlot", at = @At("HEAD"), cancellable = true)
    private void purefps$beforeDrawSlot(Slot slotIn, CallbackInfo ci) {
        if (slotIn == null || this.mc == null || this.mc.thePlayer == null || this.mc.thePlayer.inventory == null) {
            ci.cancel();
            return;
        }
        this.purefps$prevSkipGlint = RenderContexts.skipGlintForCurrentItem;
        if (PureFPSConfig.enabled
                && PureFPSConfig.menuWorldUnload
                && PureFPSConfig.activeProfile == PureFPSProfile.FPS
                && slotIn != this.theSlot) {
            RenderContexts.skipGlintForCurrentItem = true;
        }
    }

    @Inject(method = "drawSlot", at = @At("RETURN"))
    private void purefps$afterDrawSlot(Slot slotIn, CallbackInfo ci) {
        RenderContexts.skipGlintForCurrentItem = this.purefps$prevSkipGlint;
    }

    @Inject(method = "handleMouseClick", at = @At("HEAD"), cancellable = true)
    private void purefps$guardHandleMouseClick(Slot slotIn, int slotId, int clickedButton, int clickType, CallbackInfo ci) {
        if (this.mc == null || this.mc.thePlayer == null || this.mc.playerController == null || this.inventorySlots == null) {
            ci.cancel();
        }
    }

    @Inject(method = "checkHotbarKeys", at = @At("HEAD"), cancellable = true)
    private void purefps$guardCheckHotbarKeys(int keyCode, CallbackInfoReturnable<Boolean> cir) {
        if (this.mc == null || this.mc.thePlayer == null || this.mc.thePlayer.inventory == null
                || this.mc.gameSettings == null || this.mc.gameSettings.keyBindsHotbar == null
                || this.mc.gameSettings.keyBindsHotbar.length < 9
                || this.inventorySlots == null) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "onGuiClosed", at = @At("HEAD"), cancellable = true)
    private void purefps$guardOnGuiClosed(CallbackInfo ci) {
        RenderContexts.skipGlintForCurrentItem = false;
        if (this.mc == null || this.inventorySlots == null) {
            ci.cancel();
        }
    }

    @Inject(method = "onGuiClosed", at = @At("RETURN"))
    private void purefps$resetSkipGlintOnClose(CallbackInfo ci) {
        RenderContexts.skipGlintForCurrentItem = false;
    }
}
