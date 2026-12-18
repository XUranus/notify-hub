import { useState, useCallback, useEffect, useRef, useMemo, startTransition } from 'react'
import { listen } from '@tauri-apps/api/event'
import { detectLang, getTranslations, type Locale, type Translations } from '../lib/i18n'
import {
  TOAST_TIMEOUT_MS,
  UNDO_TIMEOUT_MS,
  STATUS_CHECK_INTERVAL_MS,
  REFRESH_INTERVAL_MS,
} from '../lib/constants'

// ── Tauri invoke ──
const invoke = window.__TAURI_INTERNALS__.invoke as (cmd: string, args?: Record<string, unknown>) => Promise<any>

// ── Types ──
export interface Message {
  id: string; title: string; body: string; body_loaded?: boolean; level: string; read: boolean; flagged: boolean
  tags: string | null; channel: string | null; topic_id: string | null; topic_name: string | null
  topic_display_name: string | null; topic_description: string | null; topic_icon: string | null; url: string | null
  attachment: string | null; format: string | null; priority: string | null
  received_at: string; client_uuid: string | null
}

export interface TopicGroup {
  key: string; topicId: string | null; topicName: string | null
  topicDisplayName: string | null; topicDescription: string | null; topicIcon: string | null; messages: Message[]
}

interface MessageAddedEvent {
  message: Message
  revision: number
}

interface MessageSnapshot {
  messages: any[]
  icons: Record<string, string>
  revision: number
}

// ── Constants ──
// Virtual-scroll slot height in px, calibrated at the 14px base font.
// Text is expressed in rem, so the font-size setting scales content height.
const MSG_HEIGHT = 72
const BASE_FONT_SIZE = 14
const COLOR_SCHEMES = ['purple', 'blue', 'teal', 'green', 'orange', 'rose']

