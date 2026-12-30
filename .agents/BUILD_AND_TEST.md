# Build, Tests, Packaging, QA Benchmark & Pièges Java 8

Ce document fournit les commandes exactes **Windows PowerShell 5.1** pour compiler, tester, diagnostiquer et packager ProjectFPS / MashClient.

> **Attention Shell Windows** : sur cette machine, PowerShell 5.1 n'accepte pas `&&` ni `||`. Enchaîner avec `;` et vérifier `$LASTEXITCODE` (ou `$ErrorActionPreference = "Stop"`).

---

## 1. Prérequis Environnement Windows

- **JDK 17** : requis pour exécuter Gradle `8.8` + Architectury Loom `0.10.0.5` (ex. `C:\Program Files\Eclipse Adoptium\jdk-17.*-hotspot`).
- **JDK 8** : requis comme toolchain cible (`JavaLanguageVersion.of(8)`) pour compiler `src/main/java` et `src/test/java` (ex. `C:\Program Files\Eclipse Adoptium\jdk-8.*-hotspot`).
- **Rust stable** (`x86_64-pc-windows-msvc`) + **Windows SDK** (`rc.exe` pour `launcher/build.rs`).
- **Edge WebView2 Runtime** (inclus dans Windows 11 / Edge).
- **Inno Setup 6** (`ISCC.exe`) pour `MashClient-Windows-Setup.exe`.
- **Node.js** *(optionnel, recommandé)* : permet de valider la syntaxe JS extraite de `launcher/src/ui.html` via `node --check`.

---

## 2. Mod Java Forge 1.8.9 (Gradle)

### 2.1 Commandes courantes
```powershell
# Exécuter toute la suite JUnit 4 (inclut la vérification bytecode ASM des 91 Mixins)
.\gradlew.bat test

# Compiler, tester, shadowJar + remapJar -> build\libs\purefps-<version>.jar
.\gradlew.bat test remapJar

# Lancer le client dev Forge 1.8.9 avec MixinTweaker + mixin.debug=true
.\gradlew.bat runClient
```

### 2.2 Forcer explicitement JDK 17 (Gradle) + JDK 8 (Toolchain)
Si l'auto-détection échoue ou en mode CI sans daemon :
```powershell
$jdk17 = (Get-ChildItem "C:\Program Files\Eclipse Adoptium\jdk-17*" -Directory | Select-Object -First 1).FullName
$jdk8  = (Get-ChildItem "C:\Program Files\Eclipse Adoptium\jdk-8*"  -Directory | Select-Object -First 1).FullName

.\gradlew.bat test remapJar --no-daemon `
  "-Dorg.gradle.java.home=$jdk17" `
  "-Porg.gradle.java.installations.paths=$jdk8,$jdk17"
```

