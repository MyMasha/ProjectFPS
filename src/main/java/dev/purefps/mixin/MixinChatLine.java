package dev.purefps.mixin;

import dev.purefps.core.MixinBridges;
import net.minecraft.client.gui.ChatLine;
import net.minecraft.util.IChatComponent;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Met en cache la chaîne formatée (getFormattedText()) de chaque ChatLine dès le premier accès
 * pour éliminer les reconstructions StringBuilder répétées à chaque frame dans GuiNewChat.drawChat.
 */
@Mixin(ChatLine.class)
public class MixinChatLine implements MixinBridges.ChatLineCache {

    @Shadow
    @Final
    private IChatComponent lineString;

    @Unique
    private String purefps$cachedFormattedText;

    @Override
    public String purefps$getCachedFormattedText() {
        String cached = this.purefps$cachedFormattedText;
        if (cached == null) {
            IChatComponent component = this.lineString;
            String formatted = (component != null) ? component.getFormattedText() : "";
            cached = (formatted != null) ? formatted : "";
            this.purefps$cachedFormattedText = cached;
        }
        return cached;
    }
}
