package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.gui.GuiMashClientMenu;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiVideoSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiVideoSettings.class)
public abstract class MixinGuiVideoSettings extends GuiScreen {

    @org.spongepowered.asm.mixin.Unique
    private static final int MASHCLIENT_BUTTON_ID = 28189;

    @Inject(method = "initGui", at = @At("RETURN"))
    private void purefps$addVideoSettingsButton(CallbackInfo ci) {
        if (this.buttonList == null) {
            return;
        }
        int btnY = this.height - 27;
        for (GuiButton btn : this.buttonList) {
            if (btn == null) {
                continue;
            }
            if (btn.id == MASHCLIENT_BUTTON_ID) {
                return;
            }
            if (btn.id == 200) {
                btn.xPosition = this.width / 2 - 155;
                btn.width = 150;
                btnY = btn.yPosition;
            }
        }
        String profileName = PureFPSConfig.activeProfile != null
                ? PureFPSConfig.activeProfile.getColoredName()
                : "\u00a7fCUSTOM";
        this.buttonList.add(new GuiButton(
                MASHCLIENT_BUTTON_ID,
                this.width / 2 + 5,
                btnY,
                150,
                20,
                "\u00a76MashClient: " + profileName + "\u00a77..."
        ));
    }

    @Inject(method = "actionPerformed", at = @At("HEAD"), cancellable = true)
    private void purefps$onMashClientButtonClicked(GuiButton button, CallbackInfo ci) {
        if (button != null && button.enabled && button.id == MASHCLIENT_BUTTON_ID && this.mc != null) {
            if (this.mc.gameSettings != null) {
                this.mc.gameSettings.saveOptions();
            }
            this.mc.displayGuiScreen(new GuiMashClientMenu(this));
            ci.cancel();
        }
    }
}
