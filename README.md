# BUDDY-THE-ROBOT

App Android pour le robot Buddy (Blue Frog Robotics), sous BuddyOS (Android 9), utilisée comme mascotte d'Epitech La Réunion au **Salon de l'Étudiant** et aux **Journées Portes Ouvertes**.

## Deux apps : salon et JPO (product flavors)

Une seule base de code, deux apps installables côte à côte sur Buddy :

| Flavor | applicationId | Nom sur Buddy | Contenu propre |
|---|---|---|---|
| `salon` | `com.example.buddyug` | Buddy Salon | `app/src/salon/java/.../EventConfig.kt` |
| `jpo` | `com.example.buddyug.jpo` | Buddy JPO | `app/src/jpo/java/.../EventConfig.kt` |
| `balade` | `com.example.buddyug.balade` | Buddy Balade | `app/src/balade/java/.../EventConfig.kt` + `Wanderer.kt` |

- `EventConfig.kt` : contexte du prompt (où est Buddy), accueil vocal, phrases de repli, libellé en haut de l'écran de diffusion.
- Tout le reste est commun (`app/src/main/`) : boucle Q&A, jeux, infos Epitech (`SystemPrompt.kt`), écran. Un correctif dans `main` profite aux deux.
- Pour rendre un autre élément propre à un événement (ex. les jeux de `MarkerGames.kt`), déplacer le fichier de `main/` vers `salon/` **et** `jpo/` (une copie par flavor).
- **Mode balade** (`Wanderer.kt`) : Buddy démarre **à l'arrêt**. Toucher le haut de la tête ou dire « va te promener » le lance ; « arrête-toi » ou un nouveau toucher l'arrête. Il roule au hasard, s'arrête à 1 m de tout obstacle (ToF + ultrasons) et fait demi-tour devant un vide. Quand on lui parle, il s'arrête, cherche la personne à la caméra et se tourne vers elle, puis reprend ce qu'il faisait (balade, suivi ou arrêt) après 20 s de silence. « Suis-moi » : il suit la personne détectée, toujours à 1 m minimum, **sans limite de temps, jusqu'à « stop »** (s'il la perd, il la cherche). « Arrête-toi » / « stop » : **arrêt définitif**, il ne repart que sur « va te promener » ou un toucher de tête. Les changements de mode ne viennent que des commandes vocales : une balise `[BALADE]` ou `[STOP]` ajoutée par l'IA est ignorée pendant un suivi ou un arrêt (`Wanderer.handleFromAi`). Il répond aux questions dans tous les modes (balade, suivi, arrêt, discussion). Si BuddyOS le laisse en arrière-plan plus de 20 s (Launcher au premier plan, Buddy sourd), il se fait relancer par le Companion, au plus une fois par minute. Pas de jeux à cartes dans ce mode (la caméra sert à repérer les personnes). Réglages (vitesses, distance, sens de rotation) : `companion object` de `Wanderer.kt`.
- Les apps utilisent toutes le port 8080 : une seule doit tourner à la fois. `./buddy restart` arrête les deux avant de lancer la bonne. C'est Balade qui démarre automatiquement au boot (`"Autostart": true` dans `/sdcard/Configs/Applications/com.example.buddyug.balade/config.json`, `false` pour Salon et JPO) : une seule app doit avoir `true`.

## Setup

1. Copier `local.properties.example` vers `local.properties` (déjà ignoré par git) et renseigner :
   - `sdk.dir` vers ton Android SDK
   - `buddy.repo.username` / `buddy.repo.password` : identifiants du repo Maven privé BFR (Artifactory)
   - `groq.api.key` : clé API Groq (Q&A), injectée dans `BuildConfig.GROQ_API_KEY`
2. Ouvrir le projet dans Android Studio et laisser Gradle sync (le wrapper `./gradlew` est déjà fourni, Gradle 9.4.1 / JDK 17+).
3. `applicationId` par défaut : `com.example.buddyug` — à renommer dans `app/build.gradle.kts` et le package Kotlin si besoin.

## Lancer / relancer Buddy (`./buddy`)

Une fois `buddy.ip=<ip_du_robot>` renseigné dans `local.properties` (ou via `BUDDY_IP=<ip> ./buddy ...`) :

| Commande | Effet |
|---|---|
| `./buddy deploy [salon\|jpo]` | build de l'écran Next.js + APK, installation, relance de l'app, attente qu'elle réponde, ouverture de l'écran |
| `./buddy restart` | relance l'app sans redémarrer le robot (~5 s) |
| `./buddy reboot` | redémarre tout le robot, pour les cas bloqués (~1 min, **sur secteur**) |
| `./buddy status` | robot connecté ? app lancée ? écran joignable ? |
| `./buddy logs` | logs de l'app en direct (Ctrl+C pour quitter) |
| `./buddy screen` | ouvre `http://<ip>:8080/` dans le navigateur |

Toutes les commandes prennent l'événement en 2e argument (`./buddy deploy jpo`, `./buddy restart jpo`…), ou via `BUDDY_EVENT=jpo`. Par défaut : `balade`.

Comment `restart` relance l'app : BuddyCore refuse un `adb shell am start` direct de `MainActivity` (log « The activity will be restarted by companion », puis déconnexion du SDK). Au boot, le Companion ne lance pas l'app directement : il passe par son activité relais exportée `com.bfr.buddy.companion/com.bfr.buddy.utils.ActivityLauncher`, avec les extras `ActivityResultTracker_packageName_to_launch`, `ActivityResultTracker_activityName_to_launch` et `ActivityResultTracker_should_launch_with_isLockTask`. `restart` fait pareil après un `force-stop` : le Companion crée sa mission, donne le focus à l'app, et elle démarre normalement.

`reboot` est à éviter sur batterie : le 2026-11-11, après un `adb reboot` sur batterie, Buddy est resté éteint (écran noir, plus sur le réseau) jusqu'à un rallumage manuel. Pendant le salon, garde-le branché. Le 2026-11-30, même branché, il est aussi resté éteint après un reboot : reste à côté de lui pour le rallumer au bouton si besoin. Après le rallumage, Balade démarre seule.
## Fonctionnalités

Buddy reste immobile. `MainActivity` fait tourner un robot conversationnel :

- **Q&A vocal** : boucle STT (Google, français) → [Groq](https://groq.com) (`qwen/qwen3.8-27b`, constante `GROQ_MODEL` ; `llama-3.3-70b-versatile` a été retiré de Groq en 2026) → TTS, avec historique de conversation. Le prompt système (`SystemPrompt.kt` + `EventConfig.kt` du flavor) cible les lycéens, les étudiants en réorientation et leurs parents : présentation d'Epitech et du Hub, débouchés, ton tutoyant et motivant, réponse dans la langue du visiteur (français, anglais, créole…), 2-3 phrases maximum. **Il interdit d'inventer des chiffres** (tarifs, dates, places, salaires) : pour tout ce qui est administratif, Buddy renvoie vers l'équipe du stand ou epitech.eu. Pour un autre événement : nouveau flavor + son `EventConfig.kt`.
- **Jeux à marqueurs** : Profil tech et Quiz Vrai ou Faux, joués avec des cartes ArUco (voir la section dédiée plus bas).
- **Scan de marqueurs ArUco** : `BuddySDK.Vision.getListOfArucos(ArucoDictionary.DICT_4X4_50)` en polling (400ms), confirmation sur 3 détections consécutives pour éviter les faux positifs, le numéro détecté est diffusé à l'écran (l'annonce vocale est actuellement vide, donc désactivée). Voir les commentaires dans `MainActivity.kt` pour l'historique du diagnostic (dictionnaire, permission `VISION`, tracker de personnes concurrent).
- **Écran de diffusion en direct** (`display/`) : un mini-serveur HTTP + WebSocket embarqué (`StateServer.kt`, NanoHTTPD) sert une page Next.js qui affiche en direct ce que Buddy entend/répond, pour un écran annexe au stand du salon. Voir la section dédiée plus bas.

## Connexion au robot (ADB WiFi)

```bash
adb connect <ip_buddy>:5555
adb devices
```

À l'école, Buddy est sur le WiFi interne : **BorneHub** en dev, **Connected** en prod, avec une IP différente sur chacun. Renseigne `buddy.ip.dev` et `buddy.ip.prod` dans `local.properties`, puis bascule :

```bash
./buddy net        # affiche les deux IP et celle qui est active
./buddy net dev    # BorneHub : copie buddy.ip.dev dans buddy.ip et se connecte
./buddy net prod   # Connected
```

`buddy.ip` reste l'IP active : c'est elle que lisent `./buddy` et le pont Reachy (`buddy_bridge.py`, `duo.py`).

## Config app sur le robot (une fois par device, pour éviter que BuddyCore ne coupe l'app)

```bash
adb -s <ip>:5555 shell "echo '{
  \"AskToQuit\": false,
  \"Autostart\": true,
  \"CloseWidgetVisibility\": \"NEVER\",
  \"MenuWidgetVisibility\": \"NEVER\",
  \"Name\": \"<NomApp>\",
  \"Package\": \"<applicationId>\",
  \"ShowInMenu\": true,
  \"DevOnly\": false
}' > /sdcard/Configs/Applications/<applicationId>/config.json"
adb -s <ip>:5555 reboot
```

Le champ `companionMode: autonomous` évoqué dans certains guides BFR n'existe pas dans le SDK réel (`CompanionMode` n'a que `NORMAL`/`EMPTY`, confirmé par décompilation) et aucune autre appli du device ne l'utilise — retiré ici. Le hotword "Ok Buddy" (moteur Cerence/VoCon) qui coupait l'app est géré côté code via `BuddySDK.Speech.unloadVoCon()` dans `onSDKReady`.

