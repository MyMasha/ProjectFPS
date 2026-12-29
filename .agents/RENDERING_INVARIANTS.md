# Invariants de Rendu OpenGL & Mixin — NE JAMAIS RE-CASSER

Ce document recense **tous les invariants critiques du pipeline OpenGL / Mixin** découverts lors des audits de bugs de rendu (entités qui clignotent, haut des blocs qui disparaît au saut, nametags vides ou géants 37.5×, corruption VAO/Display List, trous de chunks en Freelook).

**Règle absolue : toute PR touchant `dev.purefps.core` ou `dev.purefps.mixin` doit respecter chacun de ces 10 invariants.**

---

## Invariant 1 — Interdiction de `FastFontBatcher.beginOuterBatch()` Global dans `MixinRenderGlobal.renderEntities()`

- **Symptôme si violé** :
  - 2 rectangles sombres vides au-dessus de la tête des joueurs (aucun texte dedans) ;
  - Texte des nametags / hologrammes / timers TNT / panneaux apparaissant en **taille géante (37.5× ou 96×)** projeté hors frustum ou collé sur la caméra ;
  - Clignotement aléatoire dès que le buffer dépasse 2048 glyphes.
- **Cause technique** : `FastFontBatcher.endOuterBatch()` ne flushe que lorsque `outerBatchDepth` retombe à `0`. Si `renderEntities()` ouvre un lot global (`0 → 1`), tous les batchers 3D internes (`FastNametagRenderer`, `TntTimerRenderer`, `TileEntityBatcher`, `MixinTileEntitySignRenderer`) passent `1 → 2 → 1` sans flusher, puis exécutent `GlStateManager.popMatrix()` (détruisant la matrice billboard `scale(-0.02666667)`), `enableLighting()` et `disableBlend()`. Le flush final en fin de `renderEntities()` dessine alors tous les glyphes à l'échelle `1 / 0.02666667 = 37.5×` dans le mauvais repère !
- **Règle absolue** :
  - **Ne JAMAIS appeler `FastFontBatcher.beginOuterBatch()` / `endOuterBatch()` au niveau global de `MixinRenderGlobal.renderEntities()`.**
  - Chaque passe texte 3D encapsule son propre scope à l'intérieur de sa propre matrice et de ses propres états GL.

---

## Invariant 2 — Barrière `FastFontBatcher.flushIfPending()` Avant `pushMatrix()` et Avant `popMatrix()` / Changement d'État 3D

- **Symptôme si violé** : sommets texte résiduels dessinés sous une matrice étrangère, ou fusion illégale entre passes `disableDepth()` et `enableDepth()` (ex. Passe 2 et Passe 3 de `TntTimerRenderer`).
- **Règle absolue** : dans `FastNametagRenderer.flushRange()`, `TntTimerRenderer.flushRange()` & `drawTextPass()`, `TileEntityBatcher.flushBatch()` et `MixinTileEntitySignRenderer.purefps$renderCachedSignText()` :
  1. Appeler `FastFontBatcher.flushIfPending()` **avant** `GlStateManager.pushMatrix()` ou toute mutation `depthMask`/`lighting`/`scale`.
  2. Dans le `finally` interne, **avant** `GlStateManager.popMatrix()` et **avant** de restaurer `enableDepth()`/`depthMask(true)`/`enableLighting()`, appeler dans cet ordre :
     ```java
     FastFontBatcher.clearCpuTransform(); // ou clearCpuBasis3D()
     FastFontBatcher.endOuterBatch();
     FastFontBatcher.flushIfPending();    // garantit le flush même si un appelant externe a ouvert un outerBatch
     ```

---

## Invariant 3 — `GlStateCache.unbindVertexArray()` Obligatoire en `finally` de Chaque Batcher VAO

- **Symptôme si violé** : tout appelant OpenGL Vanilla, Forge ou mod (`GL11.glDisableClientState`, `glVertexPointer`, `glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)`, `glCallList`) mute et corrompt de façon permanente le VAO resté lié → entités, modèles ou HUD suivants invisibles ou clignotants.
- **Règle absolue** :
  - Tout draw utilisant un VAO (`GlStateCache.bindVertexArray(vaoId)`) **DOIT** appeler `GlStateCache.unbindVertexArray()` dans un bloc `finally`.
  - Sites obligatoires : `EntityModelBatcher` (`flush`, `drawLastSlice`), `ImmediateVboUploader` (`drawWithVao`), `FastItemModelCache` (`drawArenaSlice`, `drawItemTrianglesVboOrVao`), `EntityShadowBatcher` (`flushQueuedVertices`), `FastNametagRenderer` (`flushBgBatch`, `flushRange`), `FastFontBatcher` (`flush`), `TileEntityBatcher` (`flushBatch`), `TntTimerRenderer` (`flushRange`), `ChunkRegionManager`, `NanoUiRenderer`, `SmoothFontRenderer`, `MenuCursorRenderer`.
  - Garde supplémentaire conservée dans `MixinEntityRenderer` à la sortie de `renderWorldPass`, `renderGameOverlay` et `drawScreen`.
  - `GlStateCache.unbindVertexArray()` sélectionne automatiquement `GL30.glBindVertexArray(0)` ou `ARBVertexArrayObject.glBindVertexArray(0)` selon `resolveVaoCaps()` et met à jour `GlStateCache.boundVao = 0`.

