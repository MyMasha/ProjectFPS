package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.MenuUnloadManager;
import dev.purefps.module.MashFlags;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.gui.inventory.GuiContainerCreative;
import net.minecraft.client.renderer.InventoryEffectRenderer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Field;

/**
 * Optimisation des boutiques / coffres / inventaires (GuiContainer) :
 * - Dissocie l'optimisation des reflets en boutique ({@link MashFlags#shopGlintOptEnabled}) de {@code limitDistantGlint}
 *   via {@link MenuUnloadManager#skipShopGlintForCurrentSlot}, quel que soit le profil actif.
 * - Maintient l'inventaire centré lorsque des effets de potion sont actifs ({@link MashFlags#invShiftFixEnabled}).
 * - Protège les accès inventaire/slots/joueur/hotbar contre les NPE et dépassements d'indice.
 */
@Mixin(GuiContainer.class)
public abstract class MixinGuiContainer extends GuiScreen {

    @Unique
    private static volatile Field purefps$creativeSearchField = null;
    @Unique
    private static volatile boolean purefps$creativeSearchFieldResolved = false;

    @Shadow
    public Container inventorySlots;

    @Shadow
    protected int xSize;

    @Shadow
    protected int guiLeft;

    @Shadow
    private Slot theSlot;

    @Unique
    private boolean purefps$prevSkipShopGlint = false;

    @Unique
    private boolean purefps$screenPrevSkipShopGlint = false;

    @Unique
    private void purefps$keepInventoryCentered() {
        if (!PureFPSConfig.enabled || !MashFlags.invShiftFixEnabled) {
            return;
        }
        if (!((Object) this instanceof InventoryEffectRenderer)) {
            return;
        }
        int centered = (this.width - this.xSize) / 2;
        int delta = centered - this.guiLeft;
        if (delta != 0) {
            this.guiLeft = centered;
            if ((Object) this instanceof GuiContainerCreative) {
                purefps$shiftCreativeSearchField(delta);
            }
        }
    }

    @Unique
    private void purefps$shiftCreativeSearchField(int deltaX) {
        if (!purefps$creativeSearchFieldResolved) {
            Field found = null;
            for (Field f : GuiContainerCreative.class.getDeclaredFields()) {
                if (f.getType() == GuiTextField.class) {
                    f.setAccessible(true);
                    found = f;
                    break;
                }
            }
            purefps$creativeSearchField = found;
            purefps$creativeSearchFieldResolved = true;
        }
        Field f = purefps$creativeSearchField;
        if (f != null) {
            try {
                GuiTextField tf = (GuiTextField) f.get(this);
                if (tf != null) {
                    tf.xPosition += deltaX;
                }
            } catch (Exception | LinkageError ignored) {
            }
        }
    }

    @Inject(method = "drawScreen", at = @At("HEAD"), cancellable = true)
    private void purefps$beforeDrawScreen(int mouseX, int mouseY, float partialTicks, CallbackInfo ci) {
        if (this.mc == null || this.mc.thePlayer == null || this.mc.thePlayer.inventory == null
                || this.inventorySlots == null || this.inventorySlots.inventorySlots == null) {
            ci.cancel();
            return;
        }
        this.purefps$keepInventoryCentered();
        this.purefps$screenPrevSkipShopGlint = MenuUnloadManager.skipShopGlintForCurrentSlot;
        MenuUnloadManager.skipShopGlintForCurrentSlot = false;
    }

    @Inject(method = "drawScreen", at = @At("RETURN"))
    private void purefps$afterDrawScreen(int mouseX, int mouseY, float partialTicks, CallbackInfo ci) {
        MenuUnloadManager.skipShopGlintForCurrentSlot = this.purefps$screenPrevSkipShopGlint;
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"))
    private void purefps$centerBeforeMouseClicked(int mouseX, int mouseY, int mouseButton, CallbackInfo ci) {
        this.purefps$keepInventoryCentered();
    }

    @Inject(method = "mouseClickMove", at = @At("HEAD"))
    private void purefps$centerBeforeMouseClickMove(int mouseX, int mouseY, int clickedMouseButton, long timeSinceLastClick, CallbackInfo ci) {
        this.purefps$keepInventoryCentered();
    }

    @Inject(method = "mouseReleased", at = @At("HEAD"))
    private void purefps$centerBeforeMouseReleased(int mouseX, int mouseY, int state, CallbackInfo ci) {
        this.purefps$keepInventoryCentered();
    }

    @Inject(method = "keyTyped", at = @At("HEAD"))
    private void purefps$centerBeforeKeyTyped(char typedChar, int keyCode, CallbackInfo ci) {
        this.purefps$keepInventoryCentered();
    }

    @Inject(method = "drawSlot", at = @At("HEAD"), cancellable = true)
    private void purefps$beforeDrawSlot(Slot slotIn, CallbackInfo ci) {
        if (slotIn == null || this.mc == null || this.mc.thePlayer == null || this.mc.thePlayer.inventory == null) {
            ci.cancel();
            return;
        }
        this.purefps$prevSkipShopGlint = MenuUnloadManager.skipShopGlintForCurrentSlot;
        MenuUnloadManager.skipShopGlintForCurrentSlot = PureFPSConfig.enabled
                && PureFPSConfig.menuWorldUnload
                && MashFlags.shopGlintOptEnabled
                && slotIn != this.theSlot;
    }

    @Inject(method = "drawSlot", at = @At("RETURN"))
    private void purefps$afterDrawSlot(Slot slotIn, CallbackInfo ci) {
        MenuUnloadManager.skipShopGlintForCurrentSlot = this.purefps$prevSkipShopGlint;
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
        MenuUnloadManager.skipShopGlintForCurrentSlot = false;
        if (this.mc == null || this.inventorySlots == null) {
            ci.cancel();
        }
    }

    @Inject(method = "onGuiClosed", at = @At("RETURN"))
    private void purefps$resetSkipGlintOnClose(CallbackInfo ci) {
        MenuUnloadManager.skipShopGlintForCurrentSlot = false;
    }
}
