package com.example.buddyug

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.bfr.buddy.speech.shared.ISTTCallback
import com.bfr.buddy.speech.shared.ITTSCallback
import com.bfr.buddy.speech.shared.STTResultsData
import com.bfr.buddy.ui.shared.FacialExpression
import com.bfr.buddy.ui.shared.LabialExpression
import com.bfr.buddy.vision.shared.IVisionRsp
import com.bfr.buddy.vision.shared.enums.ArucoDictionary
import com.bfr.buddysdk.BuddyActivity
import com.bfr.buddysdk.BuddySDK
import com.bfr.buddysdk.services.speech.STTTask
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Activité principale de l'application Buddy (salon, JPO…).
 * Le contenu propre à chaque événement est dans EventConfig (app/src/<flavor>/).
 *
 * Buddy reste immobile : boucle de questions/réponses vocales
 * (STT → Groq → TTS).
 *
 * Hérite de BuddyActivity (jamais AppCompatActivity) pour recevoir le
 * cycle de vie du SDK. Tout appel à BuddySDK doit se faire dans
 * onSDKReady(), jamais dans onCreate() — le SDK n'est pas encore prêt.
 */
class MainActivity : BuddyActivity() {

    private val httpClient = OkHttpClient()
    private val conversationHistory = JSONArray()
    private val isListening = AtomicBoolean(false)
    private val isSpeaking = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isPaused = false
    @Volatile private var currentSttTask: STTTask? = null
    @Volatile private var sdkInitialized = false

    private var arucoScanningActive = false
    private var lastArucoId: Int? = null
    private var lastArucoAnnouncedAt = 0L
    private val pendingArucoId = AtomicReference<Int?>(null)

    // Jeux à marqueurs (contenu : MarkerGames.kt)
    @Volatile private var gameActive = false
    private val gameAnswers = LinkedBlockingQueue<Int>()
    private var bestQuizScore = 0

