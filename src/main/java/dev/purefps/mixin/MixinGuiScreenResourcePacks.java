package dev.purefps.mixin;

import dev.purefps.client.ui.ResourcePackBrowserHelper;
import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiScreenResourcePacks;
import net.minecraft.client.resources.ResourcePackListEntry;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * Remplace intégralement l'écran Vanilla Select Resource Packs (fond terre marron et colonnes étroites)
 * par l'écran moderne MashClient délégué à {@link ResourcePackBrowserHelper.CustomPackScreenController}.
 * Mixin ultra-léger garanti sans {@code <clinit>} ni {@code @Redirect NEW}.
 */
@Mixin(GuiScreenResourcePacks.class)
public abstract class MixinGuiScreenResourcePacks extends GuiScreen {

    @Shadow
    @Final
    private GuiScreen parentScreen;

    @Shadow
    private List<ResourcePackListEntry> availableResourcePacks;

    @Shadow
    private List<ResourcePackListEntry> selectedResourcePacks;

    @Unique
    private ResourcePackBrowserHelper.CustomPackScreenController purefps$controller;

    @Inject(method = "initGui", at = @At("RETURN"))
    private void purefps$onInitGuiReturn(CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.mc == null || this.mc.getResourcePackRepository() == null) {
            return;
        }
        if (this.buttonList != null) {
            this.buttonList.clear();
        }
        if (this.purefps$controller == null) {
            this.purefps$controller = new ResourcePackBrowserHelper.CustomPackScreenController();
        }
        this.purefps$controller.onInitGui(
                (GuiScreenResourcePacks) (Object) this,
                this.mc,
                this.availableResourcePacks,
                this.selectedResourcePacks
        );
    }

    @Inject(method = "drawScreen", at = @At("HEAD"), cancellable = true)
    private void purefps$onDrawScreenHead(int mouseX, int mouseY, float partialTicks, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.purefps$controller == null || this.mc == null) {
            return;
        }
        this.purefps$controller.drawScreen(
                (GuiScreenResourcePacks) (Object) this,
                this.mc,
                this.availableResourcePacks,
                this.selectedResourcePacks
        );
        ci.cancel();
    }

    @Inject(method = "handleMouseInput", at = @At("HEAD"), cancellable = true)
    private void purefps$onHandleMouseInputHead(CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.purefps$controller == null || this.mc == null) {
            return;
        }
        try {
            super.handleMouseInput();
        } catch (IOException ignored) {
        }
        if (this.mc != null && this.mc.currentScreen == (Object) this && this.purefps$controller != null) {
            this.purefps$controller.handleMouseWheel(this.mc);
        }
        ci.cancel();
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void purefps$onMouseClickedHead(int mouseX, int mouseY, int mouseButton, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.purefps$controller == null || this.mc == null) {
            return;
        }
        this.purefps$controller.mouseClicked(
                (GuiScreenResourcePacks) (Object) this,
                this.mc,
                this.parentScreen,
                this.availableResourcePacks,
                this.selectedResourcePacks,
                mouseButton
        );
        ci.cancel();
    }

    @Inject(method = "mouseReleased", at = @At("HEAD"), cancellable = true)
    private void purefps$onMouseReleasedHead(int mouseX, int mouseY, int state, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.purefps$controller == null) {
            return;
        }
        this.purefps$controller.mouseReleased(state);
        ci.cancel();
    }

    @Inject(method = "actionPerformed", at = @At("HEAD"), cancellable = true)
    private void purefps$onActionPerformedHead(GuiButton button, CallbackInfo ci) {
        // Filet de sécurité Windows si l'écran Vanilla est actif (PureFPSConfig.enabled == false)
        if (button != null && button.enabled && button.id == 2 && this.mc != null) {
            File targetDir = ResourcePackBrowserHelper.resolveResourcePacksDir(this.mc, null);
            if (targetDir != null) {
                ResourcePackBrowserHelper.openFolderInFileManager(targetDir);
                ci.cancel();
            }
        }
    }

    @Override
    public void onGuiClosed() {
        if (this.purefps$controller != null) {
            this.purefps$controller.onGuiClosed();
        }
        super.onGuiClosed();
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (PureFPSConfig.enabled && this.purefps$controller != null && this.mc != null) {
            this.purefps$controller.keyTyped(
                    (GuiScreenResourcePacks) (Object) this,
                    this.mc,
                    this.parentScreen,
                    this.availableResourcePacks,
                    this.selectedResourcePacks,
                    typedChar,
                    keyCode
            );
            return;
        }
        super.keyTyped(typedChar, keyCode);
    }
}