### 2.3 Artefacts produits
- `build\libs\purefps-<version>.jar` : JAR final remappé SRG + Mixin `0.7.11-SNAPSHOT` shadé + `LICENSE` + `THIRD_PARTY_LICENSES.md` dans `META-INF`.
- `build\intermediates\` : `without-deps` et `non-obfuscated-with-deps` (intermédiaires, ne jamais distribuer).

---

## 3. Launcher Desktop Rust (`MashClient.exe`) & Validation `ui.html`

### 3.1 Build & Tests Cargo
```powershell
Push-Location launcher
cargo check --all-targets
cargo test -- --skip test_live_microsoft_device_code_endpoint
cargo build --release
Pop-Location
```
- Binaire produit : `launcher\target\release\MashClient.exe`.
- `launcher/build.rs` embarque `mashclient.ico`, `mashclient.manifest`, `VERSIONINFO` et `MASHCLIENT_MS_CLIENT_ID` (lu depuis l'env ou `launcher/.ms_client_id`).
- **Build reproductible (chemins anonymisés, comme en CI/release)** :
  ```powershell
  $repoRoot = (Get-Location).Path
  $cargoHome = if ($env:CARGO_HOME) { $env:CARGO_HOME } else { Join-Path $env:USERPROFILE ".cargo" }
  $env:RUSTFLAGS = "--remap-path-prefix=$repoRoot=/src --remap-path-prefix=$cargoHome=/cargo -C link-arg=/PDBALTPATH:%_PDB%"
  Push-Location launcher; cargo build --release; Pop-Location
  Remove-Item Env:\RUSTFLAGS
  ```

### 3.2 Validation Syntaxe JS de `launcher/src/ui.html`
Avant tout `cargo build`, valider les blocs `<script>` de `ui.html` :
```powershell
$html = Get-Content launcher\src\ui.html -Raw
$scripts = [regex]::Matches($html, '(?s)<script>(.*?)</script>') | ForEach-Object { $_.Groups[1].Value }
Set-Content -Path "$env:TEMP\mash_ui_check.js" -Value ($scripts -join "`n") -Encoding UTF8
node --check "$env:TEMP\mash_ui_check.js"
```

---

## 4. Packaging Inno Setup 6, Zink SHA-256 & Release

### 4.1 Vérification de l'archive Mesa3D Vulkan/Zink
L'archive suivie `dist\mashclient-vulkan-zink-win64.zip` est vérifiée en mode fail-closed par SHA-256 :
```powershell
(Get-FileHash -Path "dist\mashclient-vulkan-zink-win64.zip" -Algorithm SHA256).Hash.ToLowerInvariant()
# Empreinte attendue : d3f71e2ef11c032a6d7b507ee2f6bab6ca3fb20543944af70982fc24b92604cb
```

### 4.2 Compilation Installateur Inno Setup 6
```powershell
$ver = (Select-String -Path "gradle.properties" -Pattern '^version=(.+)$').Matches.Groups[1].Value.Trim()
New-Item -ItemType Directory -Force -Path "build\installer-ci" | Out-Null
$outAbs = (Resolve-Path "build\installer-ci").Path
& "C:\Program Files (x86)\Inno Setup 6\ISCC.exe" "/DMyAppVersion=$ver" "/O$outAbs" "launcher\installer\mashclient.iss"
```
Produit `build\installer-ci\MashClient-Windows-Setup.exe`.

### 4.3 Workflows CI & Publication
- **CI** (`.github/workflows/ci.yml`) : exécute `mod-189` (Ubuntu, Zulu JDK 8 + 17, `./gradlew test remapJar`) et `launcher-windows` (Windows, `cargo test`, `cargo build --release`, validation Inno Setup 6).
- **Release officielle** (`.github/workflows/release.yml`) : déclenchée sur tag `vX.Y.Z` (avec secret GitHub `MASHCLIENT_MS_CLIENT_ID`), publie atomiquement Setup + Portable + JAR + Zink + Licences + `SHA256SUMS.txt`.
- **Release locale** : `.\scripts\release-local.ps1 -Version "v1.0.18"` (nécessite `MASHCLIENT_MS_CLIENT_ID` ou `launcher\.ms_client_id`, `ISCC.exe` et `gh` CLI).

---

## 5. Suite Benchmark QA Verrouillée (`qa_benchmarks_locked/`)

> **INTERDICTION** : ne modifie jamais les fichiers listés dans `qa_benchmarks_locked\CHECKSUMS.sha256` (`qa_harness.jar`, `qa_criteria.json`, `run_qa_suite.ps1`, etc.).

### 5.1 Commandes
```powershell
# 1. Vérifier l'intégrité cryptographique de la suite QA
powershell -NoProfile -ExecutionPolicy Bypass -File .\qa_benchmarks_locked\verify_integrity.ps1

