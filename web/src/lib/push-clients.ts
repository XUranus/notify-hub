import { Monitor, Smartphone, Tablet } from 'lucide-react'
import type { LucideIcon } from 'lucide-react'
import { toDate } from '@/lib/utils'

export interface PushClient {
  id: string
  uuid: string
  name: string | null
  os: string
  arch: string | null
  desktop: string | null
  appVersion: string | null
  deviceType: 'phone' | 'tablet' | 'desktop' | 'unknown' | null
  connectionMode: string | null  // 'sse' | 'ws' | 'poll' | null
  lastSeenAt: string | null
  registeredAt: string
}

export const osIcons: Record<string, LucideIcon> = {
  linux: Monitor,
  windows: Monitor,
  macos: Monitor,
  android: Smartphone,
}

// The reported form factor wins over the OS: an Android tablet and an Android phone share an
// OS but not a silhouette. Clients that predate the form-factor report fall back to the OS icon.
export function pushClientIcon(client: Pick<PushClient, 'os' | 'deviceType'>): LucideIcon {
  switch (client.deviceType) {
    case 'tablet': return Tablet
    case 'phone': return Smartphone
    case 'desktop': return Monitor
    default: return osIcons[client.os] || Monitor
  }
}

export const osLabels: Record<string, string> = {
  linux: 'Linux',
  windows: 'Windows',
  macos: 'macOS',
  android: 'Android',
}

export function isOnline(lastSeenAt: string | null): boolean {
  if (!lastSeenAt) return false
  return Date.now() - toDate(lastSeenAt).getTime() < 5 * 60 * 1000
}
