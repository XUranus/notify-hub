import { useState, useEffect, useCallback, useMemo, memo } from 'react'
import { api } from '../lib/tauri'
import { LANGUAGES } from '../lib/i18n'

/** Replace /home/user or $HOME prefix with ~ */
function shortenPath(p: string): string {
  if (!p) return p
  // Replace $HOME prefix
  if (p.startsWith('$HOME/')) return '~/' + p.slice(6)
  if (p === '$HOME') return '~'
  // Replace /home/username or /root prefix
  const m = p.match(/^\/home\/[^/]+/)
  if (m) return '~' + p.slice(m[0].length)
  if (p.startsWith('/root/')) return '~/' + p.slice(6)
  if (p === '/root') return '~'
  return p
}

const FontOptions = memo(function FontOptions({ fontFamilies, systemFonts }: {
  fontFamilies: { label: string; value: string }[]
  systemFonts: string[]
}) {
  return (
    <>
      {fontFamilies.map((f) => <option key={f.value} value={f.value}>{f.label}</option>)}
      {systemFonts.length > 0 && <option disabled>──────────</option>}
      {systemFonts.map((f) => <option key={f} value={`"${f}"`}>{f}</option>)}
    </>
  )
})

type SettingsTab = 'server' | 'settings' | 'data' | 'about'

interface Props { app: any }

