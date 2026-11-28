'use client'

import { useLayoutEffect, useRef } from 'react'
import type { BuddyUpdate, Turn } from './useBuddyState'

// Typo française : espace insécable avant ? ! : ; » (comme dans page.tsx).
const nb = (s: string) => s.replace(/ ([?!:;»])/g, ' $1').replace(/« /g, '« ')

const NAMES = { buddy: 'Buddy', reachy: 'Reachy', visitor: 'Visiteur' } as const

/**
 * Vue duo : la conversation entre Buddy et Reachy (et les visiteurs) en bulles, Buddy à gauche,
 * Reachy à droite, les visiteurs au milieu. Affichée par page.tsx tant que Reachy participe.
 */
export function DuoView({ update, turns, chatting }: { update: BuddyUpdate; turns: Turn[]; chatting: boolean }) {
  const live = update.state === 'speaking' && !!update.response
  const talking = live ? (update.speaker === 'reachy' ? 'reachy' : 'buddy') : null
  const thinking = update.state === 'thinking'
  const liveId = live ? String(update.timestamp) : null

  // Le fil défile tout seul : la dernière réplique reste en bas, visible.
  const threadRef = useRef<HTMLOListElement>(null)
  useLayoutEffect(() => {
    const el = threadRef.current
    if (el) el.scrollTop = el.scrollHeight
  }, [turns, thinking])

  return (
    <section className="duo" aria-live="polite">
      <div className="duo-cast">
        <Name who="buddy" talking={talking === 'buddy'} thinking={thinking} />
        <span className="duo-x" aria-hidden>{chatting ? '<discussion/>' : '×'}</span>
        <Name who="reachy" talking={talking === 'reachy'} thinking={false} />
      </div>

      <ol className="duo-thread" ref={threadRef}>
        {turns.length === 0 && <li className="duo-empty">&lt;La conversation s’affichera ici/&gt;</li>}
        {turns.map((t, i) => (
          <li
            key={t.id}
            className={`bubble ${t.who} ${t.id === liveId ? 'live' : ''}`}
            data-age={Math.min(3, turns.length - 1 - i)}
          >
            <span className="who">{NAMES[t.who]}</span>
            <p>{nb(t.text)}</p>
          </li>
        ))}
        {thinking && (
          <li className="bubble buddy typing" aria-label="Buddy réfléchit">
            <span className="who">Buddy</span>
            <p><span className="dots"><i /><i /><i /></span></p>
          </li>
        )}
      </ol>
    </section>
  )
}

function Name({ who, talking, thinking }: { who: 'buddy' | 'reachy'; talking: boolean; thinking: boolean }) {
  const status = talking ? 'parle' : thinking ? 'réfléchit' : 'écoute'
  return (
    <div className={`duo-name ${who} ${talking ? 'talking' : ''}`}>
      <span className="duo-title">{NAMES[who]}<span className="cursor">_</span></span>
      <span className="duo-status">
        <span className="meter" aria-hidden><b /><b /><b /></span>
        &lt;{status}/&gt;
      </span>
    </div>
  )
}