---

## Invariant 4 — Garde `compilingDisplayListDepth` Autour de `GL11.glNewList(..., GL_COMPILE)`

- **Symptôme si violé** : `MixinWorldVertexBufferUploader` intercepte les `Tessellator.draw()` exécutés pendant `GL11.glNewList(list, GL_COMPILE)` (modèles custom/moddés, `ModelDragon`, ciel/nuages) et appelle `ImmediateVboUploader.draw()` qui lie un VAO et pointe vers un offset transitoire du ring buffer persistant → `GL_INVALID_OPERATION` silencieux ou géométrie qui clignote/disparaît dès que le ring tourne.
- **Règle absolue** :
  - `ImmediateVboUploader` expose :
    - `beginCompileDisplayList()`
    - `endCompileDisplayList()`
    - `isCompilingDisplayList()`
  - `MixinModelRenderer.purefps$compileDisplayListSafe(float scale)` (et tout autre compilateur de Display List) encadre `compileDisplayList` par `beginCompileDisplayList()` / `try { ... } finally { endCompileDisplayList(); }`.
  - `MixinWorldVertexBufferUploader.purefps$drawViaImmediateVbo` vérifie `ImmediateVboUploader.isCompilingDisplayList()` en tête, appelle `GlStateCache.unbindVertexArray()`, et laisse le chemin Vanilla compatible Display List s'exécuter.

---

## Invariant 5 — `ChunkRegionManager.renderLayer()` : `view` (Pieds) vs `cam` (Caméra Réelle) + Marge `2.05D`

- **Symptôme si violé** : **le haut des blocs (`FACE_UP`) disparaît quand le joueur saute** (ou en F5 / sur une dalle) dès qu'un sous-chunk dépasse `256` quads (`DENSE_FACE_CULL_THRESHOLD_QUADS`), car en 1re personne `viewY = camY - 1.62` (et jusqu'à `camY - 5.62` en F5).
- **Règle absolue** (`ChunkRegionManager.java`) :
  1. **Conserver `(viewX, viewY, viewZ)`** (= pieds interpolés venant de `ChunkRenderContainer`) **uniquement** pour les translations OpenGL / uniformes shader (`tx = arena.originX - viewX`, `ty = -viewY`, `tz = arena.originZ - viewZ`).
  2. Pour le culling directionnel 6-faces, reconstruire la **vraie position caméra monde** via `ActiveRenderInfo.getPosition()` :
     ```java
     camX = viewX + camOff.xCoord;
     camY = viewY + camOff.yCoord;
     camZ = viewZ + camOff.zCoord;
     ```
  3. Passer `(camX, camY, camZ)` à `ChunkRegionManager.computeVisibleFaceMask(camX, camY, camZ, minX, minY, minZ)` avec la marge conservatrice **`FACE_CULL_MARGIN = 2.05D`** (couvre `zNear = 0.05` + modèles JSON Minecraft 1.8.9 pouvant s'étendre sur `[-16..32]/16` soit `[-1.0, +2.0]` blocs autour d'un bloc).
  4. Si `ActiveRenderInfo.getPosition()` est `null` ou non fini (`!canFaceCull`), **fail-open** : émettre `arena.addDrawCommand(firstVert, vCount)` sans culling directionnel.
- **Test de non-régression** : `computeVisibleFaceMask` est une méthode pure testable hors GL (vérifier `posY = 63.0..63.9`, `camY = 64.62..65.52`, `minY = 64` ⇒ bit `1 << FACE_UP` obligatoirement actif).

---

## Invariant 6 — `OcclusionCuller` & `MixinRenderManager.shouldRender` : Caméra Yeux, Anti-Auto-Hit et Fail-Open

