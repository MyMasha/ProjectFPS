//! Traduction anglaise des messages du launcher.
//!
//! Le code écrit ses messages en français ; ils sont traduits en un seul endroit, juste avant l'envoi
//! à l'interface. Un message sans traduction reste affiché tel quel.

use serde_json::Value;

/// `(français, anglais)` ; chaque `{}` reprend la partie variable du message, traduite à son tour.
#[rustfmt::skip]
const PHRASES: &[(&str, &str)] = &[
    // Préférences, profils, modules
    ("Chemin Java invalide (les chemins réseau UNC sont refusés).", "Invalid Java path (network UNC paths are not allowed)."),
    ("Le chemin Java doit pointer vers un exécutable local existant.", "The Java path must point to an existing local executable."),
    ("Seuls les exécutables Java (javaw.exe / java.exe) sont autorisés.", "Only Java executables (javaw.exe / java.exe) are allowed."),
    ("L'exécutable sélectionné n'est pas un runtime Java 8 valide.", "The selected executable is not a valid Java 8 runtime."),
    ("Chemin du dossier de jeu invalide.", "Invalid game folder path."),
    ("Le dossier de jeu doit être un chemin absolu sans '..'.", "The game folder must be an absolute path without '..'."),
    ("Dossier système refusé comme répertoire de jeu Minecraft.", "A system folder cannot be used as the Minecraft game folder."),
    ("Profil '{}' appliqué : distance de rendu 8 max, graphismes rapides, FPS illimités.", "Profile '{}' applied: render distance 8 max, fast graphics, unlimited FPS."),
    ("Profil '{}' appliqué (réglages graphiques : à changer aussi dans le jeu).", "Profile '{}' applied (change the graphics settings in game too)."),
    ("Profil '{}' appliqué.", "Profile '{}' applied."),
    ("Profil '{}' enregistré.", "Profile '{}' saved."),
    ("Profil '{}' importé et activé.", "Profile '{}' imported and applied."),
    ("Profil personnalisé supprimé.", "Custom profile deleted."),
    ("Profil exporté : {}", "Profile exported: {}"),
    ("Veuillez saisir un nom de profil.", "Please enter a profile name."),
    ("Réglages du module réinitialisés.", "Module settings reset."),
    ("Positions du HUD réinitialisées.", "HUD positions reset."),
    ("Style visuel global appliqué à tous les modules HUD.", "Global visual style applied to all HUD modules."),
    ("Mod activé.", "Mod enabled."),
    ("Mod désactivé.", "Mod disabled."),
    ("Mod supprimé du dossier mods/.", "Mod removed from the mods/ folder."),
    ("{} mod(s) .jar importé(s).", "{} .jar mod(s) imported."),
    ("Chemin de rapport de crash refusé par sécurité.", "Crash report path rejected for safety."),
    ("Processus Minecraft (PID {}) arrêté de force.", "Minecraft process (PID {}) was force-stopped."),
    ("Aucun processus Minecraft actif à arrêter.", "No running Minecraft process to stop."),
    ("Collecte du diagnostic détaillé en cours...", "Collecting detailed diagnostics..."),
    ("Diagnostic de lancement", "Launch diagnostics"),
    ("Étape en cours au moment du diagnostic : {}", "Step in progress at diagnostic time: {}"),
    ("Impossible de changer d'instance pendant un lancement ou une session active.", "Cannot switch instance while the game is launching or running."),
    ("Instance 1.8.9 PureFPS Vulkan (Bêta) active.", "PureFPS Vulkan (Beta) 1.8.9 instance active."),
    ("Instance 1.8.9 PureFPS active.", "PureFPS 1.8.9 instance active."),
    ("Pseudo hors-ligne invalide (lettres, chiffres et '_' uniquement).", "Invalid offline name (letters, digits and '_' only)."),
    ("Adresse IP du serveur invalide.", "Invalid server address."),
    ("Limite maximale de {} serveurs atteinte.", "Maximum of {} servers reached."),
    ("Serveur '{}' ajouté.", "Server '{}' added."),
    // Java
    ("Téléchargement d'Eclipse Temurin Java 8 64-bit...", "Downloading Eclipse Temurin Java 8 64-bit..."),
    ("{} configuré automatiquement.", "{} set up automatically."),
    ("Java 8 non détecté", "Java 8 not found"),
    ("Java 8u{} récent ({})", "Java 8u{}, recent ({})"),
    ("Java 8u{} ancien (mise à jour conseillée)", "Java 8u{}, outdated (update advised)"),
    ("Java personnalisé", "Custom Java"),
    ("[Java 8] Recherche de la dernière version Eclipse Temurin JRE 8 x64...", "[Java 8] Looking for the latest Eclipse Temurin JRE 8 x64..."),
    ("[Java 8] Téléchargement de {} ({} Mo)...", "[Java 8] Downloading {} ({} MB)..."),
    ("[Java 8] Téléchargement Temurin JRE 8 : {}...", "[Java 8] Downloading Temurin JRE 8: {}..."),
    ("[Java 8] Extraction du runtime Temurin Java 8 64-bit...", "[Java 8] Extracting the Temurin Java 8 64-bit runtime..."),
    ("[Java 8] {} installé avec succès ({}).", "[Java 8] {} installed ({})."),
    ("Impossible de joindre Adoptium GitHub Releases{}", "Cannot reach Adoptium GitHub Releases{}"),
    ("Intégrité SHA-256 invalide pour {}", "SHA-256 integrity check failed for {}"),
    ("Exécutable Java 8 introuvable ({}) — installez Java 8 récent dans Paramètres.", "Java 8 executable not found ({}) — install a recent Java 8 in Settings."),
    // Compte Microsoft
    ("Connectez d'abord un compte Microsoft Minecraft valide pour débloquer le mode hors-ligne.", "Sign in with a valid Minecraft Microsoft account first to unlock Offline mode."),
    ("Génération du code de connexion Microsoft sécurisé...", "Creating a secure Microsoft sign-in code..."),
    ("Rafraîchissement de la session Microsoft...", "Refreshing the Microsoft session..."),
    ("Compte Microsoft actif : {}", "Active Microsoft account: {}"),
    ("Compte Microsoft introuvable.", "Microsoft account not found."),
    ("Compte Microsoft retiré.", "Microsoft account removed."),
    ("Compte Microsoft déconnecté.", "Microsoft account signed out."),
    ("Compte Microsoft non enregistré : {}", "Microsoft account not saved: {}"),
    ("Connecté à Microsoft : {}", "Signed in to Microsoft: {}"),
    ("Vérification du jeton Xbox Live pour {}...", "Checking the Xbox Live token for {}..."),
    ("[AUTH] Rafraîchissement session Microsoft...", "[AUTH] Refreshing Microsoft session..."),
    ("Client ID Microsoft OAuth2 non configuré dans cette compilation open-source (définissez MASHCLIENT_MS_CLIENT_ID ou utilisez la release officielle GitHub).", "Microsoft OAuth2 Client ID is not set in this open-source build (set MASHCLIENT_MS_CLIENT_ID or use the official GitHub release)."),
    ("Impossible de joindre Microsoft OAuth2 (perte réseau persistante).", "Cannot reach Microsoft OAuth2 (network keeps dropping)."),
    ("Impossible de joindre {} (erreur réseau/TLS).", "Cannot reach {} (network/TLS error)."),
    ("Service Microsoft OAuth2 refusé (HTTP {}, {}).", "Microsoft OAuth2 refused the request (HTTP {}, {})."),
    ("Réponse Device Code Microsoft invalide.", "Invalid Microsoft device code response."),
    ("Réponse Device Code Microsoft incomplète.", "Incomplete Microsoft device code response."),
    ("Code d'appareil Microsoft invalide.", "Invalid Microsoft device code."),
    ("Autorisation refusée sur le compte Microsoft.", "Access was denied on the Microsoft account."),
    ("Le code Microsoft a expiré. Relancez la connexion.", "The Microsoft code has expired. Start sign-in again."),
    ("Erreur d'authentification Microsoft ({}). Réessayez la connexion.", "Microsoft sign-in error ({}). Try again."),
    ("Délai dépassé : validez le code sur microsoft.com/link puis réessayez.", "Timed out: confirm the code on microsoft.com/link, then try again."),
    ("Aucun jeton de rafraîchissement enregistré, reconnectez-vous.", "No saved refresh token, please sign in again."),
    ("Session Microsoft expirée{} cliquez sur votre compte en haut à droite pour vous reconnecter.", "Microsoft session expired{} click your account in the top-right corner to sign in again."),
    ("Réponse de rafraîchissement Microsoft invalide.", "Invalid Microsoft refresh response."),
    ("Réponse de rafraîchissement Microsoft vide.", "Empty Microsoft refresh response."),
    ("Identifiant Xbox UHS introuvable.", "Xbox UHS identifier not found."),
    ("Ce compte Microsoft n'a pas encore de profil Xbox (connectez-vous une fois sur xbox.com).", "This Microsoft account has no Xbox profile yet (sign in once on xbox.com)."),
    ("Xbox Live n'est pas disponible dans la région associée à ce compte Microsoft.", "Xbox Live is not available in this Microsoft account's region."),
    ("Vérification d'âge adulte requise sur le compte Microsoft (xbox.com).", "Adult verification is required on the Microsoft account (xbox.com)."),
    ("Compte mineur Microsoft : l'autorisation multijoueur d'un groupe familial Xbox est requise.", "Child Microsoft account: multiplayer permission from an Xbox family group is required."),
    ("Autorisation Xbox XSTS refusée pour ce compte.", "Xbox XSTS authorization was refused for this account."),
    ("Réponse Xbox XSTS illisible.", "Unreadable Xbox XSTS response."),
    ("Réponse Xbox Live invalide.", "Invalid Xbox Live response."),
    ("Réponse Minecraft Services illisible.", "Unreadable Minecraft Services response."),
    ("Ce compte Microsoft ne possède pas de licence Minecraft: Java Edition.", "This Microsoft account does not own Minecraft: Java Edition."),
    ("Autorisation Minecraft Services refusée lors de la lecture du profil.", "Minecraft Services refused access while reading the profile."),
    ("Profil Minecraft retourné invalide (pseudo ou UUID manquant).", "Invalid Minecraft profile received (missing name or UUID)."),
    // Mises à jour
    ("Vérification des GitHub Releases sur {}...", "Checking GitHub Releases on {}..."),
    ("Aucune mise à jour en attente.", "No pending update."),
    ("Téléchargement de MashClient v{}...", "Downloading MashClient v{}..."),
    ("MashClient est à jour (v{}).", "MashClient is up to date (v{})."),
    ("[Auto-Updater] À jour sur GitHub Releases (v{}).", "[Auto-Updater] Up to date on GitHub Releases (v{})."),
    ("MashClient v{} est déjà à jour.", "MashClient v{} is already up to date."),
    ("Aucune GitHub Release publiée sur {} pour l'instant.", "No GitHub Release published on {} yet."),
    ("[Auto-Updater] Dépôt {} joint (aucune Release publiée pour l'instant).", "[Auto-Updater] Reached {} (no release published yet)."),
    ("Dépôt {} joint : aucune Release publiée pour l'instant.", "Reached {}: no release published yet."),
    ("Nouvelle version v{} disponible sur GitHub Releases.", "New version v{} available on GitHub Releases."),
    ("[Auto-Updater] Mise à jour disponible : v{}.", "[Auto-Updater] Update available: v{}."),
    ("Mise à jour MashClient v{} disponible.", "MashClient update v{} available."),
    ("[Auto-Updater] Erreur : {}", "[Auto-Updater] Error: {}"),
    ("[Auto-Updater] Archive {} déployée dans mods/.", "[Auto-Updater] {} placed in mods/."),
    ("Mise à jour v{} prête — relancez MashClient pour activer le nouvel exécutable.", "Update v{} is ready — restart MashClient to use the new version."),
    ("MashClient v{} installé. Cliquez sur Relancer.", "MashClient v{} installed. Click Restart."),
    ("Mod MashClient v{} installé dans mods/.", "MashClient mod v{} installed in mods/."),
    ("Mod MashClient v{} mis à jour.", "MashClient mod v{} updated."),
    ("[Auto-Updater] Échec installation : {}", "[Auto-Updater] Install failed: {}"),
    ("Format du dépôt GitHub invalide (attendu : Propriétaire/Dépôt).", "Invalid GitHub repository format (expected: Owner/Repository)."),
    ("Nom de dépôt GitHub invalide.", "Invalid GitHub repository name."),
    ("Dépôt non autorisé par sécurité : seul le dépôt officiel '{}' est accepté.", "Repository not allowed for safety: only the official '{}' is accepted."),
    ("Réponse GitHub Release illisible: {}", "Unreadable GitHub Release response: {}"),
    ("Accès à l'API publique GitHub refusé ou limité (HTTP 401/403).", "Access to the public GitHub API was refused or limited (HTTP 401/403)."),
    ("Dépôt GitHub '{}' introuvable ou inaccessible.", "GitHub repository '{}' not found or not accessible."),
    ("Erreur GitHub API HTTP {} lors de la vérification du dépôt.", "GitHub API error HTTP {} while checking the repository."),
    ("Impossible de vérifier le dépôt GitHub: {}", "Cannot check the GitHub repository: {}"),
    ("Quota API publique GitHub temporairement atteint (HTTP 403). Réessayez plus tard.", "The public GitHub API limit was reached (HTTP 403). Try again later."),
    ("Connexion à GitHub impossible: {}", "Cannot connect to GitHub: {}"),
    ("Téléchargement '{}' impossible: {}", "Cannot download '{}': {}"),
    ("Téléchargement de {} ({}%)...", "Downloading {} ({}%)..."),
    ("Téléchargement '{}' interrompu : taille maximale dépassée.", "Download of '{}' stopped: maximum size exceeded."),
    ("Lecture réseau interrompue ({}): {}", "Network read interrupted ({}): {}"),
    ("Écriture disque ({}): {}", "Disk write ({}): {}"),
    ("Fichier téléchargé '{}' corrompu ou incomplet ({} octets).", "Downloaded file '{}' is corrupt or incomplete ({} bytes)."),
    ("Vérification d'intégrité SHA-256 échouée pour '{}' (fichier rejeté).", "SHA-256 integrity check failed for '{}' (file rejected)."),
    ("Mise à jour refusée : fichier SHA256SUMS.txt absent de cette GitHub Release.", "Update refused: SHA256SUMS.txt is missing from this GitHub Release."),
    ("Mise à jour refusée : empreinte SHA-256 absente dans SHA256SUMS.txt pour '{}'.", "Update refused: no SHA-256 checksum in SHA256SUMS.txt for '{}'."),
    ("Impossible de renommer l'exécutable actif pour mise à jour: {}", "Cannot rename the running program for the update: {}"),
    ("Échec de l'installation du nouvel exécutable: {}", "Could not install the new program: {}"),
    ("Impossible de relancer {}: {}", "Cannot restart {}: {}"),
    ("Trop de redirections HTTPS{}", "Too many HTTPS redirects{}"),
    ("Statut HTTP inattendu {} lors du téléchargement.", "Unexpected HTTP status {} while downloading."),
    ("Téléchargement échoué: {}", "Download failed: {}"),
    // Lancement
    ("Préparation du moteur MashClient...", "Preparing the MashClient engine..."),
    ("Synchronisation de purefps-*.jar...", "Syncing purefps-*.jar..."),
    ("[MOD] Vérification du mod MashClient...", "[MOD] Checking the MashClient mod..."),
    ("[MashClient] Téléchargement automatique du mod MashClient v{}...", "[MashClient] Downloading the MashClient mod v{}..."),
    ("Archive {} introuvable (lancez une mise à jour dans l'onglet Paramètres).", "Archive {} not found (run an update in the Settings tab)."),
    ("Archive mod '{}' corrompue ou invalide.", "Mod archive '{}' is corrupt or invalid."),
    ("Vérification du runtime Java 8", "Checking the Java 8 runtime"),
    ("Contrôle de la version Java 64-bit...", "Checking the 64-bit Java version..."),
    ("Installation d'Eclipse Temurin Java 8 (64-bit)", "Installing Eclipse Temurin Java 8 (64-bit)"),
    ("Téléchargement et extraction du runtime Java 8 sécurisé...", "Downloading and extracting the secure Java 8 runtime..."),
    ("Java 8 absent — installation automatique d'Eclipse Temurin JRE 8 x64", "Java 8 missing — installing Eclipse Temurin JRE 8 x64 automatically"),
    ("Java 8 ancien détecté — mise à niveau automatique vers Eclipse Temurin JRE 8 x64", "Outdated Java 8 found — upgrading to Eclipse Temurin JRE 8 x64 automatically"),
    ("Runtime Java 8 prêt : {}", "Java 8 runtime ready: {}"),
    ("Runtime configuré : {}", "Runtime set up: {}"),
    ("Synchronisation du mod MashClient", "Syncing the MashClient mod"),
    ("Vérification de purefps-*.jar dans mods/...", "Checking purefps-*.jar in mods/..."),
    ("Carte graphique haute performance demandée à Windows pour le jeu", "Asked Windows to run the game on the high-performance graphics card"),
    ("Mémoire ramenée de {} à {} Mo : le PC a {} Mo au total", "Memory lowered from {} to {} MB: this PC has {} MB in total"),
    ("Vérification des bibliothèques ({})", "Checking libraries ({})"),
    ("Contrôle des archives Minecraft 1.8.9 + Forge...", "Checking the Minecraft 1.8.9 + Forge archives..."),
    ("Copie locale des bibliothèques ({})", "Copying local libraries ({})"),
    ("Téléchargement des bibliothèques ({})", "Downloading libraries ({})"),
    ("{} prêt", "{} ready"),
    ("Bibliothèques 1.8.9 prêtes ({} au total : {} téléchargée(s), {} en cache)", "1.8.9 libraries ready ({} in total: {} downloaded, {} cached)"),
    ("Échec téléchargement bibliothèque {}: {}", "Could not download library {}: {}"),
    ("Vérification des assets Minecraft 1.8", "Checking the Minecraft 1.8 assets"),
    ("Contrôle de l'index assets/indexes/1.8.json...", "Checking assets/indexes/1.8.json..."),
    ("Téléchargement de l'index 1.8.json", "Downloading the 1.8.json index"),
    ("Récupération depuis piston-meta.mojang.com...", "Fetching from piston-meta.mojang.com..."),
    ("Impossible de télécharger l'index d'assets 1.8.json ({})", "Cannot download the 1.8.json asset index ({})"),
    ("Copie des assets locaux Minecraft 1.8", "Copying local Minecraft 1.8 assets"),
    ("Réutilisation du cache .minecraft/assets/objects...", "Reusing the .minecraft/assets/objects cache..."),
    ("Téléchargement de {} assets Minecraft 1.8.9 manquants...", "Downloading {} missing Minecraft 1.8.9 assets..."),
    ("Téléchargement des assets ({})", "Downloading assets ({})"),
    ("Téléchargement des sons et langues Minecraft 1.8.9...", "Downloading Minecraft 1.8.9 sounds and languages..."),
    ("Objet SHA-1 {}", "SHA-1 object {}"),
    ("{} sons ou langues n'ont pas pu être téléchargés : ils seront repris au prochain lancement.", "{} sounds or languages could not be downloaded: they will be retried at the next launch."),
    ("{} assets téléchargés ({} échec(s) sur {})", "{} assets downloaded ({} failed out of {})"),
    ("{} assets Minecraft 1.8.9 téléchargés", "{} Minecraft 1.8.9 assets downloaded"),
    ("Tous les assets Minecraft 1.8.9 sont déjà présents", "All Minecraft 1.8.9 assets are already present"),
    ("Assets Minecraft 1.8 vérifiés", "Minecraft 1.8 assets checked"),
    ("Préparation des bibliothèques natives 64-bit...", "Preparing the 64-bit native libraries..."),
    ("Extraction des bibliothèques natives 64-bit", "Extracting the 64-bit native libraries"),
    ("Extraction de lwjgl64.dll, OpenAL64.dll et jinput...", "Extracting lwjgl64.dll, OpenAL64.dll and jinput..."),
    ("DLL natives 64-bit prêtes : {}", "64-bit native DLLs ready: {}"),
    ("Préparation du JRE isolé pour Mesa3D Zink...", "Preparing the isolated JRE for Mesa3D Zink..."),
    ("Déploiement Vulkan Bêta (Mesa3D Zink)", "Setting up Vulkan Beta (Mesa3D Zink)"),
    ("Installation de opengl32.dll Zink auprès de lwjgl64.dll...", "Installing the Zink opengl32.dll next to lwjgl64.dll..."),
    ("Mesa3D Zink déployé : {}", "Mesa3D Zink ready: {}"),
    ("[Vulkan Bêta] Téléchargement de la couche Vulkan Zink (Mesa3D x64)...", "[Vulkan Beta] Downloading the Vulkan Zink layer (Mesa3D x64)..."),
    ("[Vulkan Bêta] Téléchargement du traducteur Vulkan Zink : {}...", "[Vulkan Beta] Downloading the Vulkan Zink translator: {}..."),
    ("[Vulkan Bêta] Pilote Mesa3D Zink (OpenGL -> Vulkan) prêt.", "[Vulkan Beta] Mesa3D Zink driver (OpenGL -> Vulkan) ready."),
    ("[Vulkan Bêta] Préparation de l'environnement Java 8 isolé Vulkan...", "[Vulkan Beta] Preparing the isolated Vulkan Java 8 environment..."),
    ("Impossible de télécharger le module Vulkan Bêta ({}) depuis {} : {}", "Cannot download the Vulkan Beta module ({}) from {}: {}"),
    ("Impossible de réinitialiser le JRE Vulkan isolé (fermez toute instance Minecraft ouverte) : {}", "Cannot reset the isolated Vulkan JRE (close any open Minecraft): {}"),
    ("Construction du classpath Forge 1.8.9", "Building the Forge 1.8.9 classpath"),
    ("Validation des 49 archives du classpath JVM...", "Checking the 49 JVM classpath archives..."),
    ("Bibliothèque manquante : {}", "Missing library: {}"),
    ("Lancement javaw.exe [{}] ({} Mo, {}, joueur: {})", "Starting javaw.exe [{}] ({} MB, {}, player: {})"),
    ("Démarrage de la JVM Minecraft 1.8.9", "Starting the Minecraft 1.8.9 JVM"),
    ("Lancement du processus javaw.exe...", "Starting the javaw.exe process..."),
    ("Impossible de lancer javaw.exe : {}", "Cannot start javaw.exe: {}"),
    ("Processus javaw.exe démarré (PID {})", "javaw.exe process started (PID {})"),
    ("Chargement de Forge 1.8.9 & Mods", "Loading Forge 1.8.9 & mods"),
    ("JVM active (PID {}) — initialisation de FML...", "JVM running (PID {}) — starting FML..."),
    ("Ouverture de MashClient", "Opening MashClient"),
    ("[MashClient] Processus Minecraft terminé ({}).", "[MashClient] Minecraft process ended ({})."),
    ("[MashClient] Session Microsoft renouvelée mais non enregistrée : {}", "[MashClient] Microsoft session renewed but not saved: {}"),
    ("Le mod PureFPS installé ne prend pas en charge le pont de session éphémère sécurisé. Mettez à jour le mod avant de lancer avec un compte Microsoft.", "The installed PureFPS mod does not support the secure session bridge. Update the mod before launching with a Microsoft account."),
    // Chargement du jeu
    ("Menu principal MashClient prêt", "MashClient main menu ready"),
    ("Fenêtre OpenGL/LWJGL créée — chargement des textures et mods", "OpenGL/LWJGL window created — loading textures and mods"),
    ("Chargement de FMLTweaker (Forge 1.8.9)", "Loading FMLTweaker (Forge 1.8.9)"),
    ("Initialisation de Forge Mod Loader 1.8.9", "Starting Forge Mod Loader 1.8.9"),
    ("Chargement des packs de ressources et textures...", "Loading resource packs and textures..."),
    ("Initialisation du moteur audio OpenAL...", "Starting the OpenAL audio engine..."),
    ("OpenAL initialisé avec succès", "OpenAL started"),
    ("Initialisation des mods Forge (PreInit/Init)", "Starting Forge mods (PreInit/Init)"),
    ("Tous les mods Forge 1.8.9 sont chargés", "All Forge 1.8.9 mods are loaded"),
    ("Analyse du dossier mods/", "Scanning the mods/ folder"),
    ("LWJGL initialisé (version {})", "LWJGL started (version {})"),
    ("Atlas de textures GPU compilé", "GPU texture atlas built"),
    // Plantages et blocages
    ("Minecraft a planté", "Minecraft crashed"),
    ("Erreur critique détectée pendant le chargement de Forge 1.8.9.", "A critical error occurred while loading Forge 1.8.9."),
    ("Erreur au lancement de Minecraft", "Minecraft launch error"),
    ("Le processus Minecraft s'est arrêté de manière inattendue{}.", "The Minecraft process stopped unexpectedly{}."),
    ("Minecraft s'est fermé avec une erreur", "Minecraft closed with an error"),
    ("Blocage détecté (Not Responding)", "Freeze detected (Not Responding)"),
    ("Blocage « Not Responding » confirmé ({}s) — {}", "Freeze confirmed ({}s) — {}"),
    ("Le client ne répond plus depuis {}s ({}). Localisation : {}", "The client has not responded for {}s ({}). Location: {}"),
    ("Emplacement précis du blocage : {}", "Exact freeze location: {}"),
    ("État du Client thread : {}", "Client thread state: {}"),
    ("Mod tiers détecté dans la pile d'appels : {}", "Third-party mod found in the call stack: {}"),
    ("Diagnostic détaillé demandé pendant le chargement", "Detailed diagnostics requested while loading"),
    ("Fenêtre Minecraft momentanément occupée — analyse en cours...", "Minecraft window is busy — checking..."),
    ("Fenêtre Minecraft ne répond plus (Windows IsHungAppWindow)", "Minecraft window is not responding (Windows IsHungAppWindow)"),
    ("Thread principal Minecraft (Client thread) figé — pile JVM capturée", "Minecraft main thread (Client thread) frozen — JVM stack captured"),
    ("Étape lente ({}s sans nouvelle sortie Forge) — cliquez sur Diagnostic si le jeu semble bloqué", "Slow step ({}s without new Forge output) — click Diagnostic if the game seems stuck"),
    ("Démarrage Minecraft bloqué (aucune progression Forge depuis 30s)", "Minecraft startup stuck (no Forge progress for 30s)"),
    ("MashClient (Not Responding) détecté", "MashClient (Not Responding) detected"),
    ("L'interface MashClient s'est figée pendant {}s lors de l'étape : {}.", "The MashClient window froze for {}s during this step: {}."),
    ("Système : {}", "System: {}"),
    ("Carte graphique : {}", "Graphics card: {}"),
    ("Mémoire RAM : {} Mo libres / {} Mo total", "RAM: {} MB free / {} MB total"),
    ("Mémoire RAM : {} Mo alloués JVM (système : {} Mo libres / {} Mo total)", "RAM: {} MB for the JVM (system: {} MB free / {} MB total)"),
    ("Processeur & Affichage : {} threads logiques · Mise à l'échelle DPI {}%", "CPU & display: {} logical threads · DPI scaling {}%"),
];

