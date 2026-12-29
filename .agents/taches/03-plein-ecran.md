# 3. Bug du plein écran

**Constat :** le propriétaire signale que le plein écran « bugue ». Le symptôme exact n'est pas connu ; il utilise le mode sans bordure.

**À demander :** écran noir, image figée, retour au bureau, ou captures bloquées ? Au lancement ou avec F11 ?

**Piste à écarter d'abord :** sans le +1px, les captures et les streams se figent déjà en mode sans bordure. Le bug pourrait être le même.

**Code :** `core/BorderlessWindowHelper.java` (`applyDisplayModeLiveInternal`) et `mixin/MixinMinecraft.java` (`setInitialDisplayMode`, `toggleFullscreen`). Une lecture n'a pas montré de cause évidente.

**Terminé quand :** la cause est reproduite, corrigée, et le propriétaire confirme.
