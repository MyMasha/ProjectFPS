# Règles

## Avec le propriétaire
- Répondre en français, avec des mots simples.
- Pas de pull request, de fusion ni de publication sans demande explicite.
- Ne jamais annoncer un gain de FPS sans l'avoir mesuré. Dire où il a été mesuré.

## Code
- Mod : Java 8, Forge 1.8.9, Mixin, LWJGL 2. Pas d'API plus récente.
- Launcher : Rust. Toute l'interface est dans `launcher/src/ui.html`.
- Chaque texte visible existe en français et en anglais (`data-i18n-fr` / `data-i18n-en` côté launcher).
- Aucune allocation inutile dans le code appelé à chaque image.
- Tout changement de rendu se vérifie en OpenGL **et** en Vulkan (Zink), avec une capture d'écran.
- Ne jamais désactiver un test pour faire passer la vérification.
- Ne jamais écrire de clé, jeton ou identifiant dans le dépôt (voir `.gitignore`).

## Vérifications avant de pousser
```bash
./gradlew test remapJar
```
```bash
cd launcher && cargo test && cargo clippy --all-targets
```

## Publier une version (seulement sur demande)
1. Changer la version partout où l'ancienne apparaît (commit de référence : « Version 1.0.12 »).
2. Fusionner dans `main`, attendre que la vérification GitHub soit verte.
3. Pousser le tag `vX.Y.Z`. Si le tag est refusé, lancer le workflow `release.yml` à la main sur `main` avec `tag=vX.Y.Z`.
