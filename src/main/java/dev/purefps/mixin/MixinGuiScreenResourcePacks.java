package dev.purefps.mixin;

import dev.purefps.client.ui.ResourcePackBrowserHelper;
import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.audio.PositionedSoundRecord;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiResourcePackAvailable;
import net.minecraft.client.gui.GuiResourcePackSelected;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiScreenResourcePacks;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.resources.ResourcePackListEntry;
import net.minecraft.client.resources.ResourcePackListEntryFound;
import net.minecraft.client.resources.ResourcePackRepository;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.input.Keyboard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Ajoute une barre de recherche instantanée, la navigation par sous-dossiers et l'ouverture fiable
 * de l'Explorateur Windows directement dans l'écran Resource Packs de Minecraft 1.8.9.
 */
@Mixin(GuiScreenResourcePacks.class)
public abstract class MixinGuiScreenResourcePacks extends GuiScreen {

    @Unique
    private static final int PUREFPS_SEARCH_BAR_Y = 33;
    @Unique
    private static final int PUREFPS_SEARCH_BAR_TOTAL_W = 198;
    @Unique
    private static final int PUREFPS_SEARCH_BAR_H = 15;
    @Unique
    private static final int PUREFPS_BACK_BTN_W = 26;
    @Unique
    private static final int PUREFPS_BACK_BTN_GAP = 3;

    @Shadow
    private List<ResourcePackListEntry> availableResourcePacks;

    @Shadow
    private List<ResourcePackListEntry> selectedResourcePacks;

    @Shadow
    private GuiResourcePackAvailable availableResourcePacksList;

    @Shadow
    private GuiResourcePackSelected selectedResourcePacksList;

    @Unique
    private static String purefps$persistedQuery = "";

    @Unique
    private GuiTextField purefps$searchBox;

    @Unique
    private File purefps$rootDir;

    @Unique
    private File purefps$currentDir;

    @Unique
    private final List<ResourcePackListEntryFound> purefps$allDiscoveredPacks = new ArrayList<>();

    @Unique
    private int purefps$lastSelectedSignature = Integer.MIN_VALUE;

    @Inject(method = "initGui", at = @At("RETURN"))
    private void purefps$onInitGuiReturn(CallbackInfo ci) {
        if (this.mc == null || this.mc.getResourcePackRepository() == null) {
            return;
        }
        ResourcePackRepository repo = this.mc.getResourcePackRepository();
        this.purefps$rootDir = repo.getDirResourcepacks();
        if (this.purefps$rootDir != null && !this.purefps$rootDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            this.purefps$rootDir.mkdirs();
        }
        if (!PureFPSConfig.enabled || this.availableResourcePacksList == null || this.fontRendererObj == null) {
            return;
        }
        if (Keyboard.isCreated()) {
            Keyboard.enableRepeatEvents(true);
        }

        File fallbackRoot = ResourcePackBrowserHelper.resolveDefaultMinecraftResourcePacksDir();
        boolean validCurrent = this.purefps$currentDir != null
                && this.purefps$currentDir.isDirectory()
                && ((this.purefps$rootDir != null
                && (ResourcePackBrowserHelper.isSameDirectory(this.purefps$currentDir, this.purefps$rootDir)
                || ResourcePackBrowserHelper.isInsideDirectory(this.purefps$currentDir, this.purefps$rootDir)))
                || (fallbackRoot != null
                && ResourcePackBrowserHelper.isInsideDirectory(this.purefps$currentDir, fallbackRoot)));
        if (!validCurrent) {
            this.purefps$currentDir = this.purefps$rootDir;
        }

        purefps$indexAllPacks();

        this.availableResourcePacksList.top = 52;
        int boxBaseX = this.width / 2 - 203;
        this.purefps$searchBox = new GuiTextField(
                9901,
                this.fontRendererObj,
                boxBaseX,
                PUREFPS_SEARCH_BAR_Y,
                PUREFPS_SEARCH_BAR_TOTAL_W,
                PUREFPS_SEARCH_BAR_H
        );
        this.purefps$searchBox.setMaxStringLength(48);
        this.purefps$searchBox.setText(purefps$persistedQuery != null ? purefps$persistedQuery : "");

        purefps$updateSearchBarLayout();
        purefps$rebuildAvailablePacks(true);
    }