export function useApp() {
  // ── i18n ──
  const [lang, setLangState] = useState<Locale>(detectLang)
  const [T, setT] = useState<Translations>(() => getTranslations(detectLang()))

  const setLang = useCallback((l: Locale) => {
    setLangState(l); setT(getTranslations(l)); localStorage.setItem('nh_lang', l)
    document.documentElement.lang = l
    invoke('set_language', { language: l }).catch(() => {})
  }, [])

  // ── Theme ──
  const [theme, setThemeState] = useState<string>(() => localStorage.getItem('nh_theme') || 'system')
  const [colorScheme, setColorSchemeState] = useState<string>(() => localStorage.getItem('nh_color_scheme') || 'purple')

  const setTheme = useCallback((t: string) => {
    setThemeState(t); localStorage.setItem('nh_theme', t)
    const root = document.documentElement; root.classList.remove('light', 'dark')
    if (t === 'dark') root.classList.add('dark'); else if (t === 'light') root.classList.add('light')
  }, [])

  const setColorScheme = useCallback((s: string) => {
    setColorSchemeState(s); localStorage.setItem('nh_color_scheme', s || 'purple')
    const root = document.documentElement; COLOR_SCHEMES.forEach(cs => root.classList.remove(cs))
    if (s && s !== 'purple') root.classList.add(s)
  }, [])

  // Apply theme on mount
  useEffect(() => { setTheme(theme); setColorScheme(colorScheme) }, [])

  // ── Font Settings ──
  const FONT_SIZES = ['12', '13', '14', '15', '16', '18', '20']
  const FONT_FAMILIES = [
    { label: 'System', value: '' },
    { label: 'Sans-serif', value: 'system-ui, -apple-system, sans-serif' },
    { label: 'Serif', value: 'Georgia, "Times New Roman", serif' },
    { label: 'Monospace', value: '"SF Mono", "Fira Code", "Cascadia Code", monospace' },
  ]
  const [fontSize, setFontSizeState] = useState<string>(() => localStorage.getItem('nh_font_size') || '14')
  const [fontFamily, setFontFamilyState] = useState<string>(() => localStorage.getItem('nh_font_family') || '')
  // rem values resolve against the root font-size, which applyFont sets to
  // the user's choice — so all rem-sized content scales by this factor.
  const fontScale = (parseFloat(fontSize) || BASE_FONT_SIZE) / BASE_FONT_SIZE

  const applyFont = useCallback((size: string, family: string) => {
    const root = document.documentElement
    root.style.setProperty('--app-font-size', size + 'px')
    if (family) {
      root.style.setProperty('--app-font-family', family)
    } else {
      root.style.removeProperty('--app-font-family')
    }
  }, [])

  const setFontSize = useCallback((s: string) => {
    setFontSizeState(s); localStorage.setItem('nh_font_size', s)
    applyFont(s, fontFamily)
  }, [fontFamily, applyFont])

  const setFontFamily = useCallback((f: string) => {
    setFontFamilyState(f); localStorage.setItem('nh_font_family', f)
    applyFont(fontSize, f)
  }, [fontSize, applyFont])

  useEffect(() => { applyFont(fontSize, fontFamily) }, [])

  // ── Toast ──
  const [toast, setToast] = useState({ text: '', type: 'info' as string, visible: false })
  const toastTimer = useRef<number | null>(null)

  const showToast = useCallback((text: string, type = 'info') => {
    if (toastTimer.current) clearTimeout(toastTimer.current)
    setToast({ text, type, visible: true })
    toastTimer.current = window.setTimeout(() => setToast(prev => ({ ...prev, visible: false })), TOAST_TIMEOUT_MS)
  }, [])

  // ── View State ──
  // 'boot' covers the startup window (config check + first message load) so
  // the connect form never flashes for already-authenticated users and the
  // dashboard only mounts once its data is ready.
  const [currentView, setCurrentView] = useState<'boot' | 'connect' | 'dashboard'>('boot')
  const currentViewRef = useRef(currentView)
  const [viewMode, setViewMode] = useState<string>(() => localStorage.getItem('viewMode') || 'messages')
  const [offlineMode, setOfflineMode] = useState(false)
  const [clientUuid, setClientUuid] = useState<string>('')

  const toggleViewMode = useCallback(() => {
    const modes = ['messages', 'topics', 'cards']
    const currentIndex = modes.indexOf(viewMode)
    const newMode = modes[(currentIndex + 1) % modes.length]
    // Transition so the click paints before the (heavier) card view commits
    startTransition(() => setViewMode(newMode))
    localStorage.setItem('viewMode', newMode)
  }, [viewMode, setViewMode])

  // ── DND State ──
  const [dndActive, setDndActive] = useState(false)

  // Check DND status periodically
  useEffect(() => {
    const check = async () => {
      try {
        const until = await invoke('get_dnd')
        if (until === 0) { setDndActive(false); return }
        if (until === -1) { setDndActive(true); return }
        setDndActive(Date.now() < until)
      } catch {}
    }
    check()
    const timer = setInterval(check, 30000) // check every 30s
    return () => clearInterval(timer)
  }, [invoke])

  const toggleDnd = useCallback(async () => {
    const next = !dndActive
    try {
      await invoke('set_dnd', { until: next ? -1 : 0 })
      setDndActive(next)
    } catch (e) {
      showToast(`${T.error}: ${e}`, 'error')
    }
  }, [dndActive, invoke, showToast, T.error])

  // ── Messages State ──
  const [allMessages, setAllMessages] = useState<Message[]>([])
  const allMessagesRef = useRef<Message[]>([])
  const syncRevisionRef = useRef(0)
  const bodyLoadingRef = useRef<Set<string>>(new Set())
  // Keep ref in sync
  useEffect(() => { allMessagesRef.current = allMessages }, [allMessages])
  const unreadCount = useMemo(
    () => allMessages.reduce((count, m) => count + (m.read ? 0 : 1), 0),
    [allMessages],
  )
  useEffect(() => { invoke('update_tray_unread', { count: unreadCount }) }, [unreadCount])
  const [currentFilter, setCurrentFilter] = useState('all')
  const [searchQuery, setSearchQuery] = useState('')
  const [searchMatches, setSearchMatches] = useState<{ query: string; ids: Set<string> } | null>(null)
  const [showSearch, setShowSearch] = useState(false)
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set())
  const [selectMode, setSelectMode] = useState(false)
  const lastDeletedRef = useRef<{ msg: Message; idx: number } | null>(null)
  const [lastDeletedTick, setLastDeletedTick] = useState(0)
  const lastDeleted = lastDeletedRef.current
  const undoTimer = useRef<number | null>(null)

  // ── Detail State ──
  const [detailMsg, setDetailMsg] = useState<Message | null>(null)

  // ── Topic State ──
  const [topicDetailKey, setTopicDetailKey] = useState<string | null>(null)

  // ── Modal State ──
  const [settingsOpen, setSettingsOpen] = useState(false)
  const [composeOpen, setComposeOpen] = useState(false)
  const [quickSendOpen, setQuickSendOpen] = useState(false)
  const [offlineOpen, setOfflineOpen] = useState(false)
  const [deleteModalOpen, setDeleteModalOpen] = useState(false)
  const [deleteModalText, setDeleteModalText] = useState('')
  const [deleteModalCallback, setDeleteModalCallback] = useState<(() => void) | null>(null)
  const [errorDetailOpen, setErrorDetailOpen] = useState(false)

  // ── Connection State ──
  const [connStatus, setConnStatus] = useState<{ text: string; connected: boolean; mode?: string }>({ text: '—', connected: false })

  // ── Helpers ──
  const escHtml = useCallback((s: string) => { const d = document.createElement('div'); d.textContent = s || ''; return d.innerHTML }, [])

  const formatRelativeTime = useCallback((dateStr: string) => {
    try {
      const date = new Date(dateStr.replace(' ', 'T'))
      if (isNaN(date.getTime())) return dateStr || ''
      const diff = Date.now() - date.getTime()
      if (diff < 60000) return T.justNow
      if (diff < 3600000) return Math.floor(diff / 60000) + T.minAgo
      if (diff < 86400000) return Math.floor(diff / 3600000) + T.hrAgo
      if (diff < 2592000000) return Math.floor(diff / 86400000) + T.daysAgo
      const m = date.getMonth() + 1, d = date.getDate()
      return (m < 10 ? '0' : '') + m + '/' + (d < 10 ? '0' : '') + d
    } catch { return dateStr || '' }
  }, [T])

  const parseTags = useCallback((m: Message): string[] => {
    try { if (m.tags) { const t = JSON.parse(m.tags); return Array.isArray(t) ? t : [] } } catch {} return []
  }, [])

  const parseAttachment = useCallback((m: Message) => {
    try { if (m.attachment) return JSON.parse(m.attachment) } catch {} return null
  }, [])

  // ── Filtered Messages ──
  useEffect(() => {
    const query = searchQuery.trim()
    if (!query) {
      setSearchMatches(null)
      return
    }
    setSearchMatches(prev => (prev?.query === searchQuery ? prev : null))
    let cancelled = false
    const timer = window.setTimeout(async () => {
      try {
        const ids = await invoke('search_messages', { query }) as string[]
        if (!cancelled) setSearchMatches({ query: searchQuery, ids: new Set(ids) })
      } catch {}
    }, 120)
    return () => { cancelled = true; clearTimeout(timer) }
  }, [searchQuery, allMessages.length])

  const getFilteredMessages = useCallback(() => {
    const query = searchQuery.trim().toLowerCase()
    const serverMatches = searchMatches && searchMatches.query === searchQuery ? searchMatches.ids : null
    return allMessages.filter(m => {
      const matchesSearch = !query || (serverMatches
        ? serverMatches.has(m.id)
        : ((m.title || '').toLowerCase().includes(query) || (m.body || '').toLowerCase().includes(query)))
      const matchesFilter = currentFilter === 'all' || (currentFilter === 'unread' && !m.read) || (currentFilter === 'read' && m.read) || (currentFilter === 'flagged' && m.flagged)
      return matchesSearch && matchesFilter
    })
  }, [allMessages, searchQuery, searchMatches, currentFilter])

  // ── Topic Grouping ──
  const groupMessagesByTopic = useCallback((messages: Message[]): TopicGroup[] => {
    const groups = new Map<string, TopicGroup>()
    for (const m of messages) {
      const key = m.topic_id || '__no_topic__'
      if (!groups.has(key)) {
        groups.set(key, { key, topicId: m.topic_id || null, topicName: m.topic_name || null, topicDisplayName: m.topic_display_name || null, topicDescription: m.topic_description || null, topicIcon: m.topic_icon || null, messages: [] })
      }
      groups.get(key)!.messages.push(m)
    }
    const arr = Array.from(groups.values())
    for (const g of arr) g.messages.sort((a, b) => (b.received_at || '').localeCompare(a.received_at || ''))
    arr.sort((a, b) => (b.messages[0]?.received_at || '').localeCompare(a.messages[0]?.received_at || ''))
    for (const g of arr) {
      const unread = g.messages.filter((m: Message) => !m.read).length
      const total = g.messages.length
      ;(g as any).unreadCount = unread
      ;(g as any).totalCount = total
    }
    return arr
  }, [])

  // ── New Message ID tracking (for msg-new animation) ──
  const [newMsgIds, setNewMsgIds] = useState<Set<string>>(new Set())
  const newMsgTimer = useRef<number | null>(null)

  // ── Message Actions ──
  const markNewMessages = useCallback((ids: Set<string>) => {
    if (ids.size === 0) return
    setNewMsgIds(ids)
    if (newMsgTimer.current) clearTimeout(newMsgTimer.current)
    newMsgTimer.current = window.setTimeout(() => setNewMsgIds(new Set()), 500)
  }, [])

  const mergeBodies = useCallback((bodies: Record<string, string>) => {
    if (!bodies || Object.keys(bodies).length === 0) return
    const apply = (list: Message[]) => {
      let changed = false
      const next = list.map(m => {
        if (m.body_loaded !== false) return m
        const body = bodies[m.id]
        if (typeof body !== 'string') return m
        changed = true
        return { ...m, body, body_loaded: true }
      })
      return changed ? next : list
    }
    setAllMessages(prev => {
      const next = apply(prev)
      if (next !== prev) allMessagesRef.current = next
      return next
    })
    setDetailMsg(prev => {
      if (!prev || prev.body_loaded !== false) return prev
      const body = bodies[prev.id]
      return typeof body === 'string' ? { ...prev, body, body_loaded: true } : prev
    })
  }, [])

  const loadMessageBodies = useCallback(async (ids: string[]) => {
    const targets = Array.from(new Set(ids)).filter(id => !bodyLoadingRef.current.has(id))
    if (targets.length === 0) return
    targets.forEach(id => bodyLoadingRef.current.add(id))
    try {
      const bodies = await invoke('get_message_bodies', { ids: targets }) as Record<string, string>
      mergeBodies(bodies || {})
    } catch {} finally {
      targets.forEach(id => bodyLoadingRef.current.delete(id))
    }
  }, [invoke, mergeBodies])

  const openDetail = useCallback(async (msg: Message) => {
    let next = msg
    if (msg.body_loaded === false) {
      try {
        const bodies = await invoke('get_message_bodies', { ids: [msg.id] }) as Record<string, string>
        const body = bodies?.[msg.id]
        if (typeof body === 'string') {
          next = { ...msg, body, body_loaded: true }
          mergeBodies(bodies)
        }
      } catch {}
    }
    setDetailMsg(next)
  }, [invoke, mergeBodies])

  const refreshMessages = useCallback(async () => {
    try {
      const oldIds = new Set(allMessagesRef.current.map((m: Message) => m.id))
      const oldById = new Map(allMessagesRef.current.map((m: Message) => [m.id, m]))
      const snapshot = await invoke('get_messages') as MessageSnapshot
      const icons = snapshot?.icons || {}
      const msgs: Message[] = (snapshot?.messages || []).map((m: any) => {
        const old = oldById.get(m.id)
        const loaded = m.body_loaded !== false
        const keepLoaded = !loaded && old?.body_loaded === true
        return {
          ...m,
          body: keepLoaded ? old!.body : m.body,
          body_loaded: loaded || keepLoaded,
          topic_icon: m.topic_icon_key ? (icons[m.topic_icon_key] ?? null) : null,
        }
      })
      bodyLoadingRef.current.clear()
      allMessagesRef.current = msgs
      syncRevisionRef.current = snapshot?.revision ?? 0
      setAllMessages(msgs)
      const fresh = new Set<string>()
      for (const m of msgs) { if (!oldIds.has(m.id)) fresh.add(m.id) }
      markNewMessages(fresh)
    } catch {}
  }, [markNewMessages])

  const appendMessage = useCallback((msg: Message, revision?: number) => {
    if (typeof revision === 'number' && revision > syncRevisionRef.current) {
      syncRevisionRef.current = revision
    }
    if (allMessagesRef.current.some((m: Message) => m.id === msg.id)) return
    const fullMsg: Message = { ...msg, body_loaded: true }
    const next = [fullMsg, ...allMessagesRef.current]
    allMessagesRef.current = next
    setAllMessages(next)
    markNewMessages(new Set([msg.id]))
  }, [invoke, markNewMessages])

  const markAsRead = useCallback(async (id: string) => {
    await invoke('mark_as_read', { id })
    setAllMessages(prev => prev.map(m => m.id === id ? { ...m, read: true } : m))
  }, [])

  const toggleFlag = useCallback(async (id: string) => {
    await invoke('toggle_flag', { id })
    setAllMessages(prev => prev.map(m => m.id === id ? { ...m, flagged: !m.flagged } : m))
  }, [])

  const deleteWithUndo = useCallback(async (id: string) => {
    const idx = allMessages.findIndex(m => m.id === id); const msg = allMessages[idx]; if (!msg) return
    await invoke('delete_message_undo', { id })
    setAllMessages(prev => prev.filter(m => m.id !== id))
    const entry = { msg, idx }
    lastDeletedRef.current = entry
    setLastDeletedTick(t => t + 1)
    if (undoTimer.current) clearTimeout(undoTimer.current)
    undoTimer.current = window.setTimeout(() => { lastDeletedRef.current = null; setLastDeletedTick(t => t + 1) }, UNDO_TIMEOUT_MS)
  }, [allMessages, T, showToast])

  const undoDelete = useCallback(async () => {
    const entry = lastDeletedRef.current
    if (!entry) return
    if (undoTimer.current) { clearTimeout(undoTimer.current); undoTimer.current = null }
    lastDeletedRef.current = null
    setLastDeletedTick(t => t + 1)
    await invoke('insert_message', { msg: entry.msg, index: entry.idx })
    refreshMessages()
  }, [refreshMessages])

  const markAllRead = useCallback(async (topicId?: string) => {
    const targets = topicId
      ? allMessages.filter(m => (m.topic_id || '__no_topic__') === topicId && !m.read)
      : allMessages.filter(m => !m.read)
    const ids = targets.map(m => m.id)
    if (ids.length > 0) await invoke('mark_messages_read', { ids })
    if (topicId) {
      setAllMessages(prev => prev.map(m => (m.topic_id || '__no_topic__') === topicId ? { ...m, read: true } : m))
    } else {
      setAllMessages(prev => prev.map(m => ({ ...m, read: true })))
    }
  }, [allMessages, invoke])

  const clearAll = useCallback(async () => {
    await invoke('clear_messages'); setAllMessages([])
  }, [])

  const deleteSelected = useCallback(async () => {
    const ids = Array.from(selectedIds)
    if (ids.length > 0) await invoke('delete_messages', { ids })
    setSelectedIds(new Set()); setSelectMode(false); refreshMessages()
  }, [selectedIds, refreshMessages, invoke])

  const deleteTopic = useCallback(async (topicId: string) => {
    try { await invoke('delete_topic', { id: topicId }) } catch { /* topic may already be gone on server */ }
    const ids = allMessages.filter(m => m.topic_id === topicId).map(m => m.id)
    if (ids.length > 0) await invoke('delete_messages', { ids })
    setAllMessages(prev => prev.filter(m => m.topic_id !== topicId))
    setTopicDetailKey(null)
  }, [allMessages, invoke])

  const clearTopicMessages = useCallback(async (topicId: string) => {
    const ids = allMessages.filter(m => m.topic_id === topicId).map(m => m.id)
    if (ids.length > 0) await invoke('delete_messages', { ids })
    setAllMessages(prev => prev.filter(m => m.topic_id !== topicId))
  }, [allMessages, invoke])

  // ── Delete Modal ──
  const showDeleteConfirm = useCallback((text: string, callback: () => void) => {
    setDeleteModalText(text); setDeleteModalCallback(() => callback); setDeleteModalOpen(true)
  }, [])

  // ── Connect ──
  const handleConnect = useCallback(async (url: string, username: string, password: string) => {
    await invoke('save_server_config', { url, username, password })
    // Save to localStorage for auto-fill on next login
    localStorage.setItem('serverUrl', url)
    localStorage.setItem('username', username)
    await invoke('reconnect')
    await refreshMessages()
    setCurrentView('dashboard')
  }, [refreshMessages])

  // Keep the interval below able to read the latest view without recreating the initializer.
  useEffect(() => { currentViewRef.current = currentView }, [currentView])

  // ── Status Polling + Tray Update ──
  useEffect(() => {
    if (currentView !== 'dashboard') return
    let wasConnected = false; let dialogShown = false
    let lastTrayKey = ''
    const timer = setInterval(async () => {
      try {
        const state = await invoke('get_poll_state')
        if (state.error) {
          setConnStatus(prev => prev.text === state.error && !prev.connected ? prev : { text: state.error, connected: false, mode: state.mode })
          const trayKey = `0|${state.mode || ''}|${state.error}`
          if (trayKey !== lastTrayKey) {
            lastTrayKey = trayKey
            invoke('update_tray_status', { connected: false, mode: state.mode, error: state.error })
          }
          if (wasConnected && !dialogShown) { setOfflineOpen(true); dialogShown = true }
        } else {
          wasConnected = true; dialogShown = false
          setOfflineOpen(false)
          setOfflineMode(false)
          const mode = state.mode || 'sse'
          const label = mode === 'sse' ? 'SSE' : mode === 'ws' ? 'WebSocket' : 'Poll'
          setConnStatus(prev => prev.text === label && prev.connected && prev.mode === mode ? prev : { text: label, connected: true, mode })
          const trayKey = `1|${mode}`
          if (trayKey !== lastTrayKey) {
            lastTrayKey = trayKey
            invoke('update_tray_status', { connected: true, mode, error: null })
          }
        }
      } catch {}
    }, STATUS_CHECK_INTERVAL_MS)
    return () => clearInterval(timer)
  }, [currentView])

  // ── Refresh on mount + listen ──
  useEffect(() => {
    const init = async () => {
      try {
        const cfg = await invoke('get_config')
        if (cfg?.client?.uuid) setClientUuid(cfg.client.uuid)
        if (cfg?.server?.hasJwt) { await refreshMessages(); setCurrentView('dashboard'); return }
        if (cfg?.server?.url) { /* pre-fill connect form */ }
      } catch {}
      setCurrentView('connect')
    }
    init()
    let disposed = false
    let unlisten: (() => void) | null = null
    listen<MessageAddedEvent>('message-added', event => {
      appendMessage(event.payload.message, event.payload.revision)
    }).then(fn => {
      if (disposed) fn()
      else unlisten = fn
    })
    const refreshTimer = setInterval(async () => {
      if (currentViewRef.current !== 'dashboard') return
      try {
        const revision = await invoke('get_messages_revision')
        if (revision !== syncRevisionRef.current) await refreshMessages()
      } catch {}
    }, REFRESH_INTERVAL_MS)
    return () => {
      disposed = true
      if (unlisten) unlisten()
      clearInterval(refreshTimer)
    }
  }, [appendMessage, refreshMessages])

  // ── Keyboard shortcuts ──
  useEffect(() => {
    const handler = (e: KeyboardEvent) => {
      if (e.key !== 'Escape') return
      if (deleteModalOpen) { setDeleteModalOpen(false); return }
      if (composeOpen) { setComposeOpen(false); return }
      if (quickSendOpen) { setQuickSendOpen(false); return }
      if (offlineOpen) { setOfflineOpen(false); setOfflineMode(true); return }
      if (detailMsg) { setDetailMsg(null); return }
      if (settingsOpen) { setSettingsOpen(false); return }
    }
    document.addEventListener('keydown', handler)
    return () => document.removeEventListener('keydown', handler)
  }, [deleteModalOpen, composeOpen, quickSendOpen, offlineOpen, detailMsg, settingsOpen])

  // ── Expose global functions for tray menu ──
  useEffect(() => {
    (window as any).__reconnect = async () => {
      try { await invoke('reconnect'); refreshMessages() } catch {}
    }
    return () => { delete (window as any).__reconnect }
  }, [refreshMessages])

  return {
    // i18n
    lang, T, setLang,
    // Theme
    theme, colorScheme, setTheme, setColorScheme, colorSchemes: COLOR_SCHEMES,
    // Font
    fontSize, fontFamily, setFontSize, setFontFamily, fontSizes: FONT_SIZES, fontFamilies: FONT_FAMILIES,
    // Toast
    toast, showToast,
    // View
    currentView, setCurrentView, viewMode, setViewMode, toggleViewMode, offlineMode,
    // Messages
    allMessages, unreadCount, currentFilter, searchQuery, showSearch, selectedIds, selectMode, lastDeleted, newMsgIds,
    detailMsg, topicDetailKey,
    setCurrentFilter, setSearchQuery, setShowSearch, setSelectedIds, setSelectMode, setDetailMsg, setTopicDetailKey,
    // Actions
    refreshMessages, loadMessageBodies, openDetail, markAsRead, toggleFlag, deleteWithUndo, undoDelete, markAllRead, clearAll, deleteSelected, deleteTopic, clearTopicMessages,
    // Helpers
    escHtml, formatRelativeTime, parseTags, parseAttachment, getFilteredMessages, groupMessagesByTopic,
    // Constants
    MSG_HEIGHT, fontScale,
    // Modals
    settingsOpen, setSettingsOpen, composeOpen, setComposeOpen, quickSendOpen, setQuickSendOpen,
    offlineOpen, setOfflineOpen, deleteModalOpen, setDeleteModalOpen, deleteModalText, deleteModalCallback,
    errorDetailOpen, setErrorDetailOpen,
    showDeleteConfirm,
    // Connection
    connStatus, handleConnect,
    // Client
    clientUuid,
    // DND
    dndActive, toggleDnd,
    // Tauri
    invoke,
  }
}