fn match_template<'a>(pattern: &str, text: &'a str) -> Option<Vec<&'a str>> {
    let mut parts = pattern.split("{}");
    let mut rest = text.strip_prefix(parts.next()?)?;
    let mut captures = Vec::new();
    let mut parts = parts.peekable();
    while let Some(literal) = parts.next() {
        if parts.peek().is_none() {
            // Dernier morceau : il doit terminer le message.
            captures.push(rest.strip_suffix(literal)?);
            return Some(captures);
        }
        let at = rest.find(literal)?;
        captures.push(&rest[..at]);
        rest = &rest[at + literal.len()..];
    }
    rest.is_empty().then_some(captures)
}

fn literal_len(pattern: &str) -> usize {
    pattern.len() - 2 * pattern.matches("{}").count()
}

fn translate_depth(text: &str, depth: u8) -> Option<String> {
    if depth == 0 || text.is_empty() {
        return None;
    }
    let best = PHRASES
        .iter()
        .filter_map(|(fr, en)| Some((literal_len(fr), *en, match_template(fr, text)?)))
        .max_by_key(|(len, _, _)| *len);
    if let Some((_, en, captures)) = best {
        let mut out = String::with_capacity(text.len());
        for (i, piece) in en.split("{}").enumerate() {
            if i > 0 {
                let raw = captures.get(i - 1).copied().unwrap_or("");
                out.push_str(&translate_depth(raw, depth - 1).unwrap_or_else(|| raw.to_owned()));
            }
            out.push_str(piece);
        }
        return Some(out);
    }
    // Étiquette de journal, ex. « [MashClient] message »
    let end = text.starts_with('[').then(|| text.find("] "))??;
    let (tag, body) = text.split_at(end + 2);
    Some(format!("{tag}{}", translate_depth(body, depth - 1)?))
}