- **Symptôme si violé** : entités qui clignotent massivement en marchant/sautant sur un sol entier (`posY = 64.0` → `tMaxY = 0.0` tape le bloc sous les pieds dès `i = 0`), entités qui disparaissent en peekant autour d'un pilier, pop-in retardé multi-frames quand le budget raymarch est plein, ou feuilles/blocs mal classifiés après changement de `fancyGraphics`.
- **Règles absolues** (`MixinRenderGlobal.java`, `MixinRenderManager.java`, `OcclusionCuller.java`, `WorldLookupCaches.java`) :
  1. **Position caméra exacte** : en `MixinRenderGlobal.renderEntities()`, calculer `camY = viewY + renderViewEntity.getEyeHeight()` en 1re personne, et `view + ActiveRenderInfo.getPosition()` en F5/Freelook/Snaplook. En `MixinRenderManager.shouldRender`, décaler légèrement `rayCamY` (`+1e-3D`) s'il tombe sur une frontière entière Y (`|y - floor(y)| < 1e-4D`).
  2. **Bypass F5 / Freelook / Snaplook** : `purefps$shouldBypassOcclusion()` court-circuite le raymarch DDA lorsque `thirdPersonView != 0 || MashFlags.freelookActive || MashFlags.snaplookActive`.
  3. **Anti-auto-hit DDA 3D** (`OcclusionCuller.traceDda3D`) : ignorer tout pas où `tEntered <= START_BOUNDARY_EPSILON (1e-4D)` ou `(bx == startBX && by == startBY && bz == startBZ)`.
  4. **Échantillonnage complet AABB** (`OcclusionCuller.isEntityOccluded`) :
     - Distance garde minimum `10.0` blocs (`MIN_OCCLUSION_DIST_SQ = 100.0D`) — jamais d'occlusion en combat PvP rapproché.
     - Enveloppe union `[pos, lastTickPos, prevPos]` (bornée à `MAX_INTERP_SHIFT_SQ = 16.0D`) élargie (`AABB_EXPAND_XZ = 0.12D`, `AABB_EXPAND_TOP = 0.08D`).
     - Test du centre tête/torse, puis des **8 coins**, puis des **4 bords médians** si hauteur `>= 1.5D`.
  5. **Cache & budget fail-open** (`MixinRenderManager.shouldRender`) :
     - Quantifier les positions de cache à **0.25 bloc** (`purefps$packQuarterPos`), pas 1 bloc entier.
     - En cas de saturation de `GpuUploadBudget` (`tryAcquireRaymarch()` et `tryAcquirePriorityRaymarch()` tous deux `false`), **toujours retourner `occluded = false` (fail-open)** — ne jamais réutiliser `lastKnownOccluded == true`.
     - Appliquer une hystérésis de `2.0` blocs (`PUREFPS$LOD_HYSTERESIS_BLOCKS`) sur le culling de distance.
  6. **Invalidation LUT opaque** : `WorldLookupCaches.clearOpaqueLut()` **DOIT** être appelé dans `MixinRenderGlobal.loadRenderers()` (à chaque changement de `fancyGraphics`, resource pack ou render distance).

---

## Invariant 7 — `renderedStamp` sur Toute l'AABB + `activeViewEntity` + `setupTerrain` Réactif

- **Symptôme si violé** : entités qui disparaissent/clignotent aux frontières de sous-chunks `Y = 16*k` (dalles, escaliers, sauts), joueur invisible en F5, entités derrière soi culled en Freelook/Snaplook, ou lag d'1 tick au franchissement de section Y à 300+ FPS.
- **Règles absolues** (`MixinRenderGlobal.java`) :
  1. **Dans `renderEntities()`** :
     - `forceCheck` **DOIT** inclure `entity == activeViewEntity` (`entity.ignoreFrustumCheck || entity == activeViewEntity || entity.riddenByEntity == player`).
     - Ne **jamais** tester uniquement `floor(entity.posY) >> 4` : itérer sur tous les sous-chunks couverts par `bb.minX..maxX`, `bb.minY..maxY`, `bb.minZ..maxZ` (fallback `posY .. posY + height` si `bb == null`), et rendre l'entité dès qu'**un seul** sous-chunk est dans `renderedStamp` ET que `rc.getPosition()` correspond exactement à `(ecx << 4, ecy << 4, ecz << 4)`.
  2. **Dans `setupTerrain()`** :
     - `displayListEntitiesDirty` **DOIT** devenir `true` dès que l'un des éléments suivants change : `eyeX/eyeY/eyeZ/eyeSectionY` (interpolés !), `MashFlags.freelookActive`, `freelookYaw`, `freelookPitch`, `snaplookActive`, `thirdPersonView`, `fovSetting`, `ZoomController.getCurrentMultiplier()`, `usingItem`.
     - Désactiver le micro-jitter filter `lazyTerrainSetup` dès que `eyeChanged || cameraStateChanged || freelookActive || snaplookActive`.
     - Dans le BFS, vérifier la position réelle du voisin (`neighbor.getPosition()`) avant de le marquer `visited` pour éviter le wrapping `ViewFrustum`.