    private var stateServer: StateServer? = null
    private var wanderer: Wanderer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashHandler(applicationContext)
        setContentView(R.layout.activity_main)
        // BuddyOS recrée souvent l'activité ; l'ancienne n'est détruite qu'APRÈS la
        // création de la nouvelle. Seule l'activité courante pilote la caméra, le
        // serveur d'écran et la balade (partagés entre instances, voir companion).
        current = this
    }

    /**
     * Change l'expression du visage depuis n'importe quel fil. Protégé : quand BuddyOS
     * déconnecte le SDK (recréation de l'activité), setMood peut lever une exception sur
     * le fil principal, ce qui tuait toute l'app.
     */
    private fun setMoodSafe(mood: FacialExpression) {
        mainHandler.post {
            try { BuddySDK.UI.setMood(mood, 0.5, null) } catch (e: Exception) { Log.w(TAG, "setMood($mood) ignoré : ${e.message}") }
        }
    }

    override fun onResume() {
        super.onResume()
        isPaused = false
        wanderer?.resume()
    }

    override fun onPause() {
        super.onPause()
        isPaused = true
        // Une autre app ou le Companion passe devant : Buddy ne roule pas sans nous,
        // mais il garde son mode et le reprend au retour (onResume).
        // Ancienne instance qui se met en pause après la création de la nouvelle : on ne touche à rien.
        if (current === this) wanderer?.pause()
    }

    override fun onDestroy() {
        arucoScanningActive = false
        if (current !== this) {
            // Ancienne instance détruite après la création de la nouvelle : surtout ne pas
            // couper la caméra ni le serveur d'écran qu'utilise la nouvelle (bug du
            // 2026-11-17 : « CAMERA NOT STARTED », port 8080 occupé, suivi aveugle).
            Log.i(TAG, "Ancienne activité détruite : caméra, écran et balade gardés pour la nouvelle")
            super.onDestroy()
            return
        }
        current = null
        sharedWanderer = null
        sharedServer = null
        wanderer?.stop()
        // Au lancement, le Companion détruit et recrée l'activité avant que le
        // SDK soit connecté : stopCamera() lève alors une NPE qui tue le process
        // et fait échouer la relance. On ne coupe la caméra que si le SDK est prêt.
        if (sdkInitialized) {
            try {
                BuddySDK.Vision.stopCamera(object : IVisionRsp.Stub() {
                    override fun onSuccess(p0: String?) {}
                    override fun onFailed(p0: String?) {}
                })
            } catch (e: Exception) {
                Log.w(TAG, "stopCamera à la fermeture a échoué", e)
            }
        }
        stateServer?.stop()
        super.onDestroy()
    }

    override fun onSDKReady() {
        BuddySDK.UI.setViewAsFace(findViewById(R.id.view_face))
        BuddySDK.UI.setMood(FacialExpression.NEUTRAL, 0.5, null)

        // onSDKReady peut être rappelé plusieurs fois sur la vie de l'activité
        // (reprise par Companion, reconnexion SDK...). Sans cette garde, on
        // relancerait à chaque fois une nouvelle boucle Q&A en parallèle des
        // précédentes (jamais arrêtées), plusieurs threads concurrents se
        // battant pour les mêmes ressources micro/haut-parleur.
        // Le hotword "Ok Buddy" (moteur Cerence/VoCon) déclenche une mission
        // Companion WAKE_UP (« Punctual_listen_and_Eye_contact ») qui prend la
        // main : Buddy bouge la tête et se réaligne avant de nous rendre la main.
        // Le Companion fait « Reset services » à chaque reprise de l'app, ce qui
        // peut recharger VoCon : on le décharge donc à CHAQUE onSDKReady.
        try {
            BuddySDK.Speech.unloadVoCon()
            Log.i(TAG, "VoCon (hotword « Ok Buddy ») déchargé")
        } catch (e: Exception) {
            Log.w(TAG, "unloadVoCon a échoué", e)
        }

        wanderer?.onSdkReady()

        if (sdkInitialized) {
            Log.i(TAG, "onSDKReady rappelé, initialisation déjà faite — ignoré")
            return
        }
        sdkInitialized = true

        // Écran de diffusion : http://<ip_buddy>:8080/
        // (repris de l'instance précédente si BuddyOS a recréé l'activité)
        stateServer = sharedServer ?: try {
            StateServer(applicationContext, STATE_SERVER_PORT).also {
                it.start()
                sharedServer = it
                Log.i(TAG, "StateServer démarré sur le port $STATE_SERVER_PORT")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Échec démarrage StateServer", e)
            null
        }

        // Mode balade (flavor balade) : déplacement, discussion, « suis-moi ».
        // Pas de scan ArUco en balade : la caméra sert à repérer les personnes.
        if (EventConfig.WANDER) {
            wanderer = sharedWanderer?.also {
                Log.i(TAG, "Balade reprise de l'activité précédente (mode ${it.mode})")
                it.onSdkReady()
                it.resume()
            } ?: Wanderer { mode ->
                val mood = if (mode == Wanderer.Mode.SUIVI) FacialExpression.HAPPY else FacialExpression.NEUTRAL
                setMoodSafe(mood)
            }.also { it.start(); sharedWanderer = it }
        } else {
            startArucoScanner()
        }
        Thread { startConversationLoop() }.start()
    }

    private fun broadcastState(
        state: String, heard: String? = null, response: String? = null,
        marker: Int? = null, game: JSONObject? = null, handoff: String? = null, turn: String? = null,
    ) {
        val server = stateServer ?: return
        server.broadcast(JSONObject().apply {
            put("state", state)
            if (turn != null) put("turn", turn)
            // "reachy" : Buddy passe la parole à Reachy (lu par l'orchestrateur duo, ignoré par l'écran)
            if (handoff != null) put("handoff", handoff)
            put("heard", heard ?: JSONObject.NULL)
            put("response", response ?: JSONObject.NULL)
            put("marker", marker ?: JSONObject.NULL)
            put("game", game ?: JSONObject.NULL)
            put("timestamp", System.currentTimeMillis())
            put("event", EventConfig.SCREEN_LABEL)
        })
    }

    // --- Scan de marqueurs ArUco (BuddySDK.Vision) ---

    private fun startArucoScanner() {
        BuddySDK.Vision.startCamera(object : IVisionRsp.Stub() {
            override fun onSuccess(p0: String?) {
                Log.i(TAG, "startCamera onSuccess ($p0) — lancement du polling ArUco")

                // BuddyCore lance de lui-même un tracking de personne
                // (ViTTracker, événements onFace) qui monopolise le pipeline
                // CV du service Vision — absent vendredi quand la détection
                // marchait, présent aujourd'hui où elle ne trouve plus rien.
                // On le coupe explicitement avant de scanner.
                try {
                    BuddySDK.Vision.stopTracking()
                    Log.i(TAG, "stopTracking OK")
                } catch (e: Exception) {
                    Log.e(TAG, "stopTracking a échoué", e)
                }

                arucoScanningActive = true
                Thread { arucoPollingLoop() }.start()
            }

            override fun onFailed(p0: String?) {
                Log.e(TAG, "startCamera onFailed: $p0")
            }
        })
    }

    /**
     * DICT_4X4_50 : dictionnaire des marqueurs imprimés pour le salon,
     * identifié empiriquement (scan multi-dictionnaires du 2026-07-13 :
     * les marqueurs 5 et 6 imprimés décodent en 4x4_50 ; le marqueur collé
     * au mur du fond ne décode qu'en ARUCO_ORIGINAL et disparaît donc du
     * paysage en verrouillant sur 4x4_50).
     *
     * On exige que le même ID soit vu ARUCO_CONFIRM_STREAK fois de suite
     * avant de l'accepter : les fausses lectures (ex: "17") n'apparaissent
     * que sur des frames floues pendant que le marqueur bouge, jamais
     * plusieurs polls consécutifs.
     */
    private fun arucoPollingLoop() {
        var candidateId: Int? = null
        var candidateStreak = 0
        // Carte actuellement tenue devant Buddy : elle ne compte qu'une fois,
        // il faut la retirer (ARUCO_RELEASE_POLLS polls sans elle) pour la rejouer.
        // Sinon, au jeu, la carte encore levée répondrait aussi à la question suivante.
        var heldId: Int? = null
        var missingPolls = 0

        while (arucoScanningActive) {
            try {
                val seenId = BuddySDK.Vision.getListOfArucos(ArucoDictionary.DICT_4X4_50).firstOrNull()?.id
                if (seenId != null && seenId == candidateId) {
                    candidateStreak++
                } else {
                    candidateId = seenId
                    candidateStreak = if (seenId != null) 1 else 0
                }
                if (seenId == null) {
                    if (++missingPolls >= ARUCO_RELEASE_POLLS) heldId = null
                } else {
                    missingPolls = 0
                }
                if (seenId != null && candidateStreak >= ARUCO_CONFIRM_STREAK && seenId != heldId) {
                    heldId = seenId
                    onArucoDetected(seenId)
                }
            } catch (e: Exception) {
                // Filet de sécurité : une contention de ressource caméra (ex:
                // une autre appli Buddy) ne doit jamais tuer tout le process.
                Log.e(TAG, "getListOfArucos a échoué", e)
            }
            Thread.sleep(ARUCO_POLL_INTERVAL_MS)
        }
    }

    /**
     * Met le marqueur en attente puis interrompt immédiatement l'écoute ou la
     * parole en cours (au lieu d'attendre jusqu'à 15s la fin du cycle Q&A) —
     * la boucle de conversation délivre l'annonce dès qu'elle se libère.
     * Les appels stop() sont inconditionnels (no-op s'il n'y a rien à
     * interrompre) pour éviter une race avec les flags isSpeaking/isListening.
     */
    private fun onArucoDetected(id: Int) {
        // En partie : seules les cartes réponse comptent, transmises au jeu.
        // On coupe la parole pour qu'on puisse répondre sans attendre la fin de la question.
        if (gameActive) {
            if (id in Cards.ANSWERS) {
                gameAnswers.offer(id)
                BuddySDK.Speech.stopSpeaking()
            }
            return
        }
        val now = System.currentTimeMillis()
        if (id == lastArucoId && now - lastArucoAnnouncedAt < ARUCO_COOLDOWN_MS) return

        lastArucoId = id
        lastArucoAnnouncedAt = now
        Log.i(TAG, "Marqueur $id confirmé, mise en attente + interruption")
        pendingArucoId.set(id)
        // Les cartes JOUER lancent une partie : pas de badge « marqueur » à l'écran.
        if (id != Cards.PLAY_PROFILE && id != Cards.PLAY_QUIZ) broadcastState("marker", marker = id)

        BuddySDK.Speech.stopSpeaking()
        currentSttTask?.stop()
    }

    // --- Parole ---

    private fun speak(text: String, onDone: () -> Unit) {
        isSpeaking.set(true)
        setMoodSafe(FacialExpression.HAPPY)
        BuddySDK.Speech.startSpeaking(forSpeech(text), LabialExpression.SPEAK_NEUTRAL, object : ITTSCallback.Stub() {
            override fun onSuccess(p0: String?) {
                setMoodSafe(FacialExpression.NEUTRAL)
                isSpeaking.set(false)
                onDone()
            }

            override fun onError(p0: String?) {
                setMoodSafe(FacialExpression.NEUTRAL)
                isSpeaking.set(false)
                onDone()
            }

            override fun onPause() {}
            override fun onResume() {}
        })
    }

    private fun speakSync(text: String) {
        var done = false
        speak(text) { done = true }
        val timeout = System.currentTimeMillis() + (text.length * 120L) + 4000L
        while (!done && System.currentTimeMillis() < timeout) Thread.sleep(50)
        Thread.sleep(300)
    }

    // --- Boucle de questions/réponses ---

    private fun startConversationLoop() {
        Thread.sleep(500)
        try {
            BuddySDK.Speech.createGoogleSTTTask(Locale.FRENCH).initialize()
        } catch (e: Exception) {
            // Warmup best-effort : si ça échoue (ex: focus micro pas encore
            // possédé par l'app), le premier vrai appel STT sera juste plus lent.
        }
        val greeting = EventConfig.GREETING
        broadcastState("speaking", response = greeting)
        speakSync(greeting)

        while (true) {
            // L'activité a été remplacée par une nouvelle : sa propre boucle a pris le relais
            // (sinon deux boucles se disputaient le micro et répondaient en double).
            if (current !== this) {
                Log.i(TAG, "Boucle de conversation de l'ancienne activité arrêtée")
                return
            }
            try {
                if (isPaused) {
                    // App en arrière-plan : personne n'écoute. BuddyOS nous met en pause quelques
                    // secondes pour ses missions (« Ok Buddy », animations) puis nous rend la main ;
                    // mais il arrive qu'il ne la rende jamais (Launcher au premier plan, Buddy sourd).
                    // En balade, Buddy doit toujours pouvoir répondre : au-delà de 20 s, il se fait
                    // relancer par le Companion (au plus une fois par minute).
                    val now = System.currentTimeMillis()
                    if (pausedSince == 0L) pausedSince = now
                    if (EventConfig.WANDER && now - pausedSince > BACKGROUND_RELAUNCH_MS &&
                        now - lastBackgroundRelaunchAt > BACKGROUND_RELAUNCH_GAP_MS) {
                        lastBackgroundRelaunchAt = now
                        selfRelaunch("app en arrière-plan depuis ${(now - pausedSince) / 1000} s")
                    }
                    Thread.sleep(500)
                    continue
                }
                pausedSince = 0L
                // Duo avec Reachy Mini : requêtes de l'orchestrateur (StateServer /api/duo/*).
                duoQueue.poll()?.let { req ->
                    handleDuo(req)
                    continue
                }
                // Reachy parle : on n'écoute pas, sinon Buddy lui répondrait comme à un visiteur.
                if (System.currentTimeMillis() < duoHoldUntil) {
                    Thread.sleep(150)
                    continue
                }
                when (pendingArucoId.getAndSet(null)) {
                    Cards.PLAY_PROFILE -> { runProfileGame(); continue }
                    Cards.PLAY_QUIZ -> { runQuizGame(); continue }
                    else -> {}
                }
                pendingArucoId.getAndSet(null)?.let { id ->
                    Log.i(TAG, "Annonce du marqueur $id (délivrée depuis la boucle Q&A)")
                    // Annonce vocale volontairement vide : l'écran affiche le marqueur.
                    val text = ""
                    broadcastState("speaking", response = text, marker = id)
                    if (text.isNotBlank()) speakSync(text)
                }
                broadcastState("listening")
                setMoodSafe(FacialExpression.LISTENING)
                val heard = listenOnce()?.let(::fixNames)
                if (heard.isNullOrBlank()) {
                    Thread.sleep(200)
                    continue
                }
                Log.i(TAG, "Entendu : « $heard »")
                // Balade : commandes vocales (suis-moi, stop, balade), sinon Buddy
                // s'arrête et se tourne vers la personne avant de répondre.
                wanderer?.let { w ->
                    val cmd = w.command(heard)
                    if (cmd != null) {
                        val reply = w.handle(cmd)
                        broadcastState("speaking", heard = heard, response = reply)
                        speakSync(reply)
                        continue
                    }
                    w.onHeard()
                }
                // C'est toujours Buddy qui répond au visiteur, même s'il parle de Reachy ou à Reachy :
                // Reachy ne parle que si Buddy lui passe la parole (balise [REACHY] ci-dessous).
                broadcastState("thinking", heard = heard)
                setMoodSafe(FacialExpression.THINKING)
                var response = askGroq(heard)
                // Buddy peut appeler Reachy : balise [REACHY] en tête de réponse.
                val (callReachy, withoutTag) = extractReachyTag(response)
                response = withoutTag
                if (callReachy && duoAlive()) {
                    wanderer?.let { w -> response = w.extractTag(response).second }
                    handOffToReachy(heard, shorten(response))
                    wanderer?.onSpoke()
                    continue
                }
                // Balade : l'IA peut demander un mouvement avec une balise ([TOUR], [DANSE]…).
                wanderer?.let { w ->
                    val (action, text) = w.extractTag(response)
                    if (action != null) {
                        Log.i(TAG, "Action demandée par l'IA : $action")
                        w.handleFromAi(action)
                    }
                    response = text
                }
                response = shorten(response)
                if (response.isNotBlank()) {
                    broadcastState("speaking", heard = heard, response = response)
                    speakSync(response)
                }
                wanderer?.onSpoke()
            } catch (e: Exception) {
                // Filet de sécurité : une exception SDK isolée (ex: "Focus not
                // owned" si une autre appli Buddy rafle une ressource au même
                // moment) ne doit jamais tuer tout le process — on l'ignore et
                // la boucle continue au tour suivant.
                Log.e(TAG, "Erreur dans la boucle de conversation", e)
                Thread.sleep(300)
            }
        }
    }

    // --- Duo avec Reachy Mini ---

    /** Exécuté par la boucle de conversation (seule propriétaire du micro et de la voix). */
    private fun handleDuo(req: DuoRequest) {
        try {
            when (req.kind) {
                "say" -> {
                    broadcastState("speaking", response = req.text)
                    speakSync(req.text)
                    req.result.put("response", req.text)
                }
                "ask", "cue" -> {
                    // ask : Reachy parle à Buddy. cue : consigne de l'orchestrateur (Buddy lance un échange).
                    val heard = if (req.kind == "ask") "Reachy : ${req.text}" else "(Consigne : ${req.text})"
                    Log.i(TAG, "Duo : $heard")
                    broadcastState("thinking", heard = if (req.kind == "ask") heard else null)
                    setMoodSafe(FacialExpression.THINKING)
                    var response = ""
                    // [REACHY] = Buddy rend la parole à Reachy (il lui pose une question) ; sans balise,
                    // la réplique de Buddy clôt l'échange et Reachy se tait.
                    // Le LLM répond parfois juste « [REACHY] » ou « Reachy, à toi ! » : rien à dire,
                    // on relance alors une fois avec une consigne explicite.
                    for (attempt in 0..1) {
                        val prompt = if (attempt == 0) heard
                            else "(Consigne : réponds vraiment à ce que Reachy vient de dire, en une phrase courte et drôle. Mets [REACHY] au début seulement si tu lui poses une question.)"
                        val (callReachy, withoutTag) = extractReachyTag(askGroq(prompt))
                        response = withoutTag
                        wanderer?.let { w ->
                            val (action, text) = w.extractTag(response)
                            if (action != null) w.handleFromAi(action)
                            response = text
                        }
                        response = shorten(response)
                        val emptyPass = callReachy && req.kind == "ask" && response.split(Regex("\\s+")).size < 5
                        if (response.isNotBlank() && (!emptyPass || attempt == 1)) {
                            if (callReachy) req.result.put("handoff", "reachy")
                            break
                        }
                        Log.w(TAG, "Réponse duo vide ou simple renvoi à Reachy, nouvel essai")
                    }
                    req.result.put("response", response)
                    // Mode rapide : l'orchestrateur reçoit la réplique tout de suite et prépare celle
                    // de Reachy pendant que Buddy parle ; Buddy attend que Reachy ait fini (speakAt).
                    if (req.async) req.done.countDown()
                    val wait = req.speakAt - System.currentTimeMillis()
                    if (wait > 0) Thread.sleep(wait.coerceAtMost(DUO_MAX_HOLD_MS))
                    if (response.isNotBlank()) {
                        broadcastState("speaking", heard = if (req.kind == "ask") heard else null, response = response)
                        speakSync(response)
                    }
                    // Signal de fin de réplique (champ "turn") : Reachy peut enchaîner aussitôt.
                    broadcastState("listening", turn = "buddy_done")
                }
                "note" -> conversationHistory.put(JSONObject().apply {
                    put("role", "user")
                    put("content", "(Reachy a dit aux visiteurs : « ${req.text} »)")
                })
            }
            // Laisse à Reachy le temps de répondre sans que Buddy l'écoute.
            if (req.holdAfterMs > 0) duoHoldUntil = System.currentTimeMillis() + req.holdAfterMs
        } catch (e: Exception) {
            Log.e(TAG, "Requête duo ${req.kind} échouée", e)
            req.result.put("error", e.toString())
        } finally {
            req.done.countDown()
        }
    }

    /**
     * Buddy passe la parole à Reachy : il dit éventuellement une courte phrase d'appel,
     * puis signale le passage (champ "handoff") à l'orchestrateur, qui fait répondre Reachy.
     * Buddy n'écoute plus en attendant (l'orchestrateur ajuste ou lève ce délai via /api/duo/hold).
     */
    private fun handOffToReachy(heard: String, line: String) {
        Log.i(TAG, "Passage de parole à Reachy : « $heard »")
        if (line.isNotBlank()) {
            broadcastState("speaking", heard = heard, response = line)
            speakSync(line)
        }
        duoHoldUntil = System.currentTimeMillis() + HANDOFF_HOLD_MS
        broadcastState("listening", heard = heard, response = line.ifBlank { null }, handoff = "reachy")
    }

    private fun stopListening() {
        try { currentSttTask?.stop() } catch (e: Exception) { /* déjà arrêtée */ }
    }

    // --- Jeux à marqueurs (contenu : MarkerGames.kt) ---

    /** État du jeu envoyé à l'écran (champ "game" du message WebSocket). */
    private fun gameJson(
        type: String, phase: String, step: Int, total: Int, question: String,
        options: List<Pair<String, String>>, answer: String? = null, correct: Boolean? = null,
        score: Int? = null, best: Int? = null, resultTitle: String? = null, resultText: String? = null,
    ) = JSONObject().apply {
        put("type", type)
        put("phase", phase)
        put("step", step)
        put("total", total)
        put("question", question)
        put("options", JSONArray().apply {
            options.forEach { (card, label) -> put(JSONObject().put("card", card).put("label", label)) }
        })
        put("answer", answer ?: JSONObject.NULL)
        put("correct", correct ?: JSONObject.NULL)
        put("score", score ?: JSONObject.NULL)
        put("best", best ?: JSONObject.NULL)
        put("resultTitle", resultTitle ?: JSONObject.NULL)
        put("resultText", resultText ?: JSONObject.NULL)
    }

    /** Attend une carte parmi [valid] ; null si personne ne répond à temps. */
    private fun waitAnswer(valid: Set<Int>): Int? {
        broadcastStateKeepGame("playing")
        setMoodSafe(FacialExpression.LISTENING)
        val deadline = System.currentTimeMillis() + GAME_ANSWER_TIMEOUT_MS
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return null
            val id = gameAnswers.poll(left, TimeUnit.MILLISECONDS) ?: return null
            if (id in valid) return id
        }
    }

    private var lastGame: JSONObject? = null

    private fun showGame(state: String, game: JSONObject, speech: String? = null) {
        lastGame = game
        broadcastState(state, response = speech, game = game)
    }

    private fun broadcastStateKeepGame(state: String) = broadcastState(state, game = lastGame)

    /** Encadre une partie : coupe la conversation, et nettoie quoi qu'il arrive. */
    private fun playGame(name: String, body: () -> Unit) {
        Log.i(TAG, "Début du jeu $name")
        gameAnswers.clear()
        gameActive = true
        try {
            body()
            Thread.sleep(GAME_RESULT_HOLD_MS) // laisse le résultat à l'écran
        } finally {
            gameActive = false
            gameAnswers.clear()
            lastGame = null
            Log.i(TAG, "Fin du jeu $name")
        }
    }

    private fun timeoutBye() {
        val text = EventConfig.GAME_TIMEOUT
        broadcastState("speaking", response = text)
        speakSync(text)
    }

    private fun runProfileGame() = playGame("profil") {
        val total = PROFILE_QUESTIONS.size
        val intro = "C'est parti pour le Profil tech ! $total questions : réponds en me montrant la carte A, B, C ou D."
        broadcastState("speaking", response = intro)
        speakSync("C'est parti pour le Profil tech ! $total questions : réponds en me montrant la carte A, Bé, Cé ou Dé.")
        val picked = mutableListOf<Profile>()
        for ((i, q) in PROFILE_QUESTIONS.withIndex()) {
            val options = q.options.mapIndexed { j, (label, _) -> "ABCD"[j].toString() to label }
            val game = gameJson("profile", "question", i + 1, total, q.text, options)
            val spoken = "Question ${i + 1}. ${q.text} " +
                options.mapIndexed { j, (_, label) -> "Carte ${Cards.SPOKEN_LETTERS[j]} : $label." }.joinToString(" ")
            showGame("speaking", game, spoken)
            speakSync(spoken)
            val card = waitAnswer(Cards.LETTERS.toSet()) ?: return@playGame timeoutBye()
            picked += q.options[Cards.LETTERS.indexOf(card)].second
            showGame("speaking", gameJson("profile", "feedback", i + 1, total, q.text, options, answer = Cards.letter(card)))
            speakSync(listOf("Noté !", "Bien reçu !", "OK !", "Intéressant…")[i % 4])
        }
        val p = profileResult(picked)
        val text = "Ton profil : ${p.title} ! ${p.text}"
        showGame("speaking", gameJson("profile", "result", total, total, "", emptyList(),
            resultTitle = p.title, resultText = p.text), text)
        speakSync(text)
    }

    private fun runQuizGame() = playGame("quiz") {
        val items = pickQuiz()
        val total = items.size
        val options = listOf("VRAI" to "Vrai", "FAUX" to "Faux")
        val intro = "C'est parti pour le quiz ! $total affirmations : montre-moi la carte Vrai ou la carte Faux."
        broadcastState("speaking", response = intro)
        speakSync(intro)
        var score = 0
        for ((i, item) in items.withIndex()) {
            val spoken = "Affirmation ${i + 1}. ${item.statement} Vrai ou faux ?"
            showGame("speaking", gameJson("quiz", "question", i + 1, total, item.statement, options, score = score, best = bestQuizScore), spoken)
            speakSync(spoken)
            val card = waitAnswer(setOf(Cards.VRAI, Cards.FAUX)) ?: return@playGame timeoutBye()
            val correct = (card == Cards.VRAI) == item.answer
            if (correct) score++
            val verdict = (if (correct) "Bonne réponse ! " else "Raté ! ") + (if (item.answer) "C'est vrai. " else "C'est faux. ") + item.explanation
            showGame("speaking", gameJson("quiz", "feedback", i + 1, total, item.statement, options,
                answer = if (card == Cards.VRAI) "VRAI" else "FAUX", correct = correct, score = score, best = bestQuizScore), verdict)
            speakSync(verdict)
        }
        val record = score > bestQuizScore
        if (record) bestQuizScore = score
        val text = "Score final : $score sur $total ! " + when {
            record -> "Nouveau meilleur score du jour !"
            score == total -> "Sans faute, bravo !"
            score >= total / 2 + 1 -> "Bien joué !"
            else -> EventConfig.QUIZ_LOW_SCORE
        }
        showGame("speaking", gameJson("quiz", "result", total, total, "", emptyList(),
            score = score, best = bestQuizScore, resultTitle = "$score / $total", resultText = text), text)
        speakSync(text)
    }

    private fun listenOnce(): String? {
        if (!isListening.compareAndSet(false, true)) return null
        var result: String? = null
        var error: String? = null
        var done = false
        val startedAt = System.currentTimeMillis()
        var sttTask: STTTask? = null
        try {
            sttTask = readySttTask()
            currentSttTask = sttTask
            sttTask.start(false, object : ISTTCallback.Stub() {
                override fun onSuccess(results: STTResultsData?) {
                    result = results?.getResults()?.firstOrNull()?.utterance
                    done = true
                }

                override fun onError(e: String?) {
                    error = e
                    done = true
                }
            })
            val timeout = startedAt + 15000
            var runningChecked = false
            while (!done && System.currentTimeMillis() < timeout) {
                Thread.sleep(100)
                // 1,5 s après le départ, la tâche doit tourner. Sinon BuddyOS a ignoré la requête
                // (« Google Api not ready ») : inutile d'attendre 15 s, c'est un vrai échec.
                if (!runningChecked && System.currentTimeMillis() - startedAt > LISTEN_FAST_FAIL_MS) {
                    runningChecked = true
                    if (!done && !(try { sttTask.isRunning } catch (e: Exception) { true })) {
                        error = IGNORED_ERROR
                        done = true
                    }
                }
            }
            // Sans réponse au bout de 15 s, on arrête la tâche : sinon elle reste ouverte sur le
            // micro et les suivantes finissent par échouer (Buddy n'entend plus rien).
            if (!done) {
                error = NO_REPLY_ERROR // requête sans doute ignorée par BuddyOS
                try { sttTask.stop() } catch (e: Exception) { /* déjà arrêtée */ }
            }
        } catch (e: Exception) {
            error = e.message ?: e.toString() // ex. « Focus not owned » : l'app a perdu la main
            Thread.sleep(300)
        } finally {
            currentSttTask = null
            isListening.set(false)
            // La tâche de la prochaine écoute se connecte pendant que Buddy réfléchit et répond.
            try { prepareNextSttTask() } catch (e: Exception) { /* réessayé à la prochaine écoute */ }
        }
        trackListening(result, error, System.currentTimeMillis() - startedAt)
        return result
    }

    /** Prochaine tâche de reconnaissance, préparée d'avance (une par écoute), et quand. */
    @Volatile private var reusableSttTask: STTTask? = null
    @Volatile private var reusableSttTaskAt = 0L

    /**
     * Tâche de reconnaissance Google prête à écouter. Avant, on créait la tâche et on la démarrait
     * aussitôt ; or sa connexion à Google met ~0,3 s à s'établir (plus sur un WiFi lent comme
     * BorneHub), et BuddyOS ignore la requête en attendant (« Google Api not ready. Ignoring the
     * request »), sans même renvoyer d'erreur : Buddy n'entendait plus RIEN (constaté le
     * 2026-11-28 : 0 phrase en 20 min). Réutiliser la même tâche ne marche pas non plus (la 2e
     * écoute ne répond jamais). Donc : une tâche neuve par écoute, préparée dès la fin de la
     * précédente (prepareNextSttTask), et utilisée au plus tôt STT_WARMUP_MS après sa création.
     */
    private fun readySttTask(): STTTask {
        val task = reusableSttTask ?: run { prepareNextSttTask(); reusableSttTask!! }
        reusableSttTask = null
        val wait = reusableSttTaskAt + STT_WARMUP_MS - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        return task
    }

    private fun prepareNextSttTask() {
        try {
            val task = BuddySDK.Speech.createGoogleSTTTask(Locale.FRENCH)
            try { task.initialize() } catch (e: Exception) { Log.w(TAG, "Initialisation STT : ${e.message}") }
            reusableSttTask = task
            reusableSttTaskAt = System.currentTimeMillis()
        } catch (e: Exception) {
            reusableSttTask = null
            throw e
        }
    }

    // --- Surveillance de l'écoute ---
    //
    // Après une longue période sans parole, Buddy pouvait ne plus rien entendre : la reconnaissance
    // vocale échouait en boucle, sans aucune trace. Un silence normal se termine en erreur au bout de
    // plusieurs secondes ; un échec immédiat (< 1,5 s), répété, veut dire que l'écoute est cassée.
    // On répare par paliers : réinitialisation du moteur de reconnaissance, puis relance de l'app
    // par le Companion (comme `./buddy restart`, qui rend le focus).

    private var listenFastFails = 0
    private var listenCycles = 0
    private var listenHeard = 0
    private var lastListenReportAt = System.currentTimeMillis()
    private var lastSelfRelaunchAt = 0L

    private fun trackListening(result: String?, error: String?, durationMs: Long) {
        listenCycles++
        when {
            !result.isNullOrBlank() -> { listenHeard++; listenFastFails = 0 }
            // Échec immédiat, ou requête ignorée par BuddyOS (tâche jamais démarrée) : l'écoute est
            // cassée. Un silence normal se termine par une erreur au bout de quelques secondes, ou
            // par NO_REPLY_ERROR au bout de 15 s : ce n'est pas un échec.
            error != null && (durationMs < LISTEN_FAST_FAIL_MS || error == IGNORED_ERROR) -> {
                listenFastFails++
                Log.w(TAG, "Écoute : échec n°$listenFastFails ($error)")
            }
            else -> listenFastFails = 0 // silence normal
        }
        val now = System.currentTimeMillis()
        if (now - lastListenReportAt > LISTEN_REPORT_MS) {
            Log.i(TAG, "Écoute : $listenCycles cycles, $listenHeard phrases entendues, $listenFastFails échecs immédiats d'affilée")
            lastListenReportAt = now; listenCycles = 0; listenHeard = 0
        }
        when (listenFastFails) {
            LISTEN_REINIT_AFTER -> {
                Log.w(TAG, "Écoute cassée : réinitialisation de la reconnaissance vocale")
                try { BuddySDK.Speech.unloadVoCon() } catch (e: Exception) { /* pas chargé */ }
                // La prochaine écoute recrée une tâche neuve, avec son temps de connexion.
                reusableSttTask?.let { try { it.stop() } catch (e: Exception) {} }
                reusableSttTask = null
            }
            LISTEN_RELAUNCH_AFTER -> if (now - lastSelfRelaunchAt > SELF_RELAUNCH_MIN_MS) {
                lastSelfRelaunchAt = now
                listenFastFails = 0
                selfRelaunch("écoute toujours cassée")
            }
        }
    }

    private var pausedSince = 0L
    private var lastBackgroundRelaunchAt = 0L

    /** Se fait relancer par le Companion BuddyOS (même chemin que `./buddy restart` : rend le focus). */
    private fun selfRelaunch(reason: String) {
        Log.w(TAG, "Relance de l'app par le Companion : $reason")
        try {
            startActivity(android.content.Intent().apply {
                component = android.content.ComponentName("com.bfr.buddy.companion", "com.bfr.buddy.utils.ActivityLauncher")
                putExtra("ActivityResultTracker_packageName_to_launch", packageName)
                putExtra("ActivityResultTracker_activityName_to_launch", MainActivity::class.java.name)
                putExtra("ActivityResultTracker_should_launch_with_isLockTask", false)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            Log.e(TAG, "Relance par le Companion impossible", e)
        }
    }

    private fun askGroq(userMessage: String): String {
        return try {
            conversationHistory.put(JSONObject().apply {
                put("role", "user")
                put("content", userMessage)
            })
            // Au salon, les visiteurs se succèdent : on ne garde que les derniers
            // échanges (contexte court, réponses rapides, pas de mélange entre visiteurs).
            while (conversationHistory.length() > MAX_HISTORY_MESSAGES) conversationHistory.remove(0)
            val messages = JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", SYSTEM_PROMPT)
                })
                for (i in 0 until conversationHistory.length()) put(conversationHistory.getJSONObject(i))
            }
            // Quota gratuit Groq : 8000 tokens/min PAR MODÈLE (~4 questions/min avec ce prompt).
            // Si un modèle est saturé (429) ou renvoie une réponse tronquée (finish_reason
            // "length" : les modèles gpt-oss « réfléchissent » et ce raisonnement compte dans
            // max_tokens), on passe au suivant, qui a son propre quota.
            var msg: String? = null
            for (model in GROQ_MODELS) {
                val (code, raw) = callGroq(model, messages)
                if (code == 429) {
                    Log.w(TAG, "Quota Groq atteint sur $model, modèle suivant")
                    continue
                }
                // Sans ça, une clé invalide ou un modèle retiré ne laisse aucune trace.
                if (code !in 200..299) throw java.io.IOException("Groq HTTP $code : $raw")
                val choice = JSONObject(raw).getJSONArray("choices").getJSONObject(0)
                val content = choice.getJSONObject("message").optString("content").trim()
                if (choice.optString("finish_reason") == "length" || content.isEmpty()) {
                    Log.w(TAG, "Réponse tronquée ou vide sur $model, modèle suivant")
                    continue
                }
                msg = content
                break
            }
            if (msg == null) throw java.io.IOException("Groq : aucune réponse complète (quotas saturés ?)")
            conversationHistory.put(JSONObject().apply {
                put("role", "assistant")
                put("content", msg)
            })
            msg
        } catch (e: Exception) {
            Log.e(TAG, "Appel Groq échoué", e)
            EventConfig.ERROR_REPLY
        }
    }

    /** Un appel chat/completions : renvoie (code HTTP, corps). Raisonnement interne coupé/masqué. */
    private fun callGroq(model: String, messages: JSONArray): Pair<Int, String> {
        val body = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            // Ces modèles « réfléchissent » avant de répondre : on coupe ce
            // raisonnement (moins de tokens, plus rapide, jamais lu à voix haute).
            if (model.startsWith("openai/gpt-oss")) {
                put("reasoning_effort", "low")
                put("include_reasoning", false)
            } else {
                put("reasoning_effort", "none")
            }
            // gpt-oss : le raisonnement compte dans max_tokens, il lui faut de la marge.
            put("max_tokens", if (model.startsWith("openai/gpt-oss")) 1500 else 400)
            put("temperature", 0.7)
        }
        val request = Request.Builder()
            .url("https://api.groq.com/openai/v1/chat/completions")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .addHeader("Authorization", "Bearer ${BuildConfig.GROQ_API_KEY}")
            .build()
        httpClient.newCall(request).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    /** Requête de l'orchestrateur duo, traitée par la boucle de conversation. */
    class DuoRequest(
        val kind: String, val text: String, val holdAfterMs: Long,
        val async: Boolean = false, val speakAt: Long = 0L,
    ) {
        val result = JSONObject()
        val done = CountDownLatch(1)
    }

    companion object {
        private const val TAG = "BuddyUG"

        // Surveillance de l'écoute (voir trackListening)
        private const val LISTEN_FAST_FAIL_MS = 1_500L   // erreur STT plus rapide que ça = échec, pas silence
        private const val LISTEN_REINIT_AFTER = 5        // échecs immédiats d'affilée avant réinitialisation
        private const val LISTEN_RELAUNCH_AFTER = 15     // ... avant relance de l'app par le Companion
        private const val SELF_RELAUNCH_MIN_MS = 180_000L
        private const val STT_WARMUP_MS = 1_000L          // nouvelle tâche STT : temps de connexion à Google
        private const val NO_REPLY_ERROR = "aucune réponse en 15 s" // silence prolongé : normal
        private const val IGNORED_ERROR = "requête ignorée (tâche non démarrée)"
        private const val BACKGROUND_RELAUNCH_MS = 20_000L     // balade : en arrière-plan depuis 20 s → relance
        private const val BACKGROUND_RELAUNCH_GAP_MS = 60_000L // au plus une relance par minute
        private const val LISTEN_REPORT_MS = 300_000L    // bilan d'écoute dans les logs toutes les 5 min

        // Duo avec Reachy Mini (routes /api/duo/* de StateServer).
        private val duoQueue = LinkedBlockingQueue<DuoRequest>()
        @Volatile private var duoHoldUntil = 0L
        private const val DUO_MAX_HOLD_MS = 30_000L
        private const val DUO_WAIT_S = 60L

        @Volatile private var duoLastSeen = 0L     // dernier appel de l'orchestrateur
        private const val DUO_ALIVE_MS = 30_000L    // l'orchestrateur envoie un battement toutes les 10 s
        private const val HANDOFF_HOLD_MS = 12_000L

        /** L'orchestrateur duo tourne : sans lui, Buddy ne passe jamais la parole (personne ne répondrait). */
        fun duoAlive(): Boolean = System.currentTimeMillis() - duoLastSeen < DUO_ALIVE_MS

        private val REACHY_TAG = Regex("\\[\\s*REACHY\\s*]", RegexOption.IGNORE_CASE)

        /** Balise [REACHY] dans la réponse du LLM : (présente ?, texte sans la balise). */
        fun extractReachyTag(response: String): Pair<Boolean, String> =
            REACHY_TAG.containsMatchIn(response) to REACHY_TAG.replace(response, "").trim()

        /** Garde-fou de longueur : au plus 2 phrases, même si le LLM s'étale. */
        fun shorten(text: String, maxSentences: Int = 2): String {
            // Coupe seulement après une ponctuation suivie d'un espace (« epitech.eu » reste entier).
            val sentences = text.trim().split(Regex("(?<=[.!?…])\\s+")).filter { it.isNotBlank() }
            return if (sentences.size <= maxSentences) text.trim() else sentences.take(maxSentences).joinToString(" ")
        }

        /** Appelé par StateServer (thread HTTP) : met la requête en file et attend sa fin si besoin. */
        fun submitDuo(kind: String, body: JSONObject): JSONObject {
            val activity = current ?: throw IllegalStateException("Buddy pas prêt")
            duoLastSeen = System.currentTimeMillis()
            val holdAfter = body.optLong("hold_after_ms", 0L).coerceIn(0L, DUO_MAX_HOLD_MS)
            when (kind) {
                "hold" -> {
                    val ms = body.optLong("ms", 0L).coerceIn(0L, DUO_MAX_HOLD_MS)
                    // ms = -1 : simple battement de l'orchestrateur, ne touche pas à l'écoute.
                    if (body.optLong("ms", 0L) >= 0) {
                        duoHoldUntil = System.currentTimeMillis() + ms
                        if (ms > 0) activity.stopListening()
                    }
                    return JSONObject().put("ok", true).put("hold_ms", ms)
                }
                "ask", "cue", "say", "note" -> {
                    val text = body.optString("text").trim()
                    require(text.isNotEmpty()) { "champ \"text\" vide" }
                    val speakAfter = body.optLong("speak_after_ms", 0L).coerceIn(0L, DUO_MAX_HOLD_MS)
                    val req = DuoRequest(kind, text, holdAfter, body.optBoolean("async", false),
                        System.currentTimeMillis() + speakAfter)
                    duoQueue.put(req)
                    if (kind == "note") return JSONObject().put("ok", true)
                    activity.stopListening() // libère la boucle si elle attend un visiteur
                    if (!req.done.await(DUO_WAIT_S, TimeUnit.SECONDS)) {
                        return JSONObject().put("error", "Buddy occupé (timeout)")
                    }
                    return req.result
                }
                else -> throw IllegalArgumentException("route inconnue : /api/duo/$kind")
            }
        }

        /** Activité au premier plan la plus récente (BuddyOS en recrée souvent une nouvelle). */
        @Volatile private var current: MainActivity? = null
        /** Partagés entre instances : survivent à la recréation de l'activité par BuddyOS. */
        @Volatile private var sharedServer: StateServer? = null
        @Volatile private var sharedWanderer: Wanderer? = null

        @Volatile private var crashHandlerInstalled = false

        /**
         * Filet anti-crash du process : une exception non rattrapée (n'importe quel fil) est
         * loggée en entier (tag BuddyUG) et ajoutée à files/crash.log, puis l'app se fait
         * relancer par le Companion 3 s plus tard (pas plus d'une fois par minute, pour ne pas
         * tourner en boucle sur un crash au démarrage). Lire les crashs passés :
         *   adb shell run-as <package> cat files/crash.log
         */
        private fun installCrashHandler(context: android.content.Context) {
            if (crashHandlerInstalled) return
            crashHandlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    Log.e(TAG, "CRASH dans le fil « ${thread.name} »", error)
                    val file = java.io.File(context.filesDir, "crash.log")
                    if (file.length() > 200_000) file.delete()
                    file.appendText("=== ${java.util.Date()} — fil « ${thread.name} »\n${Log.getStackTraceString(error)}\n")
                    val prefs = context.getSharedPreferences("crash", android.content.Context.MODE_PRIVATE)
                    val now = System.currentTimeMillis()
                    if (now - prefs.getLong("lastRelaunch", 0L) > 60_000) {
                        prefs.edit().putLong("lastRelaunch", now).commit()
                        val relaunch = android.content.Intent().apply {
                            component = android.content.ComponentName("com.bfr.buddy.companion", "com.bfr.buddy.utils.ActivityLauncher")
                            putExtra("ActivityResultTracker_packageName_to_launch", context.packageName)
                            putExtra("ActivityResultTracker_activityName_to_launch", MainActivity::class.java.name)
                            putExtra("ActivityResultTracker_should_launch_with_isLockTask", false)
                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        val pending = android.app.PendingIntent.getActivity(context, 0, relaunch,
                            android.app.PendingIntent.FLAG_CANCEL_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
                        val alarms = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
                        alarms.set(android.app.AlarmManager.RTC, now + 3_000, pending)
                        Log.e(TAG, "Relance automatique de l'app dans 3 s")
                    } else {
                        Log.e(TAG, "Deuxième crash en moins d'une minute : pas de relance automatique")
                    }
                } catch (e: Throwable) { /* le filet ne doit jamais aggraver le crash */ }
                previous?.uncaughtException(thread, error)
            }
        }
        private const val ARUCO_POLL_INTERVAL_MS = 400L
        private const val ARUCO_COOLDOWN_MS = 5000L
        private const val ARUCO_CONFIRM_STREAK = 3
        private const val ARUCO_RELEASE_POLLS = 3 // ~1,2 s sans la carte = carte retirée
        private const val GAME_ANSWER_TIMEOUT_MS = 25_000L
        private const val GAME_RESULT_HOLD_MS = 4_000L
        private const val STATE_SERVER_PORT = 8080
        // llama-3.3-70b-versatile a été retiré de Groq (404 model_not_found).
        // Modèles dispo : curl https://api.groq.com/openai/v1/models -H "Authorization: Bearer <clé>"
        private const val GROQ_MODEL = "qwen/qwen3.8-27b"
        private const val GROQ_FALLBACK_MODEL = "openai/gpt-oss-120b"
        /** Ordre d essai : principal, secours, puis petit modèle (chacun son quota Groq). */
        private val GROQ_MODELS = listOf(GROQ_MODEL, GROQ_FALLBACK_MODEL, "openai/gpt-oss-20b")

        /**
         * Dictionnaire de prononciation : appliqué uniquement au texte envoyé à
         * la synthèse vocale (l'écran garde l'orthographe correcte).
         * Pour corriger un mot : ajouter une ligne `"mot" to "écriture phonétique"`,
         * puis `./buddy deploy`. Insensible à la casse, mots entiers seulement ;
         * les entrées les plus longues sont appliquées en premier.
         */
        private val PRONUNCIATIONS = mapOf(
            "Epitech" to "Épitek",
            "Parcoursup" to "Parcours supe", // sinon lu « parcoursoupe »
            "Bachelor" to "Bachelore", // fin en « or », pas « eur »
            "Pré-MSc" to "pré Master of Science",
            "MSc" to "Master of Science",
            "PGE" to "Programme Grande École",
            "RNCP" to "R N C P",
            "ECTS" to "E C T S",
            "IoT" to "I O T",
            "Bac+2" to "bac plus 2",
            "Bac+3" to "bac plus 3",
            "Bac+5" to "bac plus 5",
            "Reachy" to "Ritchi", // sinon lu « Réachi »
        )

        private val PRONUNCIATION_RULES = PRONUNCIATIONS.entries
            .sortedByDescending { it.key.length }
            .map { (word, spoken) ->
                Regex("(?<![\\p{L}\\d])${Regex.escape(word)}(?![\\p{L}\\d])", RegexOption.IGNORE_CASE) to spoken
            }

        /**
         * La reconnaissance vocale Google (français) ne connaît pas « Reachy » : elle écrit
         * Ritchie, Richie, Rishi… On remet le bon nom avant le LLM et l'écran de diffusion.
         */
        private val REACHY_MISHEARD = Regex(
            "(?<![\\p{L}\\d])(r[ie]e?a?t?ch(?:ie|y|i|ee)|rishi|ricci|reechy)(?![\\p{L}\\d])",
            RegexOption.IGNORE_CASE,
        )

        fun fixNames(heard: String): String = REACHY_MISHEARD.replace(heard, "Reachy")

        /** Texte tel qu'il doit être prononcé par Buddy. */
        fun forSpeech(text: String): String =
            PRONUNCIATION_RULES.fold(text) { acc, (regex, spoken) -> regex.replace(acc, Regex.escapeReplacement(spoken)) }
        private const val MAX_HISTORY_MESSAGES = 12
    }
}
