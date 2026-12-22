package dev.purefps.mixin;

import dev.purefps.client.audio.LowLatencyAudioConfigurator;
import net.minecraft.client.audio.PositionedSoundRecord;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiScreenOptionsSounds;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ajoute un sélecteur de périphérique de sortie audio (Sortie Audio / Audio Output)
 * directement dans le menu Options -> Musique & Sons de Minecraft 1.8.9.
 */
@Mixin(GuiScreenOptionsSounds.class)
public abstract class MixinGuiScreenOptionsSounds extends GuiScreen {

    @Unique
    private static final int PUREFPS_AUDIO_DEVICE_BTN_ID = 28190;

    @Inject(method = "initGui", at = @At("RETURN"))
    private void purefps$addAudioOutputDeviceButton(CallbackInfo ci) {
        if (this.buttonList == null) {
            return;
        }
        int btnX = this.width / 2 - 155;
        int doneY = Math.min(Math.max(24, this.height - 24), this.height / 6 + 168);
        int btnY = Math.min(this.height / 6 + 138, Math.max(0, doneY - 24));
        // Décaler légèrement le bouton "Done" (id = 200) s'il chevauche la ligne du sélecteur audio
        for (GuiButton btn : this.buttonList) {
            if (btn == null) {
                continue;
            }
            if (btn.id == PUREFPS_AUDIO_DEVICE_BTN_ID) {
                return;
            }
            if (btn.id == 200 && Math.abs(btn.yPosition - btnY) < 22) {
                btn.yPosition = doneY;
            }
        }
        String label = LowLatencyAudioConfigurator.getCurrentAudioOutputDisplayLabel();
        this.buttonList.add(new GuiButton(
                PUREFPS_AUDIO_DEVICE_BTN_ID,
                btnX,
                btnY,
                310,
                20,
                label != null ? label : ""
        ));
    }

    @Inject(method = "actionPerformed", at = @At("HEAD"), cancellable = true)
    private void purefps$onAudioOutputDeviceClicked(GuiButton button, CallbackInfo ci) {
        if (button != null && button.enabled && button.id == PUREFPS_AUDIO_DEVICE_BTN_ID) {
            LowLatencyAudioConfigurator.cycleAudioOutputDevice(this.mc);
            String label = LowLatencyAudioConfigurator.getCurrentAudioOutputDisplayLabel();
            button.displayString = label != null ? label : "";
            if (this.mc != null && this.mc.getSoundHandler() != null) {
                this.mc.getSoundHandler().playSound(
                        PositionedSoundRecord.create(new ResourceLocation("gui.button.press"), 1.0F)
                );
            }
            ci.cancel();
        }
    }
}