---

## Invariant 8 — Freelook Yaw/Pitch Maintenu sur `setupTerrain`, `ActiveRenderInfo` & `RenderManager`

- **Symptôme si violé** : en Freelook 360°, regarder derrière soi fait apparaître des trous de vide (chunks culled sur le frustum du corps) et les nametags / timers TNT / particules billboard restent orientés vers le corps au lieu de la caméra.
- **Règle absolue** (`MixinEntityRenderer.java`, `ClientEventBridge.java`, `MixinMinecraft.java`) :
  - Maintenir les angles Freelook (`MashFlags.freelookYaw/Pitch` + `prevFreelookYaw/Pitch`) actifs non seulement pendant `orientCamera`, mais aussi pendant `ActiveRenderInfo.updateRenderInfo`, `RenderGlobal.setupTerrain` et `RenderManager.cacheActiveRenderInfo` (ou garantir que ces 3 consommateurs lisent bien la caméra Freelook avant restauration).
  - Conserver une garde de restauration systématique en `finally` / `updateCameraAndRender(@At("HEAD"))` afin que `EntityPlayerSP.rotationYaw/Pitch` ne fuient **jamais** côté physique ou paquets réseau.
  - Ne jamais remettre `MashFlags.freelookActive = false` dans `MixinMinecraft.loadWorld` **avant** d'avoir restauré `mc.gameSettings.thirdPersonView` depuis `MashFlags.freelookSavedThirdPerson`.

---

## Invariant 9 — `enableAlpha()` + `alphaFunc(0.1F)` + Décalage Z dans Nametags & TNT Timers

- **Symptôme si violé** : si un renderer précédent laisse `alphaFunc(GL_GREATER, 0.5F)`, les fonds sombres (`alpha = 63/255 ≈ 0.247`) et les pseudos sneaking (`0x20FFFFFF`, `alpha ≈ 0.125`) sont 100 % rejetés par l'alpha test et disparaissent ; sans décalage Z, le texte et son fond Z-fightent.
- **Règle absolue** (`FastNametagRenderer.java`, `TntTimerRenderer.java`) :
  - Appeler explicitement `GlStateManager.enableAlpha(); GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1F);` après `pushMatrix()` dans `FastNametagRenderer.flushRange()` et `TntTimerRenderer.flushRange()`.
  - Décaler le texte vers la caméra devant son fond via `FastNametagRenderer.TEXT_Z_OFFSET = -0.04F` (dans le repère billboard `V * M = diag(+s, -s, -s)`, un Z négatif rapproche le texte de la caméra).
  - Quand l'ombre texte est active (`drawShadow == true` ou Passe 3 de `TntTimerRenderer`), garder `GlStateManager.depthMask(false)` pour éviter tout Z-fighting entre ombre et avant-plan.

---

## Invariant 10 — États GL (`matrixMode`, Hologrammes, ArmorStands) & Contraintes Mixin 0.7.11

1. **`GlStateCache.matrixMode` vs `EntityModelBatcher.capturing`** :
   - `GlStateCache.invalidateViewportAndMatrixMode()` (appelé sur `popAttrib()`) **DOIT** réinitialiser `matrixMode = GL11.GL_MODELVIEW` (en plus de `matrixModeKnown = false`).
   - `EntityModelBatcher.beginBatch()` doit forcer `GlStateManager.matrixMode(GL11.GL_MODELVIEW)` pour que `MixinGlStateManager` ne laisse jamais passer des `translate`/`rotate`/`scale` hors de la pile CPU.
2. **Lightmap des hologrammes (`MixinRenderManager`)** :
   - Ne sauter `getBrightnessForRender` / `setLightmapTextureCoords` que lorsque `PureFPSConfig.fastArmorStands && (PureFPSConfig.fastNametags || PureFPSConfig.transparentNametags)` (sinon un hologramme en profil `QUALITY` hérite du lightmap stale de l'entité précédente).
3. **Casques sur ArmorStands invisibles (`MixinArmorStandRenderer`)** :
   - Ne prendre le chemin rapide `purefps$renderHeadOnlyArmorStand` que si `headStack.getItem() instanceof ItemBlock || headStack.getItem() == Items.skull` (jamais pour un `ItemArmor`, sinon les casques portés par des ArmorStands invisibles disparaissent).
4. **Mixin `0.7.11-SNAPSHOT`** :
   - Dans `<init>`, seul `@At("RETURN")` est valide.
   - Tout nouveau Mixin doit être enregistré dans `src/main/resources/mixins.purefps.json` et validé par le test ASM dans `PureFPSCoreTest.java`.
