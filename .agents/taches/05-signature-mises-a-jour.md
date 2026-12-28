# 5. Signer les mises à jour

**Constat :** les mises à jour sont vérifiées avec `SHA256SUMS.txt`, publié au même endroit que les fichiers. Cela protège d'un téléchargement abîmé, pas d'un compte GitHub piraté.

**Bloqué par :** le propriétaire doit créer une paire de clés et garder la clé privée, uniquement dans les secrets GitHub Actions. Elle ne doit jamais entrer dans le dépôt.

**À faire ensuite :**
1. Signer `SHA256SUMS.txt` dans `.github/workflows/release.yml`.
2. Mettre la clé publique dans le launcher et refuser toute mise à jour mal signée (`launcher/src/updater.rs`).
3. Tester : signature valide, absente, fausse, mauvaise clé.

**Attention :** les versions déjà installées ne connaissent pas la signature. La première version signée doit encore pouvoir s'installer depuis elles.