/// Traduit un message français en anglais, ligne par ligne.
pub fn to_english(text: &str) -> String {
    text.split('\n')
        .map(|line| translate_depth(line, 4).unwrap_or_else(|| line.to_owned()))
        .collect::<Vec<_>>()
        .join("\n")
}

/// Traduit toutes les chaînes d'une valeur JSON destinée à l'interface.
pub fn translate_json(value: &mut Value) {
    match value {
        Value::String(s) => *s = to_english(s),
        Value::Array(items) => items.iter_mut().for_each(translate_json),
        Value::Object(map) => map.values_mut().for_each(translate_json),
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_templates_nesting_and_fallback() {
        assert_eq!(to_english("Mod activé."), "Mod enabled.");
        assert_eq!(
            to_english("[MashClient] Processus Minecraft terminé (exit code: 0)."),
            "[MashClient] Minecraft process ended (exit code: 0)."
        );
        assert_eq!(
            to_english("[Auto-Updater] Erreur : Connexion à GitHub impossible: timeout"),
            "[Auto-Updater] Error: Cannot connect to GitHub: timeout"
        );
        assert_eq!(to_english("Vérification des bibliothèques (3/52)"), "Checking libraries (3/52)");
        assert_eq!(to_english("[12:00:00] [Client thread/INFO]: Setting user"), "[12:00:00] [Client thread/INFO]: Setting user");
        assert_eq!(to_english("Mod activé.\nautre"), "Mod enabled.\nautre");
    }

    #[test]
    fn test_every_phrase_translates_and_keeps_its_placeholders() {
        for (fr, en) in PHRASES {
            assert_eq!(fr.matches("{}").count(), en.matches("{}").count(), "{fr}");
            let sample = fr.replace("{}", "7");
            assert_eq!(to_english(&sample), en.replace("{}", "7"), "{fr}");
        }
    }
}
