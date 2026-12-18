import { useEffect, useState } from 'react'
import { DEFAULT_SERVER_URL } from '../lib/constants'
import { invoke } from '../lib/tauri'
import logoUrl from '../assets/logo.png'

interface Props {
  T: Record<string, string>
  onConnect: (url: string, username: string, password: string) => Promise<void>
  showToast: (text: string, type?: string) => void
}

export function ConnectView({ T, onConnect, showToast }: Props) {
  const initialUrl = localStorage.getItem('serverUrl') || ''
  const initialUsername = localStorage.getItem('username') || ''
  const [url, setUrl] = useState(initialUrl)
  const [username, setUsername] = useState(initialUsername)
  const [password, setPassword] = useState('')
  const [loading, setLoading] = useState(false)

  useEffect(() => {
    if (initialUrl && initialUsername) return
    invoke('get_config').then((cfg: any) => {
      if (!initialUrl && cfg?.server?.url) setUrl(cfg.server.url)
      if (!initialUsername && cfg?.server?.username) setUsername(cfg.server.username)
    }).catch(() => {})
  }, [])

  const handleConnect = async () => {
    if (loading || !url.trim() || !username.trim()) return
    setLoading(true)
    try { await onConnect(url, username, password) }
    catch (e) { showToast(`${T.error}: ${e}`, 'error') }
    finally { setLoading(false) }
  }

  const handleKeyDown = (e: React.KeyboardEvent) => {
    if (e.key === 'Enter' && !loading) handleConnect()
  }

  return (
    <div className="view active view-enter" id="viewConnect">
      <div className="login-shell">
        <div className="login-brand">
          <div className="login-logo-shell">
            <img src={logoUrl} alt="NotifyHub" className="login-logo" />
          </div>
          <div className="login-brand-copy">
            <h1>NotifyHub</h1>
            <p>{T.loginSubtitle || 'Self-hosted notification client'}</p>
          </div>
        </div>

        <div className={`login-card ${loading ? 'is-loading' : ''}`} aria-busy={loading}>
          <div className={`login-progress ${loading ? 'active' : ''}`} aria-hidden="true"><span /></div>
          <div className="login-card-head">
            <h2 id="t-server-config">{T.loginTitle || T.serverConfig}</h2>
          </div>

          <div className="login-form">
            <div className="login-field">
              <label htmlFor="c-url">URL</label>
              <div className="login-input-wrap">
                <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round"><circle cx="12" cy="12" r="9"/><path d="M3 12h18"/><path d="M12 3a14 14 0 0 1 0 18"/><path d="M12 3a14 14 0 0 0 0 18"/></svg>
                <input type="url" id="c-url" placeholder={DEFAULT_SERVER_URL} value={url} onChange={e => setUrl(e.target.value)} onKeyDown={handleKeyDown} disabled={loading} autoComplete="url" spellCheck={false} />
              </div>
            </div>
            <div className="login-field">
              <label htmlFor="c-username" id="t-username-label">{T.username}</label>
              <div className="login-input-wrap">
                <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round"><circle cx="12" cy="8" r="4"/><path d="M4 21a8 8 0 0 1 16 0"/></svg>
                <input type="text" id="c-username" placeholder="admin@example.com" value={username} onChange={e => setUsername(e.target.value)} onKeyDown={handleKeyDown} disabled={loading} autoComplete="username" spellCheck={false} />
              </div>
            </div>
            <div className="login-field">
              <label htmlFor="c-password" id="t-password-label">{T.password || 'Password'}</label>
              <div className="login-input-wrap">
                <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round"><rect x="4" y="10" width="16" height="11" rx="2"/><path d="M8 10V7a4 4 0 0 1 8 0v3"/></svg>
                <input type="password" id="c-password" value={password} onChange={e => setPassword(e.target.value)} onKeyDown={handleKeyDown} disabled={loading} autoComplete="current-password" />
              </div>
            </div>
          </div>

          <button className={`btn-primary login-submit ${loading ? 'is-loading' : ''}`} id="connectBtn" onClick={handleConnect} disabled={loading}>
            {loading ? (
              <span className="login-spinner" aria-hidden="true" />
            ) : (
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2"><path d="M5 12h14"/><path d="m12 5 7 7-7 7"/></svg>
            )}
            <span id="t-connect-btn">{loading ? T.connecting : T.connectBtn}</span>
          </button>
          <div className="login-status" id="connectStatus" role="status" aria-live="polite">
            {loading ? T.connecting : ''}
          </div>
        </div>
      </div>
    </div>
  )
}
