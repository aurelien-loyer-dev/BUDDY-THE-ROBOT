package com.example.buddyug

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import java.io.IOException

/**
 * Serveur HTTP + WebSocket embarqué pour l'écran de diffusion.
 *
 * Sert la page Next.js exportée en statique (`assets/web/`, build : `cd display && npm run android`) et diffuse en direct l'état
 * de la conversation (écoute / réflexion / parole, texte entendu, réponse,
 * marqueur scanné) à tout navigateur connecté sur `http://<ip_buddy>:PORT/`.
 * Aucune dépendance externe : l'écran n'a besoin que d'un navigateur pointé
 * sur l'IP du robot, tout est servi depuis l'app elle-même.
 */
class StateServer(private val context: Context, port: Int) : NanoWSD(port) {

    private val clients = mutableSetOf<ClientSocket>()
    private var lastState: JSONObject = JSONObject().apply {
        put("state", "idle")
        put("heard", JSONObject.NULL)
        put("response", JSONObject.NULL)
        put("marker", JSONObject.NULL)
        put("event", EventConfig.SCREEN_LABEL)
    }

    /**
     * Renvoie le dernier état en y changeant un champ (ex. "relation") : l'écran se met à jour
     * aussitôt, sans attendre le prochain changement d'état de Buddy. Même timestamp : l'écran
     * ne l'ajoute pas une deuxième fois à l'historique.
     */
    fun rebroadcastWith(key: String, value: Any) {
        broadcast(JSONObject(lastState.toString()).put(key, value))
    }

    fun broadcast(update: JSONObject) {
        lastState = update
        val text = update.toString()
        synchronized(clients) {
            clients.toList().forEach {
                try {
                    it.send(text)
                } catch (e: IOException) {
                    clients.remove(it)
                }
            }
        }
    }

    override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): WebSocket = ClientSocket(handshake)

    override fun serveHttp(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (session.uri.startsWith("/api/duo/")) return serveDuo(session)
        var uri = session.uri
        if (uri.isBlank() || uri == "/") uri = "/index.html"
        val assetPath = "web$uri"
        return try {
            val stream = context.assets.open(assetPath)
            newChunkedResponse(NanoHTTPD.Response.Status.OK, mimeFor(uri), stream)
        } catch (e: IOException) {
            newFixedLengthResponse(
                NanoHTTPD.Response.Status.NOT_FOUND,
                "text/plain",
                "404 Not Found: $uri (page pas encore exportée dans assets/web ? lancer `npm run android` dans display/)"
            )
        }
    }

    /**
     * Routes du duo Buddy + Reachy Mini (orchestrateur : repo Reachy-Mini, scripts/duo.py).
     * POST JSON, réponse JSON. Le travail est fait par la boucle de conversation
     * (MainActivity.submitDuo), qui possède le micro et la synthèse vocale.
     *   /api/duo/ask   {"text"}        Reachy parle à Buddy, Buddy répond à voix haute → {"response"}
     *   /api/duo/say   {"text"}        Buddy dit ce texte tel quel
     *   /api/duo/note  {"text"}        ajoute ce que Reachy a dit aux visiteurs à l'historique
     *   /api/duo/hold  {"ms"}          Buddy n'écoute pas pendant ms (pendant que Reachy parle)
     */
    private fun serveDuo(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        fun json(status: NanoHTTPD.Response.Status, obj: JSONObject) =
            newFixedLengthResponse(status, "application/json", obj.toString())
        if (session.method != NanoHTTPD.Method.POST) {
            return json(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, JSONObject().put("error", "POST attendu"))
        }
        return try {
            // On lit le corps nous-mêmes en UTF-8 : parseBody() de NanoHTTPD le décode en
            // ISO-8859-1 quand le Content-Type n'a pas de charset, ce qui cassait les accents.
            val length = session.headers["content-length"]?.toIntOrNull() ?: 0
            val bytes = ByteArray(length)
            java.io.DataInputStream(session.inputStream).readFully(bytes)
            val raw = String(bytes, Charsets.UTF_8)
            val body = JSONObject(raw.ifBlank { "{}" })
            val kind = session.uri.removePrefix("/api/duo/").trim('/')
            val result = MainActivity.submitDuo(kind, body)
            json(NanoHTTPD.Response.Status.OK, result)
        } catch (e: IllegalArgumentException) {
            json(NanoHTTPD.Response.Status.BAD_REQUEST, JSONObject().put("error", e.message))
        } catch (e: Exception) {
            json(NanoHTTPD.Response.Status.INTERNAL_ERROR, JSONObject().put("error", e.toString()))
        }
    }

    private fun mimeFor(uri: String): String = when {
        uri.endsWith(".html") -> "text/html"
        uri.endsWith(".js") -> "application/javascript"
        uri.endsWith(".css") -> "text/css"
        uri.endsWith(".json") -> "application/json"
        uri.endsWith(".txt") -> "text/plain"
        uri.endsWith(".woff2") -> "font/woff2"
        uri.endsWith(".svg") -> "image/svg+xml"
        uri.endsWith(".png") -> "image/png"
        uri.endsWith(".ico") -> "image/x-icon"
        else -> "application/octet-stream"
    }

    private inner class ClientSocket(handshake: NanoHTTPD.IHTTPSession) : WebSocket(handshake) {
        override fun onOpen() {
            synchronized(clients) { clients.add(this) }
            try {
                send(lastState.toString())
            } catch (e: IOException) {
                // Le client s'est déconnecté avant même de recevoir l'état initial.
            }
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            synchronized(clients) { clients.remove(this) }
        }

        override fun onMessage(message: WebSocketFrame) {
            // L'écran n'envoie rien, on ignore.
        }

        override fun onPong(pong: WebSocketFrame) {}

        override fun onException(exception: IOException) {
            synchronized(clients) { clients.remove(this) }
        }
    }
}
