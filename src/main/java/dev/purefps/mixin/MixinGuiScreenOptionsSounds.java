package dev.purefps.mixin;

import dev.purefps.client.audio.LowLatencyAudioConfigurator;
import dev.purefps.client.audio.MashAudioEngine;
import net.minecraft.client.audio.PositionedSoundRecord;
import net.minecraft.client.audio.SoundCategory;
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
 * dans le menu Options -> Musique & Sons de Minecraft 1.8.9, assure la synchronisation
 * immédiate du Master Volume même en pause et pompe les reloads coalescés.
 */
@Mixin(GuiScreenOptionsSounds.class)
public abstract class MixinGuiScreenOptionsSounds extends GuiScreen {

    @Unique
    private static final int PUREFPS_AUDIO_DEVICE_BTN_ID = 28190;

    @Unique
    private float purefps$lastObservedMasterVol = -1.0F;

    @Inject(method = "initGui", at = @At("RETURN"))
    private void purefps$addAudioOutputDeviceButton(CallbackInfo ci) {
        this.purefps$lastObservedMasterVol = -1.0F;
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

    @Inject(method = "drawScreen", at = @At("HEAD"))
    private void purefps$syncAudioStateWhileOptionsOpen(int mouseX, int mouseY, float partialTicks, CallbackInfo ci) {
        if (this.mc != null && this.mc.gameSettings != null) {
            float masterVol = MashAudioEngine.clampVolume(this.mc.gameSettings.getSoundLevel(SoundCategory.MASTER));
            if (this.purefps$lastObservedMasterVol < 0.0F
                    || Math.abs(masterVol - this.purefps$lastObservedMasterVol) > 1.0E-4F) {
                this.purefps$lastObservedMasterVol = masterVol;
                LowLatencyAudioConfigurator.updateTargetMasterGain(masterVol);
                MashAudioEngine.setMasterVolume(masterVol);
            }
        }
        if (LowLatencyAudioConfigurator.hasPendingReload()) {
            LowLatencyAudioConfigurator.pumpPendingReloadIfReady(this.mc);
        }
    }

    @Inject(method = "actionPerformed", at = @At("HEAD"), cancellable = true)
    private void purefps$onAudioOutputDeviceClicked(GuiButton button, CallbackInfo ci) {
        if (button != null && button.enabled && button.id == PUREFPS_AUDIO_DEVICE_BTN_ID) {
            LowLatencyAudioConfigurator.cycleAudioOutputDevice(this.mc);
            String label = LowLatencyAudioConfigurator.getCurrentAudioOutputDisplayLabel();
            button.displayString = label != null ? label : "";
            if (!LowLatencyAudioConfigurator.isReloadInProgress()
                    && this.mc != null
                    && this.mc.getSoundHandler() != null) {
                this.mc.getSoundHandler().playSound(
                        PositionedSoundRecord.create(new ResourceLocation("gui.button.press"), 1.0F)
                );
            }
            ci.cancel();
        }
    }
}