## Prononciation

Buddy prononce parfois mal certains mots (noms propres, sigles). Le dictionnaire `PRONUNCIATIONS` dans `MainActivity.kt` remplace ces mots par une écriture phonétique, **uniquement dans le texte envoyé à la voix** : l'écran garde l'orthographe correcte. Pour corriger un mot, ajouter une ligne `"mot" to "écriture phonétique"` puis `./buddy deploy`. Les remplacements ignorent la casse, ne touchent que les mots entiers, et les entrées les plus longues passent en premier (`Pré-MSc` avant `MSc`).

## Écran de diffusion (Salon de l'Étudiant)

Un écran annexe affiche en direct l'état de la conversation (écoute / réflexion / réponse, historique des derniers échanges, dernier marqueur scanné) — utile pour un public non-technique dans un salon bruyant qui ne sait pas toujours si Buddy a compris.

**Architecture** : tout est servi par le robot lui-même, aucune autre machine n'a besoin de tourner pendant le salon.

```
[Android App]  --state changes-->  [StateServer.kt : NanoHTTPD]
                                     ├─ sert la page Next.js (assets/web/)
                                     └─ diffuse l'état en WebSocket (/ws)
                                              |
                        http://<ip_buddy>:8080/  <-- navigateur de l'écran
```

**Message WebSocket** (un par changement d'état, le dernier est renvoyé à chaque nouvelle connexion) :

```json
{ "state": "idle|listening|thinking|speaking|marker", "heard": "texte entendu ou null",
  "response": "réponse de Buddy ou null", "marker": 5, "timestamp": 1794222094050 }
```

**Ce qu'affiche l'écran** (`display/app/page.tsx`, charte graphique Epitech) :
- logo officiel Epitech (`display/public/epitech-logo.svg`, version blanche, à ne pas modifier selon la charte) et indicateur de connexion ;
- l'état de Buddy, avec une couleur par état : vert Tech = écoute, orange Together = réflexion, rose Tomorrow = réponse ;
- la question entendue et la réponse en grand ; pendant la réflexion, la nouvelle question remplace l'échange précédent, qui passe dans l'historique ;
- un historique des derniers échanges, gardé côté navigateur et dédoublonné par `timestamp` (un rechargement de la page le vide) ;
- le numéro du dernier marqueur scanné, affiché 6 s.

Charte appliquée : bleu `#013afb`, triptyque `#00ff97` / `#ff5f3a` / `#ff1ef7`, polices Anton (titres), IBM Plex Sans (texte) et Space Mono (éléments tech), grille blueprint, pixels blancs à 50 %, underscore en fin de titre, balises `< … />`. Les polices sont embarquées dans l'export : l'écran n'a pas besoin d'Internet. Mise en page vérifiée en 1920×1080, en 1366×768 et sur mobile.

**Build de l'écran (`display/`, Next.js en export statique + TypeScript, charte graphique Epitech)** :

```bash
cd display
npm install
npm run android   # next build + copie de out/ vers app/src/main/assets/web/
```

`app/build.gradle.kts` surcharge `ignoreAssetsPattern` : par défaut AAPT ignore les dossiers commençant par `_`, donc le `_next/` de Next.js ne serait pas embarqué.

Puis rebuild/redéploie l'app Android normalement — la page est servie automatiquement.

**Dev local** (itérer sur l'UI sans rebuild Android à chaque fois) :

```bash
cd display
NEXT_PUBLIC_WS_HOST=<ip_buddy> npm run dev   # se connecte au StateServer du robot en direct
```

**Utilisation le jour du salon** : ouvrir un navigateur sur l'écran et naviguer vers `http://<ip_buddy>:8080/`. Reconnexion automatique si l'app ou le robot redémarre.

## Jeux à marqueurs

Deux jeux, lancés en montrant une carte à Buddy. Les cartes sont dans `cards/cartes-buddy.pdf` (A4, charte Epitech), à imprimer et si possible à plastifier. On les régénère avec `python3 cards/generate_cards.py` (OpenCV `cv2.aruco`, pymupdf, fontTools + brotli pour les polices).

| ID ArUco (`DICT_4X4_50`) | Carte |
|---|---|
| 20 | JOUER : Profil tech |
| 21 | JOUER : Quiz Vrai ou Faux |
| 0, 1, 2, 3 | A, B, C, D (réponses du Profil tech) |
| 10, 11 | VRAI, FAUX (réponses du Quiz) |

- **Profil tech** : 5 questions de personnalité (pas seulement tech), réponses avec A/B/C/D. Dans ce qu'il prononce, Buddy dit « Bé, Cé, Dé » : seules, les lettres C et D étaient lues comme des chiffres romains (100, 500). Le résultat est l'un de 4 profils (Cybersécurité, IA et Data, Dev et Création, Robotique et IoT), chacun relié aux formations Epitech correspondantes.
- **Quiz Vrai ou Faux** : 5 affirmations tirées au hasard parmi 39 (Epitech et culture tech), avec toujours au moins une vraie et une fausse, avec la bonne réponse et une explication après chaque carte. Le score final est comparé au record du jour, qui est gardé en mémoire et remis à zéro quand l'app redémarre.
- **Pendant une partie** : la conversation vocale est en pause, et l'écran affiche la question, les cartes possibles et le résultat (champ `game` du message WebSocket).
- **Fin de partie** : sans réponse au bout de 25 s, Buddy abandonne la partie et reprend la conversation.
- **Une carte levée ne compte qu'une fois** : il faut la retirer environ 1 s avant de pouvoir la rejouer. Sinon, une carte restée levée répondrait aussi à la question suivante.

Le contenu des jeux (questions, profils, affirmations du quiz) est dans `MarkerGames.kt`. Les infos Epitech qu'il contient reprennent celles, vérifiées, du prompt : n'y ajouter que des faits vérifiés sur epitech.eu.

## Duo avec Reachy Mini

Buddy fait équipe avec Reachy Mini, un petit robot de Pollen Robotics / Hugging Face. L'orchestrateur tourne sur le Mac, dans le repo voisin `Reachy-Mini` (`scripts/duo.py`, doc `docs/duo.md`) : Reachy imite Buddy, glisse des remarques après ses réponses, et les deux lancent des sketchs quand personne ne parle.

Côté Buddy :
- **Prompt** : section « TON ACOLYTE REACHY » dans `SystemPrompt.kt`, commune à tous les flavors. Un message qui commence par `Reachy :` vient de Reachy, pas d'un visiteur.
- **Routes HTTP** sur le port 8080 (`StateServer.kt`, en `POST` JSON avec `Content-Type: application/json`), exécutées par la boucle de conversation (`MainActivity.submitDuo` / `handleDuo`) :
  - `/api/duo/ask {"text", "hold_after_ms"?}` : Buddy répond à Reachy à voix haute et renvoie `{"response"}` ;
  - `/api/duo/say {"text"}` : Buddy dit ce texte tel quel ;
  - `/api/duo/note {"text"}` : ajoute à l'historique ce que Reachy a dit aux visiteurs ;
  - `/api/duo/cue {"text"}` : consigne de mise en scène (Buddy ouvre un sketch avec Reachy) ;
  - `/api/duo/hold {"ms"}` : Buddy n'écoute pas pendant que Reachy parle (30 s max, `-1` = battement de l'orchestrateur) ;
- **Passage de parole** : chacun ne parle que quand l'autre lui donne la parole. Buddy répond toujours aux visiteurs, même sur Reachy. Il donne la parole à Reachy avec la balise `[REACHY]` en tête de réponse : il diffuse alors `"handoff": "reachy"` sur le WebSocket, et Reachy répond. Ça n'arrive que si l'orchestrateur tourne (battement reçu depuis moins de 30 s). Reachy rend la parole à Buddy avec `[BUDDY]` ; sinon l'échange s'arrête.
- **Discussion libre** : « discute avec Reachy » lance une discussion sans limite de tours entre les deux robots (`"chat": "start"` sur le WebSocket). Elle s'arrête sur « stop » / « arrêtez » / « ça suffit », sur une question d'un visiteur (Buddy coupe et y répond), ou au bout de 5 min (`DUO_CHAT_MAX_MS`). Pendant la discussion, Buddy écoute même quand Reachy parle et ignore ce qui ressemble à ses répliques (`soundsLikeReachy`). Le nom de Reachy mal transcrit (« Clichy », « Ritchie »…) est corrigé (`fixNames`).
- **Validation** : quand Buddy a posé une question ou une devinette à Reachy, il réagit à sa réponse (champ `validate` de `/api/duo/ask`).
- **Relation** : `/api/duo/relation {"note", "complicite", "estime", "confiance"}` (envoyé par `duo.py`). La note (souvenirs communs, ton de la relation) est ajoutée au prompt de Buddy tant que le duo tourne ; les scores sont diffusés dans le champ `"relation"` et l'écran affiche la jauge « Complicité Buddy × Reachy ».
- **Serveur d'écran sans délai de lecture** (`StateServer.start(0)`) : par défaut NanoHTTPD coupait toutes les ~7 s les connexions WebSocket qui n'envoient rien (l'écran, `duo.py`), et les messages diffusés pendant la coupure étaient perdus.
- **Écran en mode duo** : l'écran garde sa mise en page habituelle. Quand Reachy parle, le titre passe à « Reachy_ » en orange ; ses répliques et celles auxquelles Buddy répond portent l'étiquette « Reachy », dans l'historique aussi. Champs WebSocket : `"speaker": "reachy"` (c'est Reachy qui parle), `"heardFrom": "reachy"` (Buddy répond à Reachy), `"chat"` (discussion en cours : le bandeau du bas indique comment l'arrêter).
- **Chien de garde de la conversation** : si la boucle d'écoute ne bouge plus pendant 2 min, l'endroit où elle bloque est loggé et l'app se fait relancer. Chaque appel Groq est plafonné à 30 s.
- **Groq** : modèles essayés dans l'ordre `qwen/qwen3.8-27b`, `openai/gpt-oss-120b`, `openai/gpt-oss-20b`. Un modèle passe au suivant s'il est saturé (429) ou si sa réponse est tronquée (`finish_reason: length` : le raisonnement de gpt-oss compte dans `max_tokens`, d'où 1500 tokens pour eux).
- **Réponses courtes** : 1 ou 2 phrases d'après le prompt, et `shorten()` coupe après 2 phrases.

## Écoute : surveillance et réparation

Après une longue période sans parole, Buddy pouvait ne plus rien entendre, sans laisser aucune trace dans les logs. Désormais (`MainActivity.listenOnce` / `trackListening`) :
- une écoute sans réponse au bout de 15 s est arrêtée, pour ne pas laisser la tâche de reconnaissance ouverte sur le micro ;
- un échec immédiat de la reconnaissance (moins de 1,5 s, par exemple « Focus not owned ») est loggé ; un silence normal ne compte pas ;
- au bout de 5 échecs immédiats d'affilée, la reconnaissance vocale est réinitialisée ; au bout de 15, l'app se fait relancer par le Companion, comme `./buddy restart`, ce qui rend le focus (au plus une fois toutes les 3 min) ;
- un bilan est loggé toutes les 5 min : `adb logcat | grep "Écoute"`. Le log brut des capteurs passe de toutes les 2 s à toutes les 30 s : il écrasait le reste du logcat.

## Limitations connues

Le scan de marqueurs a d'abord été tenté en QR code générique (`getListOfQRCodes`) puis en dictionnaire ArUco `DICT_6X6_250` — les deux ont échoué en test réel. Le diagnostic final (2026-07-13/14) a identifié plusieurs causes cumulées, toutes corrigées :
- Les marqueurs imprimés pour le salon sont en `DICT_4X4_50`, pas `6X6_250` (identifié par scan multi-dictionnaires en parallèle).
- Permission `com.bfr.buddy.resource.VISION` manquante dans le Manifest.
- Le tracker de personnes natif de BuddyCore (`_VISION Person tracker`) tournait en concurrence sur la caméra — coupé via `BuddySDK.Vision.stopTracking()`.
- **BuddyCore peut se retrouver dans un état bloqué** (planner Companion coincé sur `id_infiniteWait`, plus aucun `onSDKReady`) après beaucoup de cycles rapides install/force-stop/relaunch pendant le dev — **un reboot du robot** (`adb reboot`) résout ça systématiquement. Réflexe à avoir si l'app se comporte anormalement sans raison apparente.

La tâche Companion native `realign` existe bien (confirmé par test réel, basée sur de la détection AprilTag interne — `BuddySDK.Companion.createTask("realign", TaskParameters(mapOf("markerId" to "0")))`), mais fait physiquement tourner le robot pour s'aligner et ne renvoie pas l'ID détecté de façon exploitable — non utilisée ici.

## Documentation du code

Le code est commenté au format KDoc. Pour générer la doc HTML avec [Dokka](https://github.com/Kotlin/dokka) (v2) :

```bash
./gradlew dokkaGenerateHtml   # sortie dans app/build/dokka/html/index.html
```
