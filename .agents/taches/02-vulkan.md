# 2. Réduire l'écart du mode Vulkan

**Constat :** 944 FPS contre 1242 en OpenGL au même endroit. Le mode Vulkan traduit OpenGL avec Mesa Zink ; cette traduction a un coût que le pilote OpenGL de NVIDIA n'a pas.

**À faire :**
1. Comparer la ligne `[Image]` de F3 dans les deux modes, au même endroit.
2. Si `monde` domine : réduire les changements d'état et les envois de données par image.
3. Si `affichage` domine : regarder le mode de présentation Vulkan et le nombre d'images en attente.

**Attention :** les chiffres obtenus sans vraie carte graphique ne prédisent pas ceux d'une RTX.

**Terminé quand :** l'écart est réduit et mesuré sur le PC de référence, ou le launcher indique clairement qu'OpenGL est le plus rapide sur NVIDIA.