    @Inject(method = "actionPerformed", at = @At("HEAD"), cancellable = true)
    private void purefps$onActionPerformedHead(GuiButton button, CallbackInfo ci) {
        // Intercepte le bouton "Ouvrir le dossier des packs" (id == 2) dont l'appel Vanilla Sys.openURL("file://" + path)
        // échoue sur Windows avec '\C:\Users\...\resourcepacks\'.
        if (button != null && button.enabled && button.id == 2) {
            File targetDir = (this.purefps$currentDir != null)
                    ? this.purefps$currentDir
                    : (this.mc != null && this.mc.getResourcePackRepository() != null
                    ? this.mc.getResourcePackRepository().getDirResourcepacks()
                    : null);
            if (targetDir != null) {
                ResourcePackBrowserHelper.openFolderInFileManager(targetDir);
                ci.cancel();
            }
        }
    }

    @Override
    public void onGuiClosed() {
        if (Keyboard.isCreated()) {
            Keyboard.enableRepeatEvents(false);
        }
        super.onGuiClosed();
    }

    @Inject(method = "drawScreen", at = @At("HEAD"))
    private void purefps$syncBeforeDraw(int mouseX, int mouseY, float partialTicks, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.purefps$searchBox == null) {
            return;
        }
        int sig = purefps$computeSelectedSignature();
        if (sig != this.purefps$lastSelectedSignature) {
            purefps$rebuildAvailablePacks(false);
        }
    }

    @Inject(method = "drawScreen", at = @At("RETURN"))
    private void purefps$drawSearchOverlay(int mouseX, int mouseY, float partialTicks, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.purefps$searchBox == null || this.fontRendererObj == null) {
            return;
        }
        boolean inSubfolder = purefps$isInSubfolder();
        if (inSubfolder) {
            int backX = this.width / 2 - 203;
            int backY = PUREFPS_SEARCH_BAR_Y;
            boolean backHov = mouseX >= backX && mouseX < backX + PUREFPS_BACK_BTN_W
                    && mouseY >= backY && mouseY < backY + PUREFPS_SEARCH_BAR_H;
            Gui.drawRect(backX, backY, backX + PUREFPS_BACK_BTN_W, backY + PUREFPS_SEARCH_BAR_H,
                    backHov ? 0xFFFFDF9E : 0xFFA0A0A0);
            Gui.drawRect(backX + 1, backY + 1, backX + PUREFPS_BACK_BTN_W - 1, backY + PUREFPS_SEARCH_BAR_H - 1,
                    backHov ? 0xFF283044 : 0xFF000000);
            String backLabel = "< ..";
            int labelW = this.fontRendererObj.getStringWidth(backLabel);
            int labelX = backX + (PUREFPS_BACK_BTN_W - labelW) / 2;
            this.fontRendererObj.drawStringWithShadow(backLabel, labelX, backY + 3,
                    backHov ? 0xFFFFDF9E : 0xFFE2E8F0);
        }

        this.purefps$searchBox.drawTextBox();
        String text = this.purefps$searchBox.getText();
        if ((text == null || text.isEmpty()) && !this.purefps$searchBox.isFocused()) {
            boolean en = PureFPSConfig.isEnglish();
            String hint;
            if (inSubfolder) {
                String dirName = this.purefps$currentDir != null ? this.purefps$currentDir.getName() : "";
                hint = en ? ("Search (" + dirName + ")...") : ("Rechercher (" + dirName + ")...");
            } else {
                hint = en ? "Search packs..." : "Rechercher un pack...";
            }
            int maxHintW = Math.max(20, this.purefps$searchBox.width - 10);
            this.fontRendererObj.drawStringWithShadow(
                    this.fontRendererObj.trimStringToWidth(hint, maxHintW),
                    this.purefps$searchBox.xPosition + 4,
                    this.purefps$searchBox.yPosition + 3,
                    0xFF788296
            );
        } else if (text != null && !text.isEmpty()) {
            int clearX = this.purefps$searchBox.xPosition + this.purefps$searchBox.width - 13;
            int clearY = this.purefps$searchBox.yPosition + 2;
            boolean hov = mouseX >= clearX - 2 && mouseX <= clearX + 10 && mouseY >= clearY - 1 && mouseY <= clearY + 12;
            Gui.drawRect(clearX - 1, clearY, clearX + 9, clearY + 11, hov ? 0x553B4256 : 0x00000000);
            this.fontRendererObj.drawStringWithShadow("\u00d7", clearX + 2, clearY + 1, hov ? 0xFFFF9B9B : 0xFFAAB4C8);
        }
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void purefps$onMouseClickedHead(int mouseX, int mouseY, int mouseButton, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.purefps$searchBox == null) {
            return;
        }
        if (mouseButton == 0 && purefps$isInSubfolder()) {
            int backX = this.width / 2 - 203;
            int backY = PUREFPS_SEARCH_BAR_Y;
            if (mouseX >= backX && mouseX < backX + PUREFPS_BACK_BTN_W
                    && mouseY >= backY && mouseY < backY + PUREFPS_SEARCH_BAR_H) {
                if (purefps$navigateToParent()) {
                    purefps$playClickSound();
                }
                ci.cancel();
                return;
            }
        }

        String text = this.purefps$searchBox.getText();
        if (mouseButton == 0 && text != null && !text.isEmpty()) {
            int clearX = this.purefps$searchBox.xPosition + this.purefps$searchBox.width - 13;
            int clearY = this.purefps$searchBox.yPosition + 2;
            if (mouseX >= clearX - 2 && mouseX <= clearX + 10 && mouseY >= clearY - 1 && mouseY <= clearY + 12) {
                this.purefps$searchBox.setText("");
                purefps$persistedQuery = "";
                purefps$rebuildAvailablePacks(true);
                ci.cancel();
                return;
            }
        }
        this.purefps$searchBox.mouseClicked(mouseX, mouseY, mouseButton);
        if (mouseButton == 1
                && mouseX >= this.purefps$searchBox.xPosition
                && mouseX <= this.purefps$searchBox.xPosition + this.purefps$searchBox.width
                && mouseY >= this.purefps$searchBox.yPosition
                && mouseY <= this.purefps$searchBox.yPosition + this.purefps$searchBox.height) {
            this.purefps$searchBox.setText("");
            this.purefps$searchBox.setFocused(true);
            purefps$persistedQuery = "";
            purefps$rebuildAvailablePacks(true);
            ci.cancel();
        }
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (PureFPSConfig.enabled && this.purefps$searchBox != null) {
            if (keyCode == Keyboard.KEY_ESCAPE) {
                String currentQuery = this.purefps$searchBox.getText();
                if (currentQuery != null && !currentQuery.isEmpty()) {
                    this.purefps$searchBox.setText("");
                    this.purefps$searchBox.setFocused(false);
                    purefps$persistedQuery = "";
                    purefps$rebuildAvailablePacks(true);
                    return;
                }
                if (purefps$navigateToParent()) {
                    return;
                }
                super.keyTyped(typedChar, keyCode);
                return;
            }
            if (!this.purefps$searchBox.isFocused() && typedChar >= 32 && typedChar != 127) {
                this.purefps$searchBox.setFocused(true);
            }
            String before = this.purefps$searchBox.getText();
            if (before == null) {
                before = "";
            }
            if (this.purefps$searchBox.textboxKeyTyped(typedChar, keyCode)) {
                String after = this.purefps$searchBox.getText();
                if (after == null) {
                    after = "";
                }
                if (!after.equals(before)) {
                    purefps$persistedQuery = after;
                    purefps$rebuildAvailablePacks(true);
                }
                return;
            }
        }
        super.keyTyped(typedChar, keyCode);
    }

    @Unique
    private boolean purefps$isInSubfolder() {
        if (this.purefps$currentDir == null || this.purefps$rootDir == null) {
            return false;
        }
        if (ResourcePackBrowserHelper.isSameDirectory(this.purefps$currentDir, this.purefps$rootDir)) {
            return false;
        }
        File fallbackRoot = ResourcePackBrowserHelper.resolveDefaultMinecraftResourcePacksDir();
        return fallbackRoot == null || !ResourcePackBrowserHelper.isSameDirectory(this.purefps$currentDir, fallbackRoot);
    }

    @Unique
    private File purefps$resolveParentDir() {
        if (!purefps$isInSubfolder()) {
            return null;
        }
        File parent = this.purefps$currentDir.getParentFile();
        if (parent != null) {
            if (ResourcePackBrowserHelper.isSameDirectory(parent, this.purefps$rootDir)
                    || ResourcePackBrowserHelper.isInsideDirectory(parent, this.purefps$rootDir)) {
                return parent;
            }
            File fallbackRoot = ResourcePackBrowserHelper.resolveDefaultMinecraftResourcePacksDir();
            if (fallbackRoot != null) {
                if (ResourcePackBrowserHelper.isInsideDirectory(parent, fallbackRoot)) {
                    return parent;
                }
                if (ResourcePackBrowserHelper.isSameDirectory(parent, fallbackRoot)) {
                    return this.purefps$rootDir;
                }
            }
        }
        return this.purefps$rootDir;
    }

    @Unique
    private boolean purefps$navigateToParent() {
        File targetParent = purefps$resolveParentDir();
        if (targetParent == null) {
            return false;
        }
        this.purefps$currentDir = targetParent;
        purefps$updateSearchBarLayout();
        purefps$rebuildAvailablePacks(true);
        return true;
    }

    @Unique
    private void purefps$updateSearchBarLayout() {
        if (this.purefps$searchBox == null) {
            return;
        }
        int boxBaseX = this.width / 2 - 203;
        if (purefps$isInSubfolder()) {
            int offset = PUREFPS_BACK_BTN_W + PUREFPS_BACK_BTN_GAP;
            this.purefps$searchBox.xPosition = boxBaseX + offset;
            this.purefps$searchBox.width = Math.max(40, PUREFPS_SEARCH_BAR_TOTAL_W - offset);
        } else {
            this.purefps$searchBox.xPosition = boxBaseX;
            this.purefps$searchBox.width = PUREFPS_SEARCH_BAR_TOTAL_W;
        }
    }

    @Unique
    private void purefps$playClickSound() {
        if (this.mc != null && this.mc.getSoundHandler() != null) {
            this.mc.getSoundHandler().playSound(
                    PositionedSoundRecord.create(new ResourceLocation("gui.button.press"), 1.0F)
            );
        }
    }

    @Unique
    private void purefps$indexAllPacks() {
        this.purefps$allDiscoveredPacks.clear();
        Set<ResourcePackRepository.Entry> seen = new HashSet<>();
        GuiScreenResourcePacks self = (GuiScreenResourcePacks) (Object) this;

        if (this.selectedResourcePacks != null) {
            for (ResourcePackListEntry entry : this.selectedResourcePacks) {
                if (entry instanceof ResourcePackListEntryFound) {
                    ResourcePackListEntryFound found = (ResourcePackListEntryFound) entry;
                    ResourcePackRepository.Entry repoEntry = found.func_148318_i();
                    if (repoEntry != null && seen.add(repoEntry)) {
                        this.purefps$allDiscoveredPacks.add(found);
                    }
                }
            }
        }
        if (this.availableResourcePacks != null) {
            for (ResourcePackListEntry entry : this.availableResourcePacks) {
                if (entry instanceof ResourcePackListEntryFound) {
                    ResourcePackListEntryFound found = (ResourcePackListEntryFound) entry;
                    ResourcePackRepository.Entry repoEntry = found.func_148318_i();
                    if (repoEntry != null && seen.add(repoEntry)) {
                        this.purefps$allDiscoveredPacks.add(found);
                    }
                }
            }
        }
        ResourcePackRepository repo = this.mc != null ? this.mc.getResourcePackRepository() : null;
        if (repo != null) {
            List<ResourcePackRepository.Entry> allRepoEntries = repo.getRepositoryEntriesAll();
            if (allRepoEntries != null) {
                for (ResourcePackRepository.Entry repoEntry : allRepoEntries) {
                    if (repoEntry != null && seen.add(repoEntry)) {
                        this.purefps$allDiscoveredPacks.add(new ResourcePackListEntryFound(self, repoEntry));
                    }
                }
            }
        }
    }

    @Unique
    private int purefps$computeSelectedSignature() {
        if (this.selectedResourcePacks == null) {
            return 0;
        }
        int h = this.selectedResourcePacks.size();
        for (int i = 0; i < this.selectedResourcePacks.size(); i++) {
            ResourcePackListEntry e = this.selectedResourcePacks.get(i);
            h = 31 * h + System.identityHashCode(e);
        }
        return h;
    }

    @Unique
    private void purefps$rebuildAvailablePacks(boolean resetScroll) {
        if (this.availableResourcePacks == null) {
            return;
        }
        Set<ResourcePackRepository.Entry> selectedSet = new HashSet<>();
        if (this.selectedResourcePacks != null) {
            for (ResourcePackListEntry e : this.selectedResourcePacks) {
                if (e instanceof ResourcePackListEntryFound) {
                    ResourcePackRepository.Entry repoEntry = ((ResourcePackListEntryFound) e).func_148318_i();
                    if (repoEntry != null) {
                        selectedSet.add(repoEntry);
                    }
                }
            }
        }

        String query = this.purefps$searchBox != null ? this.purefps$searchBox.getText() : "";
        boolean hasQuery = query != null && !query.trim().isEmpty();

        this.availableResourcePacks.clear();
        GuiScreenResourcePacks self = (GuiScreenResourcePacks) (Object) this;
        boolean inSubfolder = purefps$isInSubfolder();
        boolean atRoot = !inSubfolder;
        File fallbackRoot = ResourcePackBrowserHelper.resolveDefaultMinecraftResourcePacksDir();

        if (!hasQuery && this.purefps$rootDir != null && this.purefps$currentDir != null) {
            if (inSubfolder) {
                File targetParent = purefps$resolveParentDir();
                if (targetParent != null) {
                    this.availableResourcePacks.add(new ResourcePackBrowserHelper.FolderEntry(
                            self, targetParent, true, 0,
                            () -> {
                                if (this.purefps$navigateToParent()) {
                                    this.purefps$playClickSound();
                                }
                            }
                    ));
                }
            }

            List<File> subfolders = ResourcePackBrowserHelper.listSubfolders(this.purefps$currentDir);
            if (atRoot && fallbackRoot != null && !ResourcePackBrowserHelper.isSameDirectory(this.purefps$rootDir, fallbackRoot)) {
                for (File extraFolder : ResourcePackBrowserHelper.listSubfolders(fallbackRoot)) {
                    boolean duplicate = false;
                    for (File existing : subfolders) {
                        if (existing.getName().equalsIgnoreCase(extraFolder.getName())) {
                            duplicate = true;
                            break;
                        }
                    }
                    if (!duplicate) {
                        subfolders.add(extraFolder);
                    }
                }
            }
            for (final File folder : subfolders) {
                int countInSubtree = purefps$countAvailableInSubtree(folder, selectedSet);
                this.availableResourcePacks.add(new ResourcePackBrowserHelper.FolderEntry(
                        self, folder, false, countInSubtree,
                        () -> {
                            this.purefps$currentDir = folder;
                            this.purefps$updateSearchBarLayout();
                            this.purefps$rebuildAvailablePacks(true);
                            this.purefps$playClickSound();
                        }
                ));
            }
        }

        for (ResourcePackListEntryFound packEntry : this.purefps$allDiscoveredPacks) {
            ResourcePackRepository.Entry repoEntry = packEntry.func_148318_i();
            if (repoEntry == null || selectedSet.contains(repoEntry)) {
                continue;
            }
            File packFile = ResourcePackBrowserHelper.getEntryFile(repoEntry);
            if (hasQuery) {
                if (ResourcePackBrowserHelper.matchesSearch(
                        repoEntry.getResourcePackName(),
                        repoEntry.getTexturePackDescription(),
                        packFile,
                        query
                )) {
                    this.availableResourcePacks.add(packEntry);
                }
            } else {
                File parentDir = packFile != null ? packFile.getParentFile() : this.purefps$rootDir;
                boolean matchesCurrent = this.purefps$currentDir == null
                        || parentDir == null
                        || ResourcePackBrowserHelper.isSameDirectory(parentDir, this.purefps$currentDir)
                        || (atRoot && fallbackRoot != null && ResourcePackBrowserHelper.isSameDirectory(parentDir, fallbackRoot));
                if (matchesCurrent) {
                    this.availableResourcePacks.add(packEntry);
                }
            }
        }

        if (resetScroll && this.availableResourcePacksList != null) {
            this.availableResourcePacksList.scrollBy(-100000);
        }
        this.purefps$lastSelectedSignature = purefps$computeSelectedSignature();
    }

    @Unique
    private int purefps$countAvailableInSubtree(File folder, Set<ResourcePackRepository.Entry> selectedSet) {
        int count = 0;
        for (ResourcePackListEntryFound packEntry : this.purefps$allDiscoveredPacks) {
            ResourcePackRepository.Entry repoEntry = packEntry.func_148318_i();
            if (repoEntry == null || selectedSet.contains(repoEntry)) {
                continue;
            }
            File f = ResourcePackBrowserHelper.getEntryFile(repoEntry);
            if (ResourcePackBrowserHelper.isInsideDirectory(f, folder)) {
                count++;
            }
        }
        return count;
    }
}
