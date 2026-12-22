package dev.purefps.mixin;

import net.minecraft.util.ClassInheritanceMultiMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/**
 * Expose la liste interne {@code values} ({@code field_181745_e}) de {@link ClassInheritanceMultiMap}
 * pour itérer les entités d'un chunk par index sans allouer d'{@link java.util.Iterator}.
 */
@Mixin(ClassInheritanceMultiMap.class)
public interface MixinClassInheritanceMultiMapAccessor<T> {

    @Accessor("values")
    List<T> purefps$getValues();
}
