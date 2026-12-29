package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.BorderlessWindowHelper;
import dev.purefps.gui.GuiMashClientMenu;
import dev.purefps.module.MashModules;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiListExtended;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiVideoSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GuiVideoSettings.class)
public abstract class MixinGuiVideoSettings extends GuiScreen {

    @Unique
    private static final int MASHCLIENT_BUTTON_ID = 28189;
    @Unique
    private static final int DISPLAY_MODE_BUTTON_ID = 28190;
    @Unique
    private static final int DWM_SAFE_BUTTON_ID = 28191;

    @Shadow
    private GuiListExtended optionsRowList;

    @Unique
    private String purefps$lastDisplayMode = "borderless";

    @Unique
    private static String purefps$buildDisplayModeLabel() {
        String mode = PureFPSConfig.normalizeDisplayMode(PureFPSConfig.displayMode);
        if (PureFPSConfig.isEnglish()) {
            if ("windowed".equals(mode)) {
                return "Display: \u00a7eWindowed";
            }
            if ("fullscreen".equals(mode)) {
                return "Display: \u00a76Fullscreen";
            }
            return "Display: \u00a7bBorderless";
        }
        if ("windowed".equals(mode)) {
            return "Affichage: \u00a7eFen\u00eatr\u00e9";
        }
        if ("fullscreen".equals(mode)) {
            return "Affichage: \u00a76Plein \u00e9cran";
        }
        return "Affichage: \u00a7bSans bordure";
    }

    @Unique
    private static String purefps$buildDwmSafeLabel() {
        String state = PureFPSConfig.borderlessDwmSafe ? "\u00a7aON" : "\u00a7cOFF";
        return PureFPSConfig.isEnglish()
                ? "DWM Capture (+1px): " + state
                : "Capture DWM (+1px): " + state;
    }

    @Unique
    private static String purefps$nextDisplayMode(String current) {
        String norm = PureFPSConfig.normalizeDisplayMode(current);
        if ("windowed".equals(norm)) {
            return "borderless";
        }
        if ("borderless".equals(norm)) {
            return "fullscreen";
        }
        return "windowed";
    }

    @Inject(method = "initGui", at = @At("RETURN"))
    private void purefps$addVideoSettingsButton(CallbackInfo ci) {
        if (this.buttonList == null) {
            return;
        }
        this.purefps$lastDisplayMode = PureFPSConfig.normalizeDisplayMode(PureFPSConfig.displayMode);
        int btnY = this.height - 27;
        boolean hasMashBtn = false;
        boolean hasDisplayBtn = false;
        boolean hasDwmBtn = false;
        for (GuiButton btn : this.buttonList) {
            if (btn == null) {
                continue;
            }
            if (btn.id == MASHCLIENT_BUTTON_ID) {
                hasMashBtn = true;
            } else if (btn.id == DISPLAY_MODE_BUTTON_ID) {
                hasDisplayBtn = true;
                btn.displayString = purefps$buildDisplayModeLabel();
            } else if (btn.id == DWM_SAFE_BUTTON_ID) {
                hasDwmBtn = true;
                btn.displayString = purefps$buildDwmSafeLabel();
            } else if (btn.id == 200) {
                btn.xPosition = this.width / 2 - 155;
                btn.width = 150;
                btnY = btn.yPosition;
            }
        }
        if (this.optionsRowList != null) {
            this.optionsRowList.bottom = Math.max(64, btnY - 29);
        }
        int rowY = btnY - 24;
        if (!hasDisplayBtn) {
            this.buttonList.add(new GuiButton(
                    DISPLAY_MODE_BUTTON_ID,
                    this.width / 2 - 155,
                    rowY,
                    150,
                    20,
                    purefps$buildDisplayModeLabel()
            ));
        }
        if (!hasDwmBtn) {
            this.buttonList.add(new GuiButton(
                    DWM_SAFE_BUTTON_ID,
                    this.width / 2 + 5,
                    rowY,
                    150,
                    20,
                    purefps$buildDwmSafeLabel()
            ));
        }
        if (!hasMashBtn) {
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
    }

    @Inject(method = "actionPerformed", at = @At("HEAD"), cancellable = true)
    private void purefps$onMashClientButtonClicked(GuiButton button, CallbackInfo ci) {
        if (button == null || !button.enabled || this.mc == null) {
            return;
        }
        if (button.id == MASHCLIENT_BUTTON_ID) {
            if (this.mc.gameSettings != null) {
                this.mc.gameSettings.saveOptions();
            }
            this.mc.displayGuiScreen(new GuiMashClientMenu(this));
            ci.cancel();
            return;
        }
        if (button.id == DISPLAY_MODE_BUTTON_ID) {
            String nextMode = purefps$nextDisplayMode(PureFPSConfig.displayMode);
            PureFPSConfig.setDisplayMode(nextMode);
            this.purefps$lastDisplayMode = nextMode;
            PureFPSConfig.save();
            MashModules.syncFromPureConfig();
            MashModules.saveNow();
            BorderlessWindowHelper.applyDisplayModeLive(this.mc, nextMode);
            if (this.mc.gameSettings != null) {
                this.mc.gameSettings.saveOptions();
            }
            button.displayString = purefps$buildDisplayModeLabel();
            ci.cancel();
            return;
        }
        if (button.id == DWM_SAFE_BUTTON_ID) {
            PureFPSConfig.borderlessDwmSafe = !PureFPSConfig.borderlessDwmSafe;
            PureFPSConfig.save();
            MashModules.syncFromPureConfig();
            MashModules.saveNow();
            if (PureFPSConfig.isBorderlessMode()) {
                BorderlessWindowHelper.applyDisplayModeLive(this.mc, "borderless");
            }
            button.displayString = purefps$buildDwmSafeLabel();
            ci.cancel();
        }
    }

    @Inject(method = "actionPerformed", at = @At("RETURN"))
    private void purefps$syncModulesAfterVideoSettingsAction(GuiButton button, CallbackInfo ci) {
        if (button != null && button.enabled && button.id == 200) {
            MashModules.syncFromPureConfig();
            MashModules.saveNow();
        }
    }

    @Inject(method = "mouseReleased", at = @At("RETURN"))
    private void purefps$syncModulesAfterVideoOptionClick(int mouseX, int mouseY, int state, CallbackInfo ci) {
        String currentMode = PureFPSConfig.normalizeDisplayMode(PureFPSConfig.displayMode);
        if (!currentMode.equals(this.purefps$lastDisplayMode)) {
            this.purefps$lastDisplayMode = currentMode;
            if (this.buttonList != null) {
                for (GuiButton btn : this.buttonList) {
                    if (btn != null && btn.id == DISPLAY_MODE_BUTTON_ID) {
                        btn.displayString = purefps$buildDisplayModeLabel();
                        break;
                    }
                }
            }
            MashModules.syncFromPureConfig();
            MashModules.saveNow();
        }
    }
}
