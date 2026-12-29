# 6. Rendre visibles les erreurs avalées

**Constat :** environ 280 blocs `catch (... ignored)` dans `src/main/java`. Beaucoup sont légitimes (fonction facultative absente), mais une vraie panne peut passer inaperçue.

**À faire :** trier fichier par fichier, en commençant par `core/` et `mixin/`.
- Panne attendue : laisser, avec un court commentaire qui dit pourquoi.
- Panne inattendue : utiliser `MashLog.warnOnce(...)`, qui n'écrit qu'une fois et ne ralentit pas le jeu.

**Ne pas** écrire dans le journal à chaque image.