# 2. Exécuter la suite complète T01–T10 sous Vulkan/Zink (timeout global 10 min)
powershell -NoProfile -ExecutionPolicy Bypass -File .\qa_benchmarks_locked\run_qa_suite.ps1 -Label "Wave4_Check"
```

> **Note pratique** : `run_qa_suite.ps1` (verrouillé par SHA-256) cherche historiquement `build\libs\purefps-1.0.4.jar` et `launcher\target\release\MashClient.exe`. Si la version courante de `gradle.properties` est supérieure (ex. `1.0.18`), copier temporairement `build\libs\purefps-<ver>.jar` vers `build\libs\purefps-1.0.4.jar` avant de lancer le script (sans modifier `run_qa_suite.ps1`).

### 5.2 Seuils de validation (`qa_criteria.json`)
- **Exigences globales** : `renderer = "vulkan"`, `requireZink = true`, `requireVisualOk = true`, `minWindow1sFps >= 200.0`, `onePercentLow >= 120.0`.
- **Cibles Avg FPS** : `T02_IDLE_SUPERFLAT >= 400`, `T03_CAMERA_PAN_360 >= 380`, `T04_FAST_MOVEMENT >= 350`, `T05_BLOCK_UPDATES >= 300`, `T06_CHUNK_LOAD_STRESS >= 250`, `T07_PARTICLES_ENTITIES >= 300`, `T08_HUD_GUI_OVERLAY >= 350`, `T09_EXTENDED_STABILITY >= 380`, `T10_FRAME_PACING >= 400`.
- **Stabilité mémoire T09 (15s → 120s)** : `maxVramDeltaMb <= 16.0 MB`, `maxRamDirectDeltaMb <= 32.0 MB`.
- Les résultats sont archivés en mode append-only dans `qa_benchmarks_locked\results_history.md` et chaque run génère `summary.json`, `os_telemetry.csv`, `mc_stdout.log` et `frames_T01..T10.csv`.

---

## 6. Vérification Bytecode Forge 1.8.9 via `javap`

Avant d'écrire ou modifier un `@Inject`, `@Redirect` ou `@Overwrite`, **vérifie toujours les signatures exactes MCP 1.8.9** avec `javap` sur le JAR remappé dans le cache Loom :

```powershell
# Trouver le JAR Minecraft+Forge 1.8.9 remappé MCP dans .gradle/loom-cache
$mcJar = Get-ChildItem -Path ".gradle\loom-cache" -Recurse -Filter "*mapped*.jar" |
         Sort-Object Length -Descending | Select-Object -First 1 -ExpandProperty FullName
Write-Output "JAR=$mcJar"

# Inspecter les signatures et descripteurs exacts d'une classe cible
$javap = Join-Path ((Get-ChildItem "C:\Program Files\Eclipse Adoptium\jdk-8*" -Directory | Select-Object -First 1).FullName) "bin\javap.exe"
& $javap -cp $mcJar -p -s net.minecraft.client.renderer.EntityRenderer
& $javap -cp $mcJar -p -c net.minecraft.client.renderer.entity.RenderManager | Select-String -Pattern "renderDebugBoundingBox|shouldRender" -Context 2,8
```

---

## 7. Pièges Java 8 & Sponge Mixin 0.7.11 à Éviter

| Piège | Interdit (Java 9+ / Mixin récent) | Remplacement Java 8 / Mixin 0.7.11 |
| :--- | :--- | :--- |
| Collections immutables | `List.of(...)`, `Set.of(...)`, `Map.of(...)` | `Arrays.asList(...)`, `Collections.singletonList(...)`, `Collections.unmodifiableList(...)` |
| Inférence locale | `var x = ...;` | Type explicite (`int x = ...;`, `List<String> list = ...;`) |
| Chaînes / Fichiers / Flux | `str.isBlank()`, `str.strip()`, `str.repeat(n)`, `Files.readString(...)`, `in.readAllBytes()`, `Optional.isEmpty()` | `str.trim().isEmpty()`, `PureFPSIo.readAllBytesBounded(...)`, `new String(bytes, StandardCharsets.UTF_8)`, `!opt.isPresent()` |
| Constructeurs Mixin | `@Inject(method = "<init>", at = @At("HEAD"))` | **`@At("RETURN")` uniquement** (Sponge Mixin `0.7.11-SNAPSHOT` interdit toute injection avant le retour du constructeur) |
| Champs/méthodes ajoutés | Champs sans annotation dans un `@Mixin` | Toujours annoter `@Unique` et préfixer `purefps$` pour éviter toute collision avec Minecraft/Forge/autres mods |
| Descripteurs LWJGL / Forge | Oublier `remap = false` sur LWJGL/Forge | Ajouter `remap = false` dans `@At(..., remap = false)` pour les cibles hors MCP (`org.lwjgl.*`, `net.minecraftforge.*`) |
| Encodage sources | Caractères spéciaux dépendants de la locale Windows | Fichiers UTF-8 (`options.encoding = "UTF-8"`) ; utiliser `\u00a7` pour `§` et `\uXXXX` dans les chaînes critiques |
