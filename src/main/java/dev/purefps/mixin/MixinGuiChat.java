package dev.purefps.mixin;

import dev.purefps.client.ui.HypixelChatTabsHelper;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import org.lwjgl.input.Keyboard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiChat.class)
public abstract class MixinGuiChat extends GuiScreen {

    @Shadow
    protected GuiTextField inputField;

    @Inject(method = "drawScreen", at = @At("RETURN"))
    private void purefps$drawHypixelChatTabs(int mouseX, int mouseY, float partialTicks, CallbackInfo ci) {
        if (this.fontRendererObj == null || this.width <= 0 || this.height <= 28) {
            return;
        }
        HypixelChatTabsHelper.renderChatTabs(this.width, this.height, mouseX, mouseY, this.fontRendererObj);
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void purefps$clickHypixelChatTabs(int mouseX, int mouseY, int mouseButton, CallbackInfo ci) {
        if (this.width <= 0 || this.height <= 28) {
            return;
        }
        if (HypixelChatTabsHelper.onMouseClicked(mouseX, mouseY, mouseButton, this.width, this.height)) {
            if (this.inputField != null) {
                this.inputField.setFocused(true);
            }
            ci.cancel();
        }
    }

    @Inject(method = "keyTyped", at = @At("HEAD"), cancellable = true)
    private void purefps$ensureEscapeClosesChat(char typedChar, int keyCode, CallbackInfo ci) {
        if (keyCode == Keyboard.KEY_ESCAPE) {
            if (this.mc != null) {
                this.mc.displayGuiScreen(null);
            }
            ci.cancel();
        }
    }

    @Redirect(
            method = "keyTyped",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/GuiChat;sendChatMessage(Ljava/lang/String;)V")
    )
    private void purefps$routeOutgoingChatMessage(GuiChat self, String msg) {
        if (self == null || msg == null) {
            return;
        }
        HypixelChatTabsHelper.sendRoutedChatMessage(self, msg);
    }
}
