package dev.purefps.mixin;

import java.util.Map;
import java.util.concurrent.locks.ReadWriteLock;
import net.minecraft.crash.CrashReport;
import net.minecraft.crash.CrashReportCategory;
import net.minecraft.entity.DataWatcher;
import net.minecraft.util.ReportedException;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Miroir tableau O(1) (slots 0..31) pour DataWatcher :
 * supprime le lock readLock() et le lookup HashMap + Integer.valueOf sur getWatchedObject(int)
 * et updateWatchedObjectsFromList(List), tout en maintenant watchedObjects synchronisé.
 */
@Mixin(DataWatcher.class)
public abstract class MixinDataWatcher {

    @Shadow
    @Final
    private Map<Integer, DataWatcher.WatchableObject> watchedObjects;

    @Shadow
    private ReadWriteLock lock;

    @Unique
    private final DataWatcher.WatchableObject[] purefps$fastSlots = new DataWatcher.WatchableObject[32];

    @Redirect(
            method = {"addObject", "addObjectByDataType"},
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    remap = false
            )
    )
    private Object purefps$mirrorWatchablePut(Map<Object, Object> map, Object key, Object value) {
        Object previous = map.put(key, value);
        if ((Object) map == this.watchedObjects && key instanceof Integer) {
            int id = ((Integer) key).intValue();
            if ((id & ~31) == 0 && (value == null || value instanceof DataWatcher.WatchableObject)) {
                this.purefps$fastSlots[id] = (DataWatcher.WatchableObject) value;
            }
        }
        return previous;
    }

    /**
     * @author MashClient
     * @reason Accès O(1) sans lock ni hash sur les slots 0..31 avec fallback auto-réparateur sous readLock.
     */
    @Overwrite
    private DataWatcher.WatchableObject getWatchedObject(int id) {
        if ((id & ~31) == 0) {
            DataWatcher.WatchableObject obj = this.purefps$fastSlots[id];
            if (obj != null) {
                return obj;
            }
        }
        this.lock.readLock().lock();
        try {
            DataWatcher.WatchableObject obj = this.watchedObjects.get(Integer.valueOf(id));
            if (obj != null && (id & ~31) == 0) {
                this.purefps$fastSlots[id] = obj;
            }
            return obj;
        } catch (Throwable throwable) {
            CrashReport crashReport = CrashReport.makeCrashReport(throwable, "Getting synched entity data");
            CrashReportCategory crashReportCategory = crashReport.makeCategory("Synched entity data");
            crashReportCategory.addCrashSection("Data ID", Integer.valueOf(id));
            throw new ReportedException(crashReport);
        } finally {
            this.lock.readLock().unlock();
        }
    }

    @Redirect(
            method = "updateWatchedObjectsFromList",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;",
                    remap = false
            )
    )
    private Object purefps$mirrorWatchableGet(Map<?, ?> map, Object key) {
        if ((Object) map == this.watchedObjects && key instanceof Integer) {
            int id = ((Integer) key).intValue();
            if ((id & ~31) == 0) {
                DataWatcher.WatchableObject fast = this.purefps$fastSlots[id];
                if (fast != null) {
                    return fast;
                }
                DataWatcher.WatchableObject obj = this.watchedObjects.get(key);
                if (obj != null) {
                    this.purefps$fastSlots[id] = obj;
                }
                return obj;
            }
        }
        return map.get(key);
    }
}
