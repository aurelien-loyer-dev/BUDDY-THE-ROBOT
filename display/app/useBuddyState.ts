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
  /** Duo : 'reachy' = c'est Reachy qui dit `response` (sinon Buddy). */
  speaker?: Speaker
  /** Duo : 'reachy' = `heard` vient de Reachy, pas d'un visiteur. */
  heardFrom?: Speaker
  /** Duo : 'start' / 'stop' de la discussion sans fin (« discute avec Reachy »). */
  chat?: 'start' | 'stop'
}

export type Speaker = 'buddy' | 'reachy'

/** Une réplique du fil de conversation du duo (vue DuoView). */
export interface Turn {
  id: string
  who: Speaker | 'visitor'
  text: string
}

export interface Exchange {
  id: number
  heard: string | null
  response: string
  speaker: Speaker
  heardFrom: Speaker | null
}

const INITIAL: BuddyUpdate = { state: 'idle', heard: null, response: null, marker: null, game: null, timestamp: 0 }
const RECONNECT_DELAY_MS = 2000
const HISTORY_SIZE = 6
const MARKER_VISIBLE_MS = 6000
const TURNS_SIZE = 10
/** Vue duo affichée tant que Reachy a parlé il y a moins de ça (ou pendant « discute avec Reachy »). */
const DUO_VIEW_MS = 60_000

/** Ajoute une réplique au fil, sauf si c'est la même que la précédente (même auteur, même texte). */
function pushTurn(turns: Turn[], turn: Turn): Turn[] {
  const last = turns[turns.length - 1]
  if (last && last.who === turn.who && last.text === turn.text) return turns
  return [...turns, turn].slice(-TURNS_SIZE)
}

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
  // Duo : fil de la conversation Buddy / Reachy / visiteurs, discussion sans fin en cours,
  // et dernière réplique de Reachy (la vue duo reste affichée un moment après).
  const [turns, setTurns] = useState<Turn[]>([])
  const [chatting, setChatting] = useState(false)
  const [lastReachyAt, setLastReachyAt] = useState(0)
  const [now, setNow] = useState(() => Date.now())

  useEffect(() => {
    const t = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(t)
  }, [])

  useEffect(() => {
    const host = process.env.NEXT_PUBLIC_WS_HOST || window.location.hostname
    const url = `ws://${host}:8080/ws`
    let socket: WebSocket | null = null
    let reconnectTimer: ReturnType<typeof setTimeout> | undefined
    let cancelled = false

    const connect = () => {
      if (cancelled) return
      socket = new WebSocket(url)
      socket.onopen = () => setConnected(true)
      socket.onerror = () => socket?.close()
      socket.onclose = () => {
        setConnected(false)
        if (!cancelled) reconnectTimer = setTimeout(connect, RECONNECT_DELAY_MS)
      }
      socket.onmessage = (event) => {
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
        // Historique = vrais échanges seulement (pas les répliques de jeu ni les annonces) :
        // une question suivie de la réponse de Buddy, ou une réplique de Reachy.
        const speaker: Speaker = next.speaker === 'reachy' ? 'reachy' : 'buddy'
        const heardFrom: Speaker | null = next.heardFrom === 'reachy' ? 'reachy' : null
        if (next.chat === 'start') setChatting(true)
        if (next.chat === 'stop') setChatting(false)
        if (speaker === 'reachy' || heardFrom === 'reachy') setLastReachyAt(Date.now())
        // Fil du duo : chaque réplique dite, avec son auteur (visiteur, Buddy ou Reachy).
        if (next.state === 'speaking' && response && !next.game) {
          const id = String(next.timestamp)
          const heard = next.heard?.trim()
          setTurns((t) => {
            if (t.some((x) => x.id.startsWith(id))) return t // déjà reçu (reconnexion)
            if (speaker === 'reachy') return pushTurn(t, { id, who: 'reachy', text: response })
            let out = t
            if (heard) out = pushTurn(out, { id: `${id}-h`, who: heardFrom === 'reachy' ? 'reachy' : 'visitor', text: heard })
            return pushTurn(out, { id, who: 'buddy', text: response })
          })
        }
        if (next.state === 'speaking' && response && (next.heard || speaker === 'reachy') && !next.game) {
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

    connect()
    return () => {
      cancelled = true
      clearTimeout(reconnectTimer)
      socket?.close()
    }
  }, [])

  // Le marqueur n'est diffusé qu'un instant : on le garde affiché quelques secondes.
  useEffect(() => {
    if (marker === null) return
    const t = setTimeout(() => setMarker(null), MARKER_VISIBLE_MS)
    return () => clearTimeout(t)
  }, [marker, update.timestamp])

  const duo = chatting || (lastReachyAt > 0 && now - lastReachyAt < DUO_VIEW_MS)
  return { update, history, marker, connected, turns, duo, chatting }
}
