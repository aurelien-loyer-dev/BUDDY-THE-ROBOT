'use client'

import { useEffect, useState } from 'react'

export type BuddyState = 'idle' | 'listening' | 'thinking' | 'speaking' | 'marker' | 'playing'

/** Partie en cours (jeux à marqueurs, voir MarkerGames.kt / gameJson dans MainActivity). */
export interface Game {
  type: 'profile' | 'quiz'
  phase: 'question' | 'feedback' | 'result'
  step: number
  total: number
  question: string
  options: { card: string; label: string }[]
  answer: string | null
  correct: boolean | null
  score: number | null
  best: number | null
  resultTitle: string | null
  resultText: string | null
}

/** Message diffusé par StateServer.kt (voir broadcastState dans MainActivity). */
export interface BuddyUpdate {
  state: BuddyState
  heard: string | null
  response: string | null
  marker: number | null
  game: Game | null
  timestamp: number
  /** Nom de l'événement affiché en haut (EventConfig.SCREEN_LABEL du flavor). */
  event?: string
  /** Duo : qui dit `response` ('reachy', ou 'buddy' pour ses répliques du duo) ; absent = Buddy. */
  speaker?: Speaker
  /** Duo : 'reachy' = `heard` vient de Reachy, pas d'un visiteur. */
  heardFrom?: Speaker
  /** Duo : 'start' / 'stop' de la discussion sans fin (« discute avec Reachy »). */
  chat?: 'start' | 'stop'
  /** Duo : relation Buddy × Reachy (0..100), présente tant que le duo tourne. */
  relation?: Relation
}

export interface Relation {
  complicite: number
  estime: number
  confiance: number
}

export type Speaker = 'buddy' | 'reachy'


export interface Exchange {
  id: number
  heard: string | null
  response: string
  speaker: Speaker
  heardFrom: Speaker | null
}

const INITIAL: BuddyUpdate = { state: 'idle', heard: null, response: null, marker: null, game: null, timestamp: 0 }
const RECONNECT_DELAY_MS = 2000
const CONNECT_TIMEOUT_MS = 5000
/** Buddy diffuse son état au moins toutes les ~15 s (écoute) : 45 s sans rien = connexion morte. */
const SILENCE_TIMEOUT_MS = 45_000
const HISTORY_SIZE = 6
const MARKER_VISIBLE_MS = 6000

/**
 * Se connecte au StateServer embarqué dans l'app Buddy, garde l'historique
 * des derniers échanges et se reconnecte en boucle si la connexion tombe
 * (l'écran doit survivre à un redémarrage de l'app/robot sans intervention).
 */
export function useBuddyState() {
  const [update, setUpdate] = useState<BuddyUpdate>(INITIAL)
  const [history, setHistory] = useState<Exchange[]>([])
  const [marker, setMarker] = useState<number | null>(null)
  const [connected, setConnected] = useState(false)
  // Duo : discussion Buddy–Reachy en cours (« discute avec Reachy »), pour le bandeau du bas.
  const [chatting, setChatting] = useState(false)

  useEffect(() => {
    const host = process.env.NEXT_PUBLIC_WS_HOST || window.location.hostname
    // Port configurable pour tester l'écran avec un faux Buddy (NEXT_PUBLIC_WS_PORT) ; sur Buddy : 8080.
    const port = process.env.NEXT_PUBLIC_WS_PORT || '8080'
    const url = `ws://${host}:${port}/ws`
    let socket: WebSocket | null = null
    let reconnectTimer: ReturnType<typeof setTimeout> | undefined
    let cancelled = false

    // Connexion qui n'aboutit pas (Buddy qui redémarre) ou qui ne reçoit plus rien (WiFi coupé
    // sans prévenir) : on la ferme, onclose relance. Sans ça, l'écran restait bloqué sur
    // « Connexion… » ou figé sur la dernière réplique.
    let watchdog: ReturnType<typeof setInterval> | undefined
    let openedAt = 0
    let lastMessageAt = 0

    const connect = () => {
      if (cancelled) return
      const ws = new WebSocket(url)
      socket = ws
      openedAt = Date.now()
      lastMessageAt = 0
      ws.onopen = () => {
        lastMessageAt = Date.now()
        setConnected(true)
      }
      ws.onerror = () => ws.close()
      ws.onclose = () => {
        if (socket !== ws) return // ancienne connexion déjà remplacée
        setConnected(false)
        if (!cancelled) reconnectTimer = setTimeout(connect, RECONNECT_DELAY_MS)
      }
      ws.onmessage = (event) => {
        lastMessageAt = Date.now()
        let next: BuddyUpdate
        try {
          next = JSON.parse(event.data)
        } catch {
          return // message malformé, ignoré
        }
        setUpdate(next)
        if (next.marker !== null) setMarker(next.marker)
        const response = next.response?.trim()
        next.game ??= null // l'état initial du serveur n'a pas ce champ
        // Historique = vrais échanges seulement (pas l'accueil, ni les jeux, ni les annonces) :
        // une question suivie de la réponse de Buddy, ou une réplique marquée d'un interlocuteur
        // ("speaker" : répliques de Reachy, et celles de Buddy dans le duo, ex. ouverture de sketch).
        const speaker: Speaker = next.speaker === 'reachy' ? 'reachy' : 'buddy'
        const heardFrom: Speaker | null = next.heardFrom === 'reachy' ? 'reachy' : null
        if (next.chat === 'start') setChatting(true)
        if (next.chat === 'stop') setChatting(false)
        if (next.state === 'speaking' && response && (next.heard || next.speaker) && !next.game) {
          const entry: Exchange = { id: next.timestamp, heard: next.heard, response, speaker, heardFrom }
          setHistory((h) => {
            // Dédoublonné par timestamp : le serveur renvoie le dernier état à chaque reconnexion.
            if (h.some((e) => e.id === next.timestamp)) return h
            // Buddy répond à la réplique de Reachy qu'on vient d'afficher : un seul échange
            // (Reachy → Buddy) au lieu de deux lignes qui répètent la réplique de Reachy.
            const [last, ...rest] = h
            if (heardFrom === 'reachy' && last?.speaker === 'reachy' && last.response === next.heard?.trim()) {
              return [entry, ...rest].slice(0, HISTORY_SIZE)
            }
            return [entry, ...h].slice(0, HISTORY_SIZE)
          })
        }
      }
    }

    watchdog = setInterval(() => {
      const ws = socket
      if (!ws) return
      const now = Date.now()
      const stuckConnecting = ws.readyState === WebSocket.CONNECTING && now - openedAt > CONNECT_TIMEOUT_MS
      const silent = ws.readyState === WebSocket.OPEN && now - lastMessageAt > SILENCE_TIMEOUT_MS
      if (stuckConnecting || silent) ws.close()
    }, 1000)

    connect()
    return () => {
      cancelled = true
      clearTimeout(reconnectTimer)
      clearInterval(watchdog)
      socket?.close()
    }
  }, [])

  // Le marqueur n'est diffusé qu'un instant : on le garde affiché quelques secondes.
  useEffect(() => {
    if (marker === null) return
    const t = setTimeout(() => setMarker(null), MARKER_VISIBLE_MS)
    return () => clearTimeout(t)
  }, [marker, update.timestamp])

  return { update, history, marker, connected, chatting }
}