export function SettingsModal({ app }: Props) {
  const { T, lang, setLang, theme, setTheme, colorScheme, setColorScheme, colorSchemes, fontSize, fontFamily, setFontSize, setFontFamily, fontSizes, fontFamilies, showToast, invoke } = app
  const [tab, setTab] = useState<SettingsTab>('server')
  const [visitedTabs, setVisitedTabs] = useState<Record<SettingsTab, boolean>>({ server: true, settings: false, data: false, about: false })
  const [cfg, setCfg] = useState<any>(null)
  const [sysInfo, setSysInfo] = useState<any>(null)
  const [appInfo, setAppInfo] = useState<any>(null)
  const [clientName, setClientName] = useState('')
  const [autostart, setAutostart] = useState(false)
  const [autoDownload, setAutoDownload] = useState(false)
  const [connectionMode, setConnectionMode] = useState('sse')
  const [modeSwitching, setModeSwitching] = useState(false)
  const [logLevel, setLogLevel] = useState('info')
  const [logRetention, setLogRetention] = useState(30)
  const [logFilePath, setLogFilePath] = useState('')
  const [systemFonts, setSystemFonts] = useState<string[]>([])
  const [fontsLoaded, setFontsLoaded] = useState(false)
  const [dndUntil, setDndUntil] = useState(0)

  const loadSettings = useCallback(async () => {
    try {
      const snapshot = await invoke('get_settings_snapshot')
      if (!snapshot) return
      if (snapshot.config) {
        setCfg(snapshot.config)
        setClientName(snapshot.config.client?.name || '')
        setAutostart(!!snapshot.config.autostart)
        setAutoDownload(!!snapshot.config.auto_download_images)
      }
      if (snapshot.system_info) setSysInfo(snapshot.system_info)
      if (snapshot.app_info) setAppInfo(snapshot.app_info)
      setConnectionMode(snapshot.connection_mode || snapshot.config?.connection_mode || 'sse')
      const ls = snapshot.log_settings
      if (ls) {
        setLogLevel(ls.level || 'info')
        setLogRetention(ls.retentionDays || 30)
        setLogFilePath(ls.logPath || '')
      }
      setDndUntil(snapshot.dnd_until ?? snapshot.config?.dnd_until ?? 0)
    } catch {}
  }, [invoke])

  useEffect(() => { if (app.settingsOpen) loadSettings() }, [app.settingsOpen, loadSettings])

  useEffect(() => {
    if (!app.settingsOpen) {
      setVisitedTabs({ server: tab === 'server', settings: tab === 'settings', data: tab === 'data', about: tab === 'about' })
    }
  }, [app.settingsOpen, tab])

  useEffect(() => {
    if (!app.settingsOpen || tab !== 'settings' || fontsLoaded) return
    let cancelled = false
    api.getSystemFonts()
      .then(fonts => {
        if (!cancelled) { setSystemFonts(fonts || []); setFontsLoaded(true) }
      })
      .catch(() => { if (!cancelled) setFontsLoaded(true) })
    return () => { cancelled = true }
  }, [app.settingsOpen, tab, fontsLoaded])

  const flaggedCount = useMemo(
    () => app.allMessages.reduce((count: number, m: any) => count + (m.flagged ? 1 : 0), 0),
    [app.allMessages],
  )

  const selectTab = (next: SettingsTab) => {
    if (next === tab) return
    setTab(next)
    setVisitedTabs(prev => (prev[next] ? prev : { ...prev, [next]: true }))
  }

  if (!app.settingsOpen) return null

  const schemeColors: Record<string, string> = {
    purple: '#5b21b6', blue: '#1565c0', teal: '#00796b',
    green: '#2e7d32', orange: '#e65100', rose: '#ad1457',
  }
  const schemeLabels: Record<string, string> = {
    purple: T.schemePurple, blue: T.schemeBlue, teal: T.schemeTeal,
    green: T.schemeGreen, orange: T.schemeOrange, rose: T.schemeRose,
  }

  const toggleAutostart = async (e: React.ChangeEvent<HTMLInputElement>) => {
    setAutostart(e.target.checked)
    try { await invoke('set_autostart', { enabled: e.target.checked }) } catch { setAutostart(!e.target.checked) }
  }

  const toggleAutoDownload = async (e: React.ChangeEvent<HTMLInputElement>) => {
    setAutoDownload(e.target.checked)
    try { await invoke('set_auto_download_images', { enabled: e.target.checked }) } catch { setAutoDownload(!e.target.checked) }
  }

  const handleLogout = async () => {
    if (!confirm(`${T.logout}?`)) return
    try { await invoke('logout'); app.setSettingsOpen(false); window.location.reload() } catch (e) { showToast(`${T.error}: ${e}`, 'error') }
  }

  const handleSaveName = async () => {
    try { await invoke('update_client_name', { name: clientName }); showToast(T.saved, 'success') } catch (e) { showToast(`${T.error}: ${e}`, 'error') }
  }

  const handleBackup = async () => {
    try {
      const json = await invoke('backup_messages_json')
      const { save } = await import('@tauri-apps/plugin-dialog')
      const fp = await save({ defaultPath: 'notifyhub-backup.json', filters: [{ name: 'JSON', extensions: ['json'] }] })
      if (fp) { const { writeTextFile } = await import('@tauri-apps/plugin-fs'); await writeTextFile(fp, json); showToast(T.backupSuccess, 'success') }
    } catch (e) { showToast(`${T.error}: ${e}`, 'error') }
  }

  const handleRestore = async () => {
    if (!confirm(T.restoreConfirm)) return
    try {
      const { open } = await import('@tauri-apps/plugin-dialog')
      const fp = await open({ filters: [{ name: 'JSON', extensions: ['json'] }], multiple: false })
      if (fp) {
        const { readTextFile } = await import('@tauri-apps/plugin-fs')
        const text = await readTextFile(fp as string)
        const count = await invoke('restore_messages_json', { json: text })
        showToast(T.restoreSuccess.replace('{count}', String(count)), 'success')
        app.refreshMessages()
      }
    } catch (e) { showToast(`${T.restoreFailed}: ${e}`, 'error') }
  }

  const handleExport = async (fmt: 'csv' | 'xml' | 'json') => {
    try {
      const fn = fmt === 'csv' ? 'export_messages_csv' : fmt === 'xml' ? 'export_messages_xml' : 'export_messages_json'
      const data = await invoke(fn)
      const { save } = await import('@tauri-apps/plugin-dialog')
      const fp = await save({ defaultPath: `messages.${fmt}`, filters: [{ name: fmt.toUpperCase(), extensions: [fmt] }] })
      if (fp) { const { writeTextFile } = await import('@tauri-apps/plugin-fs'); await writeTextFile(fp, data); showToast(T.exportSuccess.replace('{format}', fmt.toUpperCase()), 'success') }
    } catch (e) { showToast(`${T.error}: ${e}`, 'error') }
  }

  const handleTestSend = async () => {
    try { if (!cfg) return; await invoke('send_message', { channel: 'push', to: cfg.client.uuid, subject: 'Test', body: 'Hello from Tools' }); showToast(T.composeSent, 'success') } catch (e) { showToast(`${T.error}: ${e}`, 'error') }
  }

  return (
    <div className="modal-overlay open" id="configModal" onClick={() => app.setSettingsOpen(false)}>
      <div className="modal settings-modal" onClick={e => e.stopPropagation()}>
        <div className="modal-header">
          <h3 id="t-edit-config">{T.settings}</h3>
          <button className="modal-close" id="modalCloseBtn" onClick={() => app.setSettingsOpen(false)}>
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg>
          </button>
        </div>
        <div className="tabs">
          <button className={`tab ${tab === 'server' ? 'active' : ''}`} onClick={() => selectTab('server')}>{T.tabServer}</button>
          <button className={`tab ${tab === 'settings' ? 'active' : ''}`} onClick={() => selectTab('settings')}>{T.tabSettings || 'Settings'}</button>
          <button className={`tab ${tab === 'data' ? 'active' : ''}`} onClick={() => selectTab('data')}>{T.tabData}</button>
          <button className={`tab ${tab === 'about' ? 'active' : ''}`} onClick={() => selectTab('about')}>{T.about}</button>
        </div>

        {/* ── Server Tab ── */}
        {visitedTabs.server && (
          <div className={`tab-pane ${tab === 'server' ? 'active' : ''}`}>
            <div className="modal-body">
              <div className="info-list">
                <div className="info-row"><span className="info-label">URL</span><span className="info-value mono">{cfg?.server?.url || '—'}</span></div>
                <div className="info-row"><span className="info-label">{T.username}</span><span className="info-value">{cfg?.server?.username || '—'}</span></div>
                <div className="info-row"><span className="info-label">{T.name}</span><input type="text" placeholder="My Desktop" value={clientName} onChange={e => setClientName(e.target.value)} style={{ minWidth: '120px', maxWidth: '180px', flex: 1, padding: '6px 12px', border: '1px solid var(--outline-variant)', borderRadius: '12px', fontSize: '0.9286rem', color: 'var(--text)', background: 'var(--input-bg)', fontFamily: 'inherit' }} /></div>
              </div>
              <div className="appearance-row" style={{ marginTop: '12px' }}>
                <label className="appearance-label">{T.connectionMode}</label>
                <select className="appearance-select" value={connectionMode} disabled={modeSwitching} onChange={async e => {
                  const newMode = e.target.value
                  if (newMode === connectionMode) return
                  setConnectionMode(newMode)
                  setModeSwitching(true)
                  try {
                    await invoke('set_connection_mode', { mode: newMode })
                  } catch (err) {
                    console.error('Failed to switch mode:', err)
                  } finally {
                    setModeSwitching(false)
                  }
                }}>
                  <option value="sse">SSE (Server-Sent Events)</option>
                  <option value="ws">WebSocket</option>
                  <option value="poll">Polling (5s interval)</option>
                </select>
                {modeSwitching && (
                  <span style={{
                    display: 'inline-flex', alignItems: 'center', gap: '6px',
                    marginLeft: '8px', fontSize: '0.8571rem', color: 'var(--text-secondary, #888)'
                  }}>
                    <svg width="14" height="14" viewBox="0 0 24 24" style={{ animation: 'spin 1s linear infinite' }}>
                      <circle cx="12" cy="12" r="10" fill="none" stroke="currentColor" strokeWidth="2" strokeDasharray="31.4" strokeDashoffset="10" />
                    </svg>
                    {T.connecting || 'Connecting...'}
                  </span>
                )}
              </div>
            </div>
            <div className="modal-footer">
              <button className="btn-cancel" onClick={() => app.setSettingsOpen(false)}>{T.cancel}</button>
              <button className="btn-save" onClick={handleSaveName}>{T.saveDeviceBtn}</button>
            </div>
            <div style={{ padding: '0 20px 16px', display: 'flex', justifyContent: 'center' }}>
              <button className="btn-cancel" style={{ color: 'var(--err,#ef4444)', borderColor: 'var(--err,#ef4444)', fontSize: '0.9286rem' }} onClick={handleLogout}>{T.logout}</button>
            </div>
          </div>
        )}

        {/* ── Settings Tab ── */}
        {visitedTabs.settings && (
          <div className={`tab-pane ${tab === 'settings' ? 'active' : ''}`}>
            <div className="modal-body">
              <div className="detail-section-title" style={{ marginBottom: '10px' }}>{T.behavior || 'Behavior'}</div>
              <div className="autostart-row">
                <label className="toggle-label">{T.autostart}</label>
                <label className="toggle"><input type="checkbox" checked={autostart} onChange={toggleAutostart} /><span className="toggle-slider"></span></label>
              </div>
              <div className="autostart-row">
                <label className="toggle-label">{T.autoDownloadImages}</label>
                <label className="toggle"><input type="checkbox" checked={autoDownload} onChange={toggleAutoDownload} /><span className="toggle-slider"></span></label>
              </div>

              <hr className="section-divider" />
              <div className="detail-section-title" style={{ marginBottom: '10px' }}>{T.dnd}</div>
              <div className="appearance-row">
                <label className="appearance-label">{T.dnd}</label>
                <select className="appearance-select" value={dndUntil === 0 ? 'off' : dndUntil === -1 ? 'forever' : dndUntil.toString()} onChange={async e => {
                  const v = e.target.value
                  let until = 0
                  const now = Date.now()
                  if (v === '1h') until = now + 3600000
                  else if (v === '3h') until = now + 10800000
                  else if (v === '8h') until = now + 28800000
                  else if (v === 'forever') until = -1
                  else until = 0
                  setDndUntil(until)
                  try { await invoke('set_dnd', { until }) } catch {}
                }}>
                  <option value="off">{T.dndOff}</option>
                  <option value="1h">{T.dnd1h}</option>
                  <option value="3h">{T.dnd3h}</option>
                  <option value="8h">{T.dnd8h}</option>
                  <option value="forever">{T.dndForever}</option>
                </select>
              </div>

              <hr className="section-divider" />
              <div className="detail-section-title" style={{ marginBottom: '10px' }}>{T.appearance || 'Appearance'}</div>
              <div className="appearance-row">
                <label className="appearance-label">{T.language}</label>
                <select className="appearance-select" value={lang} onChange={e => setLang(e.target.value as any)}>
                  {LANGUAGES.map(l => <option key={l.value} value={l.value}>{l.label}</option>)}
                </select>
              </div>
              <div className="appearance-row">
                <label className="appearance-label">{T.theme}</label>
                <select className="appearance-select" value={theme} onChange={e => setTheme(e.target.value)}>
                  <option value="system">{T.themeSystem}</option><option value="light">{T.themeLight}</option><option value="dark">{T.themeDark}</option>
                </select>
              </div>
              <div className="appearance-row">
                <label className="appearance-label">{T.colorScheme}</label>
                <div className="color-swatches">
                  {colorSchemes.map((s: string) => (
                    <button key={s} className={`color-swatch ${colorScheme === s ? 'active' : ''}`} style={{ background: schemeColors[s] }} title={schemeLabels[s]} onClick={() => setColorScheme(s)} />
                  ))}
                </div>
              </div>
              <div className="appearance-row">
                <label className="appearance-label">{T.fontSize || 'Font Size'}</label>
                <select className="appearance-select" value={fontSize} onChange={e => setFontSize(e.target.value)}>
                  {fontSizes.map((s: string) => <option key={s} value={s}>{s}px</option>)}
                </select>
              </div>
              <div className="appearance-row">
                <label className="appearance-label">{T.fontFamily || 'Font'}</label>
                <select className="appearance-select" value={fontFamily} onChange={e => setFontFamily(e.target.value)}>
                  <FontOptions fontFamilies={fontFamilies} systemFonts={systemFonts} />
                </select>
              </div>

              <hr className="section-divider" />
              <div className="detail-section-title" style={{ marginBottom: '10px' }}>Logging</div>
              <div className="appearance-row">
                <label className="appearance-label">{T.logLevel}</label>
                <select className="appearance-select" value={logLevel} onChange={async e => {
                  setLogLevel(e.target.value)
                  try { await invoke('set_log_level', { level: e.target.value }) } catch { /* revert handled by reload */ }
                }}>
                  <option value="error">ERROR</option>
                  <option value="info">INFO</option>
                  <option value="debug">DEBUG</option>
                </select>
              </div>
              <div className="appearance-row">
                <label className="appearance-label">{T.logRetention}</label>
                <select className="appearance-select" value={logRetention} onChange={async e => {
                  const days = Number(e.target.value)
                  setLogRetention(days)
                  try { await invoke('set_log_retention', { days }) } catch {}
                }}>
                  <option value="7">{T.logRetentionWeek}</option>
                  <option value="30">{T.logRetentionMonth}</option>
                  <option value="365">{T.logRetentionYear}</option>
                </select>
              </div>
            </div>
          </div>
        )}

        {/* ── Data Tab ── */}
        {visitedTabs.data && (
          <div className={`tab-pane ${tab === 'data' ? 'active' : ''}`}>
            <div className="modal-body">
              <div className="data-tab">
                <div className="data-summary">
                  <div className="data-stat">
                    <span className="data-stat-value">{app.allMessages.length}</span>
                    <span className="data-stat-label">{T.messages}</span>
                  </div>
                  <div className="data-stat">
                    <span className="data-stat-value">{app.unreadCount}</span>
                    <span className="data-stat-label">{T.filterUnread}</span>
                  </div>
                  <div className="data-stat">
                    <span className="data-stat-value">{flaggedCount}</span>
                    <span className="data-stat-label">{T.filterFlagged}</span>
                  </div>
                </div>

                <div className="data-section-card">
                  <div className="data-section-head">
                    <div className="data-section-icon">
                      <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><ellipse cx="12" cy="5" rx="9" ry="3"/><path d="M3 5v14c0 1.66 4.03 3 9 3s9-1.34 9-3V5"/><path d="M3 12c0 1.66 4.03 3 9 3s9-1.34 9-3"/></svg>
                    </div>
                    <div className="data-section-copy">
                      <div className="data-section-title">{T.backupRestore}</div>
                      <div className="data-section-desc">{T.backupRestoreDesc}</div>
                    </div>
                  </div>
                  <div className="data-action-grid">
                    <button type="button" className="data-action-btn accent" onClick={handleBackup}>
                      <span className="data-action-icon">
                        <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" y1="3" x2="12" y2="15"/></svg>
                      </span>
                      <span className="data-action-copy">
                        <span className="data-action-title">{T.backup}</span>
                        <span className="data-action-sub">JSON</span>
                      </span>
                    </button>
                    <button type="button" className="data-action-btn success" onClick={handleRestore}>
                      <span className="data-action-icon">
                        <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>
                      </span>
                      <span className="data-action-copy">
                        <span className="data-action-title">{T.restore}</span>
                        <span className="data-action-sub">JSON</span>
                      </span>
                    </button>
                  </div>
                </div>

                <div className="data-section-card">
                  <div className="data-section-head">
                    <div className="data-section-icon export">
                      <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/><line x1="8" y1="13" x2="16" y2="13"/><line x1="8" y1="17" x2="16" y2="17"/></svg>
                    </div>
                    <div className="data-section-copy">
                      <div className="data-section-title">{T.export}</div>
                      <div className="data-section-desc">{T.exportDesc}</div>
                    </div>
                  </div>
                  <div className="data-export-grid">
                    {([
                      ['csv', T.exportCsvDesc],
                      ['xml', T.exportXmlDesc],
                      ['json', T.exportJsonDesc],
                    ] as const).map(([fmt, desc]) => (
                      <button key={fmt} type="button" className="data-export-btn" onClick={() => handleExport(fmt)}>
                        <span className="data-export-badge">{fmt.toUpperCase()}</span>
                        <span className="data-export-desc">{desc}</span>
                      </button>
                    ))}
                  </div>
                </div>
              </div>
            </div>
          </div>
        )}

        {/* ── About Tab ── */}
        {visitedTabs.about && (
          <div className={`tab-pane ${tab === 'about' ? 'active' : ''}`}>
            <div className="modal-body">
              <div className="info-list">
                <div className="info-row"><span className="info-label">UUID</span><span className="info-value mono" style={{ cursor: 'pointer', fontWeight: 600 }} onClick={() => { navigator.clipboard.writeText(cfg?.client?.uuid || ''); showToast(T.copied, 'success') }}>{cfg?.client?.uuid || '—'}</span></div>
                {sysInfo && <div className="info-row"><span className="info-label">{T.system}</span><span className="info-value">{sysInfo.os} / {sysInfo.arch} / {sysInfo.desktop_env}</span></div>}
                <div className="info-row"><span className="info-label">{T.messages}</span><span className="info-value">{app.allMessages.length}</span></div>
                {appInfo && <>
                  <div className="info-row"><span className="info-label">{T.appVersion}</span><span className="info-value">{appInfo.version}</span></div>
                  <div className="info-row"><span className="info-label">{T.configFile}</span><span className="info-value mono">{shortenPath(appInfo.config_path)}</span></div>
                  <div className="info-row"><span className="info-label">{T.messagesFile}</span><span className="info-value mono">{shortenPath(appInfo.messages_path)}</span></div>
                  {logFilePath && <div className="info-row"><span className="info-label">{T.logDir}</span><span className="info-value mono">{shortenPath(logFilePath.substring(0, logFilePath.lastIndexOf('/')))}</span></div>}
                </>}
              </div>
              <hr className="section-divider" />
              <div className="info-list">
                <button type="button" className="info-row link-row" onClick={() => invoke('open_external', { url: 'https://github.com/XUranus/notify-hub' }).catch((err: any) => showToast(`${T.error}: ${err}`, 'error'))}><span className="info-label">{T.aboutGithub}</span><span className="info-value" style={{ color: 'var(--accent)' }}>github.com/XUranus/notify-hub</span></button>
                <button type="button" className="info-row link-row" onClick={() => invoke('open_external', { url: 'https://xuranus.github.io/notify-hub' }).catch((err: any) => showToast(`${T.error}: ${err}`, 'error'))}><span className="info-label">{T.aboutDocs}</span><span className="info-value" style={{ color: 'var(--accent)' }}>xuranus.github.io/notify-hub</span></button>
                <button type="button" className="info-row link-row" onClick={() => invoke('open_external', { url: 'mailto:xuranus@foxmail.com' }).catch((err: any) => showToast(`${T.error}: ${err}`, 'error'))}><span className="info-label">{T.aboutEmail}</span><span className="info-value" style={{ color: 'var(--accent)' }}>xuranus@foxmail.com</span></button>
              </div>
            </div>
          </div>
        )}
      </div>
    </div>
  )
}
