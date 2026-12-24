window.__ModuleLoader__.load({
  id: `@moss/notifications-client`,
  factory: require => {
    var module = { exports: {} }
    var exports = module.exports
    Object.defineProperty(exports, Symbol.toStringTag, { value: `Module` })

    const React = require('react')
    const { createElement: h, useEffect, useRef, useState } = React

    const API = '/portal/notifications/api'
    const POLL_INTERVAL_MS = 1000
    const POLL_LIMIT_MS = 60000
    const STATE_REFRESH_MS = 3000
    const PRESENCE_INTERVAL_MS = 5000

    const STATUS_TEXT = {
      OFF: '未开启',
      ENABLING: '开启中…',
      CONNECTED: '已开启',
      DENIED: '权限未授权',
      RECONNECTING: '重新连接中…',
      OFFLINE: '未连接',
      UNSUPPORTED: '不支持',
    }

    const STATUS_DESC = {
      OFF: '开启后，锁屏或切到后台时，主会话或项目会话完成会提醒你。',
      ENABLING: '正在请求通知权限并绑定本机。如系统弹出提示，请选择“允许”或“打开”。',
      CONNECTED: '后台通知服务运行中。锁屏或切到后台时，主会话或项目会话完成会提醒你。',
      DENIED: '通知权限未授权，无法弹出完成通知。请在系统设置中允许 Moss 通知后重试。',
      RECONNECTING: '后台连接已断开，正在自动重连；期间完成的会话会在恢复后补发通知。',
      OFFLINE: '后台通知服务没有运行。请重新开启通知服务；如果仍无法恢复，请检查电池设置。',
      UNSUPPORTED: '完成通知需要在最新版 Moss Android App 中开启。',
    }

    const POWER_TIPS = [
      '部分系统会限制后台应用。将 Moss 设为允许后台运行，有助于锁屏后及时收到通知。',
      '小米：设置 → 应用设置 → 应用管理 → Moss → 自启动（允许），省电策略（无限制）',
      'OPPO：设置 → 电池 → 应用耗电管理 → Moss → 允许后台运行',
      'vivo / iQOO：设置 → 电池 → 后台耗电管理 → Moss → 允许后台耗电；设置 → 通知与状态栏 → 应用通知管理 → Moss → 开启熄屏通知、锁屏通知、悬浮通知（及声音/振动）',
      '华为：设置 → 应用 → 应用启动管理 → Moss → 关闭自动管理，允许自启动、关联启动和后台活动',
      '不同系统版本的菜单名称可能略有差异。',
    ]

    async function api(path, options = {}) {
      const response = await fetch(`${API}${path}`, {
        credentials: 'same-origin',
        ...options,
        headers: {
          Accept: 'application/json',
          ...(options.body === undefined ? {} : { 'Content-Type': 'application/json' }),
          ...(options.headers ?? {}),
        },
      })
      let body = null
      try {
        body = await response.json()
      } catch {
        body = null
      }
      if (!response.ok) {
        const code = body && typeof body.error === 'string' ? body.error : 'E_FAILED'
        throw new Error(code)
      }
      return body
    }

    const CLAIM_KEY = 'moss-notifications-pairing-claim'

    function readPairingClaim() {
      if (typeof window === 'undefined') return null
      try {
        if (!window.localStorage) return null
        const raw = window.localStorage.getItem(CLAIM_KEY)
        if (!raw) return null
        const value = JSON.parse(raw)
        if (!value || typeof value.pairingId !== 'string'
            || typeof value.code !== 'string' || value.code === '') return null
        return value
      } catch {
        return null
      }
    }

    function savePairingClaim(pairing) {
      if (typeof window === 'undefined') return
      if (!pairing || typeof pairing.pairingId !== 'string'
          || typeof pairing.code !== 'string' || pairing.code === '') return
      try {
        if (!window.localStorage) return
        window.localStorage.setItem(CLAIM_KEY, JSON.stringify({
          pairingId: pairing.pairingId,
          code: pairing.code,
          expiresAt: pairing.expiresAt,
          intentUri: pairing.intentUri,
        }))
      } catch {
        // 无 localStorage 时仅保留页面内状态。
      }
    }

    function clearPairingClaim() {
      if (typeof window === 'undefined') return
      try {
        if (!window.localStorage) return
        window.localStorage.removeItem(CLAIM_KEY)
      } catch {
        // ignore
      }
    }

    function relativeTime(value) {
      if (typeof value !== 'string' || value === '') return '—'
      const at = Date.parse(value)
      if (!Number.isFinite(at)) return '—'
      const seconds = Math.max(0, Math.floor((Date.now() - at) / 1000))
      if (seconds < 60) return '刚刚'
      const minutes = Math.floor(seconds / 60)
      if (minutes < 60) return `${minutes} 分钟前`
      const hours = Math.floor(minutes / 60)
      if (hours < 24) return `${hours} 小时前`
      return `${Math.floor(hours / 24)} 天前`
    }

    function localStatusOf(state, standalone = true) {
      if (!state || state.supported === false || !standalone) return 'UNSUPPORTED'
      const local = state.localDevice
      if (!local) return 'OFF'
      switch (local.status) {
        case 'CONNECTED': return 'CONNECTED'
        case 'RECONNECTING': return 'RECONNECTING'
        case 'PERMISSION_DENIED': return 'DENIED'
        default: return 'OFFLINE'
      }
    }

    function deviceStatusText(device) {
      if (!device) return ''
      if (device.status === 'CONNECTED') return '已连接'
      if (device.status === 'RECONNECTING') return '重新连接中…'
      if (device.status === 'PERMISSION_DENIED') return '权限未授权'
      return `上次连接 ${relativeTime(device.lastSeenAt ?? device.lastDisconnectedAt)}`
    }

    function NotificationsSection() {
      const [loading, setLoading] = useState(true)
      const [loadError, setLoadError] = useState(false)
      const [state, setState] = useState(null)
      const [devices, setDevices] = useState([])
      const [devicesLoading, setDevicesLoading] = useState(true)
      const [devicesError, setDevicesError] = useState(false)
      const [pairing, setPairing] = useState(null)
      const [enabling, setEnabling] = useState(false)
      const [deniedPairing, setDeniedPairing] = useState(false)
      const [busy, setBusy] = useState(null)
      const [notice, setNotice] = useState(null)
      const [deviceError, setDeviceError] = useState(null)
      const [closeConfirm, setCloseConfirm] = useState(false)
      const [unbindConfirm, setUnbindConfirm] = useState(null)
      const [powerOpen, setPowerOpen] = useState(false)
      const mounted = useRef(true)
      const devicesLoaded = useRef(false)
      const enablingRef = useRef(false)
      const busyRef = useRef(null)
      const syncingClaim = useRef(null)
      const hasState = useRef(false)
      const stateSeq = useRef(0)
      const devicesSeq = useRef(0)
      const pollTimer = useRef(null)
      const pollLimitTimer = useRef(null)
      const pollAbort = useRef(null)
      const pollToken = useRef(0)
      const pairingRequest = useRef(0)
      const localPresent = useRef(false)
      enablingRef.current = enabling
      busyRef.current = busy

      function dispatchNotificationsChanged() {
        if (typeof window !== 'undefined'
            && typeof window.dispatchEvent === 'function'
            && typeof Event === 'function') {
          window.dispatchEvent(new Event('moss-notifications-changed'))
        }
      }

      function stopPolling() {
        if (pollTimer.current !== null) {
          clearInterval(pollTimer.current)
          pollTimer.current = null
        }
        if (pollLimitTimer.current !== null) {
          clearTimeout(pollLimitTimer.current)
          pollLimitTimer.current = null
        }
        if (pollAbort.current !== null) {
          pollAbort.current.abort()
          pollAbort.current = null
        }
        pollToken.current += 1
      }

      async function createPairing() {
        const request = ++pairingRequest.current
        try {
          const value = await api('/pairings', { method: 'POST' })
          if (!mounted.current || request !== pairingRequest.current) return null
          setPairing(value)
          savePairingClaim(value)
          return value
        } catch {
          if (mounted.current && request === pairingRequest.current) {
            setPairing(null)
          }
          return null
        }
      }

      function applyState(value) {
        hasState.current = true
        setState(value)
        setLoadError(false)
        const present = Boolean(value?.localDevice)
        if (present && !localPresent.current) dispatchNotificationsChanged()
        localPresent.current = present
        if (value?.localDevice) setDeniedPairing(false)
      }

      async function syncPairingClaim() {
        const claim = readPairingClaim()
        if (!claim || syncingClaim.current === claim.pairingId) return false
        syncingClaim.current = claim.pairingId
        try {
          const value = await api(`/pairings/${encodeURIComponent(claim.pairingId)}`, {
            headers: { 'X-Moss-Pairing-Code': claim.code },
          })
          if (!mounted.current) return false
          if (value?.status === 'PAIRED' && value?.device) {
            clearPairingClaim()
            setPairing(null)
            setDeniedPairing(false)
            return true
          }
          if (value?.status === 'PAIRED') {
            clearPairingClaim()
            setPairing(null)
            setDeniedPairing(false)
            return false
          }
          if (value?.status === 'DENIED') {
            setPairing(claim)
            setDeniedPairing(true)
            return false
          }
          if (value?.status === 'PENDING') {
            setPairing(claim)
            setDeniedPairing(false)
            return false
          }
          if (value?.status === 'EXPIRED') {
            clearPairingClaim()
            setPairing(null)
            setDeniedPairing(false)
            return false
          }
          return false
        } catch (error) {
          if (mounted.current && error instanceof Error
              && (error.message === 'E_PAIRING_NOT_FOUND'
                  || error.message === 'E_FORBIDDEN')) {
            clearPairingClaim()
            setPairing(null)
            setDeniedPairing(false)
          }
          return false
        } finally {
          if (syncingClaim.current === claim.pairingId) syncingClaim.current = null
        }
      }

      async function refreshState({ silent = false } = {}) {
        const seq = ++stateSeq.current
        if (!silent) {
          setLoading(true)
          setLoadError(false)
        }
        try {
          const value = await api('/state')
          if (!mounted.current || seq !== stateSeq.current) return null
          if (value?.localDevice) {
            clearPairingClaim()
            applyState(value)
            return value
          }
          applyState(value)
          const claimed = await syncPairingClaim()
          if (!mounted.current || seq !== stateSeq.current) return null
          if (claimed) {
            const next = await api('/state')
            if (!mounted.current || seq !== stateSeq.current) return null
            clearPairingClaim()
            applyState(next)
            return next
          }
          return value
        } catch (error) {
          if (!mounted.current || seq !== stateSeq.current) return null
          if (error instanceof Error && error.message === 'E_NOTIFICATIONS_UNSUPPORTED') {
            applyState({ supported: false, localDevice: null, actions: {} })
            return null
          }
          if (!silent || !hasState.current) setLoadError(true)
          return null
        } finally {
          if (mounted.current && seq === stateSeq.current) setLoading(false)
        }
      }

      async function refreshDevices({ silent = false } = {}) {
        const seq = ++devicesSeq.current
        if (!silent) {
          setDevicesLoading(true)
          setDevicesError(false)
        }
        try {
          const value = await api('/devices')
          if (!mounted.current || seq !== devicesSeq.current) return false
          setDevices(Array.isArray(value?.devices) ? value.devices : [])
          setDevicesError(false)
          devicesLoaded.current = true
          return true
        } catch {
          if (!mounted.current || seq !== devicesSeq.current) return false
          if (!silent || !devicesLoaded.current) setDevicesError(true)
          return false
        } finally {
          if (mounted.current && seq === devicesSeq.current) {
            setDevicesLoading(false)
          }
        }
      }

      async function ensurePairing() {
        if (readPairingClaim()) {
          const claimed = await syncPairingClaim()
          if (claimed) {
            await refreshState()
            return
          }
          if (readPairingClaim()) return
        }
        void createPairing()
      }

      function failEnable() {
        stopPolling()
        clearPairingClaim()
        setEnabling(false)
        setDeniedPairing(false)
        setNotice({ kind: 'error', message: '开启失败，请重试。' })
        setPairing(null)
        void createPairing()
      }

      function pollPairing(pairingId, pairingCode) {
        stopPolling()
        const token = ++pollToken.current
        let inFlight = false
        async function tick() {
          if (token !== pollToken.current || inFlight) return
          if (!mounted.current) return
          inFlight = true
          const controller = typeof AbortController === 'function'
            ? new AbortController() : null
          pollAbort.current = controller
          try {
            const value = await api(`/pairings/${encodeURIComponent(pairingId)}`, {
              headers: { 'X-Moss-Pairing-Code': pairingCode },
              ...(controller === null ? {} : { signal: controller.signal }),
            })
            if (token !== pollToken.current || !mounted.current) return
            if (value?.status === 'PAIRED' && value?.device) {
              stopPolling()
              clearPairingClaim()
              setEnabling(false)
              setDeniedPairing(false)
              setNotice(null)
              setPairing(null)
              await refreshState()
              await refreshDevices({ silent: true })
              dispatchNotificationsChanged()
              return
            }
            if (value?.status === 'PAIRED') {
              failEnable()
              return
            }
            if (value?.status === 'DENIED') {
              stopPolling()
              setEnabling(false)
              setDeniedPairing(true)
              setNotice(null)
              return
            }
            if (value?.status === 'EXPIRED') {
              failEnable()
              return
            }
          } catch (error) {
            if (error instanceof Error
                && (error.message === 'E_PAIRING_NOT_FOUND'
                    || error.message === 'E_FORBIDDEN'
                    || error.message === 'E_PAIRING_EXPIRED')) {
              failEnable()
              return
            }
          } finally {
            inFlight = false
            if (pollAbort.current === controller) pollAbort.current = null
          }
        }
        pollLimitTimer.current = setTimeout(() => {
          if (token === pollToken.current) failEnable()
        }, POLL_LIMIT_MS)
        void tick()
        pollTimer.current = setInterval(() => { void tick() }, POLL_INTERVAL_MS)
      }

      function startEnable() {
        if (enabling || !pairing?.pairingId || !pairing?.code) return
        setNotice(null)
        setEnabling(true)
        setDeniedPairing(false)
        pollPairing(pairing.pairingId, pairing.code)
      }

      function startReauthorize() {
        // 只打开 App / 系统设置，不轮询也不超时；返回后由可见性刷新与周期状态同步更新。
        setNotice(null)
      }

      useEffect(() => {
        mounted.current = true
        void refreshState()
        void refreshDevices()
        const timer = setInterval(() => {
          if (typeof document !== 'undefined'
              && document.visibilityState === 'hidden') return
          if (enablingRef.current || busyRef.current !== null) return
          void refreshState({ silent: true })
          void refreshDevices({ silent: true })
        }, STATE_REFRESH_MS)
        return () => {
          mounted.current = false
          clearInterval(timer)
          stopPolling()
        }
      }, [])

      // 首次进入状态页且还没有本机设备时，预生成一次配对，保留用户手势直接拉起 App。
      useEffect(() => {
        if (loading || loadError || !state || state.supported === false) return
        if (!isStandalone()) return
        if (state.localDevice || pairing || enabling || deniedPairing) return
        if (readPairingClaim()) return
        void ensurePairing()
      }, [loading, loadError, state, pairing, enabling, deniedPairing])

      useEffect(() => {
        if (typeof document === 'undefined'
            || typeof document.addEventListener !== 'function') return undefined
        function onVisible() {
          if (document.visibilityState !== 'visible') return
          if (busyRef.current !== null) return
          void refreshState({ silent: state !== null })
          void refreshDevices({ silent: true })
        }
        document.addEventListener('visibilitychange', onVisible)
        return () => document.removeEventListener('visibilitychange', onVisible)
      }, [state !== null])

      async function sendTest() {
        const local = state?.localDevice
        if (!local || busy !== null) return
        setBusy('test')
        setNotice(null)
        try {
          await api(`/devices/${encodeURIComponent(local.deviceId)}/test`, { method: 'POST' })
          if (!mounted.current) return
          setNotice({ kind: 'success', message: '测试通知已发送，请查看通知栏。' })
        } catch {
          if (mounted.current) {
            setNotice({ kind: 'error', message: '测试通知发送失败，请重试。' })
          }
        } finally {
          if (mounted.current) setBusy(null)
        }
      }

      async function closeLocal() {
        const local = state?.localDevice
        if (!local || busy !== null) return
        stateSeq.current += 1
        devicesSeq.current += 1
        busyRef.current = 'close'
        setBusy('close')
        setNotice(null)
        try {
          await api(`/devices/${encodeURIComponent(local.deviceId)}`, { method: 'DELETE' })
          if (!mounted.current) return
          stateSeq.current += 1
          devicesSeq.current += 1
          setState(current => current === null ? current : ({
            ...current,
            localDevice: null,
          }))
          setDevices(current => current.filter(
            device => device.deviceId !== local.deviceId))
          setDeviceError(null)
          setCloseConfirm(false)
          setNotice(null)
          clearPairingClaim()
          if (typeof window !== 'undefined'
              && typeof window.dispatchEvent === 'function'
              && typeof Event === 'function') {
            window.dispatchEvent(new Event('moss-notifications-changed'))
          }
          void createPairing()
        } catch {
          if (mounted.current) setNotice({ kind: 'error', message: '关闭失败，请重试。' })
        } finally {
          if (mounted.current) {
            busyRef.current = null
            setBusy(null)
          }
        }
      }

      async function unbind(deviceId) {
        if (busy !== null) return
        stateSeq.current += 1
        devicesSeq.current += 1
        busyRef.current = `unbind:${deviceId}`
        setBusy(`unbind:${deviceId}`)
        setNotice(null)
        setDeviceError(null)
        try {
          await api(`/devices/${encodeURIComponent(deviceId)}`, { method: 'DELETE' })
          if (!mounted.current) return
          stateSeq.current += 1
          devicesSeq.current += 1
          const isLocal = state?.localDevice?.deviceId === deviceId
          setState(current => current === null ? current : ({
            ...current,
            localDevice: isLocal ? null : current.localDevice,
          }))
          setDevices(current => current.filter(device => device.deviceId !== deviceId))
          setUnbindConfirm(null)
          setDeviceError(null)
          if (isLocal) {
            clearPairingClaim()
            void createPairing()
          }
          if (typeof window !== 'undefined'
              && typeof window.dispatchEvent === 'function'
              && typeof Event === 'function') {
            window.dispatchEvent(new Event('moss-notifications-changed'))
          }
        } catch {
          if (mounted.current) {
            setUnbindConfirm(null)
            setDeviceError({ deviceId, message: '解绑失败，请重试。' })
          }
        } finally {
          if (mounted.current) {
            busyRef.current = null
            setBusy(null)
          }
        }
      }

      if (loading) {
        return h('div', { className: 'mn-prefs mw-prefs' }, [
          h('div', { key: 'head', className: 'mn-head' }, [
            h('h2', { key: 'title' }, '通知'),
            h('p', { key: 'subtitle' }, '主会话或项目会话完成时，在 Moss Android App 中提醒你。'),
          ]),
          h('div', { key: 'loading', className: 'mw-hint' }, '正在读取通知状态…'),
        ])
      }

      if (loadError) {
        return h('div', { className: 'mn-prefs mw-prefs' }, [
          h('div', { key: 'head', className: 'mn-head' }, [
            h('h2', { key: 'title' }, '通知'),
            h('p', { key: 'subtitle' }, '主会话或项目会话完成时，在 Moss Android App 中提醒你。'),
          ]),
          h('div', { key: 'error', className: 'mw-prefs-error' }, [
            h('span', { key: 'text' }, '无法读取通知状态，请重试。'),
            h('button', {
              key: 'retry',
              type: 'button',
              className: 'mw-button mw-button-ghost',
              onClick: () => { void refreshState() },
            }, '重试'),
          ]),
        ])
      }

      const standalone = isStandalone()
      const local = state?.localDevice ?? null
      const denied = !local && deniedPairing
      let status = localStatusOf(state, standalone)
      if (enabling && status !== 'UNSUPPORTED') status = 'ENABLING'
      else if (denied && status !== 'UNSUPPORTED') status = 'DENIED'

      const actions = state?.actions ?? {}
      const supported = state?.supported !== false && standalone

      function renderLocalActions() {
        if (!supported) return null
        if (status === 'ENABLING') {
          return [
            h('button', {
              key: 'enabling',
              type: 'button',
              className: 'mw-button mn-primary',
              disabled: true,
            }, '正在开启…'),
          ]
        }
        if (status === 'OFF') {
          if (pairing?.intentUri) {
            return [
              h('a', {
                key: 'enable',
                className: 'mw-button mn-primary mn-link-button',
                href: pairing.intentUri,
                onClick: startEnable,
              }, '开启本机通知'),
            ]
          }
          return [
            h('button', {
              key: 'prepare',
              type: 'button',
              className: 'mw-button mn-primary',
              onClick: () => { void ensurePairing() },
            }, '开启本机通知'),
          ]
        }
        if (status === 'DENIED') {
          return [
            h('a', {
              key: 'reauthorize',
              className: 'mw-button mn-primary mn-link-button',
              href: actions.requestPermission,
              onClick: startReauthorize,
            }, '重新授权'),
            h('a', {
              key: 'settings',
              className: 'mw-button mw-button-ghost mn-link-button',
              href: actions.openSystemSettings,
              onClick: startReauthorize,
            }, '打开系统设置'),
          ]
        }
        if (status === 'CONNECTED' || status === 'RECONNECTING') {
          return [
            h('button', {
              key: 'test',
              type: 'button',
              className: 'mw-button mn-secondary',
              disabled: busy !== null || status !== 'CONNECTED',
              onClick: () => { void sendTest() },
            }, busy === 'test' ? '发送中…' : '发送测试通知'),
            h('button', {
              key: 'close',
              type: 'button',
              className: 'mw-button mw-button-ghost',
              disabled: busy !== null,
              onClick: () => {
                setNotice(null)
                setCloseConfirm(true)
              },
            }, '关闭本机通知'),
          ]
        }
        if (status === 'OFFLINE') {
          return [
            h('a', {
              key: 'resume',
              className: 'mw-button mn-primary mn-link-button',
              href: actions.resumeService,
              onClick: () => {
                setTimeout(() => { void refreshState({ silent: true }) }, 1500)
              },
            }, '重新开启通知服务'),
            h('button', {
              key: 'close',
              type: 'button',
              className: 'mw-button mw-button-ghost',
              disabled: busy !== null,
              onClick: () => {
                setNotice(null)
                setCloseConfirm(true)
              },
            }, '关闭本机通知'),
          ]
        }
        return null
      }

      return h('div', { className: 'mn-prefs mw-prefs' }, [
        h('div', { key: 'head', className: 'mn-head' }, [
          h('h2', { key: 'title' }, '通知'),
          h('p', { key: 'subtitle' }, '主会话或项目会话完成时，在 Moss Android App 中提醒你。'),
        ]),
        h('div', { key: 'local-card', className: 'mn-card' }, [
          h('div', { key: 'row', className: 'mn-card-head' }, [
            h('div', { key: 'label', className: 'mn-card-title' }, '本机通知'),
            h('div', { key: 'status', className: `mn-status mn-status-${status}` }, [
              h('span', { key: 'dot', className: 'mn-dot' }),
              h('span', { key: 'text' }, STATUS_TEXT[status]),
            ]),
          ]),
          h('p', { key: 'desc', className: 'mn-desc' }, STATUS_DESC[status]),
          closeConfirm
            ? null
            : h('div', { key: 'actions', className: 'mn-actions' }, renderLocalActions()),
          closeConfirm
            ? h('div', { key: 'close-confirm', className: 'mn-confirm' }, [
              h('p', { key: 'title', className: 'mn-confirm-title' }, '关闭本机通知？'),
              h('p', { key: 'text', className: 'mn-confirm-text' },
                '关闭后，这台手机不再收到完成通知，后台通知服务也会停止。'),
              h('div', { key: 'buttons', className: 'mn-actions' }, [
                h('button', {
                  key: 'cancel',
                  type: 'button',
                  className: 'mw-button mw-button-ghost',
                  disabled: busy === 'close',
                  onClick: () => setCloseConfirm(false),
                }, '取消'),
                h('button', {
                  key: 'confirm',
                  type: 'button',
                  className: 'mw-button mn-danger',
                  disabled: busy === 'close',
                  onClick: () => { void closeLocal() },
                }, busy === 'close' ? '关闭中…' : '确认关闭'),
              ]),
            ])
            : null,
          notice
            ? h('div', {
              key: 'notice',
              className: notice.kind === 'success'
                ? 'mw-prefs-success mn-notice' : 'mw-prefs-error mn-notice',
            }, notice.message)
            : null,
        ]),
        h('p', { key: 'account-note', className: 'mn-note' },
          '通知只发送给当前登录账号绑定的设备；退出登录或切换账号后，本机需要重新开启。'),
        h('div', { key: 'power', className: 'mn-power' }, [
          h('button', {
            key: 'toggle',
            type: 'button',
            className: 'mn-power-toggle',
            'aria-expanded': powerOpen,
            onClick: () => setPowerOpen(value => !value),
          }, [
            h('span', { key: 'label' }, '收不到通知？查看省电设置'),
            h('span', {
              key: 'caret',
              className: 'mn-power-caret',
              'aria-hidden': 'true',
            }, powerOpen ? '▾' : '▸'),
          ]),
          powerOpen
            ? h('div', { key: 'body', className: 'mn-power-body' },
              POWER_TIPS.map((line, index) =>
                h('p', { key: `tip-${index}`, className: 'mn-power-line' }, line)))
            : null,
        ]),
        h('div', { key: 'devices', className: 'mn-devices' }, [
          h('h3', { key: 'title', className: 'mn-devices-title' }, '已绑定设备'),
          h('p', { key: 'desc', className: 'mn-devices-desc' },
            '这些设备会收到主会话和项目会话完成通知。'),
          devicesLoading
            ? h('div', { key: 'loading', className: 'mw-hint mn-device-loading' }, '正在读取设备…')
            : devicesError
              ? h('div', { key: 'error', className: 'mw-prefs-error mn-device-error-box' }, [
                h('span', { key: 'text' }, '无法读取设备，请重试。'),
                h('button', {
                  key: 'retry',
                  type: 'button',
                  className: 'mw-button mw-button-ghost',
                  onClick: () => { void refreshDevices() },
                }, '重试'),
              ])
            : devices.length === 0
              ? h('div', { key: 'empty', className: 'mw-empty mn-empty' }, '还没有绑定设备。')
              : devices.map(device => {
              const isLocal = local !== null && local.deviceId === device.deviceId
              const confirming = unbindConfirm === device.deviceId
              const unbinding = busy === `unbind:${device.deviceId}`
              return h('div', { key: device.deviceId, className: 'mn-device' }, [
                h('div', { key: 'main', className: 'mn-device-main' }, [
                  h('span', { key: 'name', className: 'mn-device-name' },
                    device.name ?? 'Android 手机'),
                  isLocal
                    ? h('span', { key: 'local', className: 'mn-local-tag' }, '本机')
                    : null,
                  h('span', { key: 'status', className: 'mn-device-status' },
                    deviceStatusText(device)),
                ]),
                confirming
                  ? null
                  : h('button', {
                    key: 'unbind',
                    type: 'button',
                    className: 'mw-button mw-button-ghost mn-danger mn-unbind-button',
                    disabled: busy !== null,
                    onClick: () => {
                      setNotice(null)
                      setDeviceError(null)
                      setUnbindConfirm(device.deviceId)
                    },
                  }, '解绑'),
                confirming
                  ? h('div', { key: 'confirm', className: 'mn-confirm mn-device-confirm' }, [
                    h('p', { key: 'title', className: 'mn-confirm-title' }, '解绑这台设备？'),
                    h('p', { key: 'text', className: 'mn-confirm-text' },
                      '解绑后，这台设备不再收到完成通知。'),
                    h('div', { key: 'buttons', className: 'mn-actions' }, [
                      h('button', {
                        key: 'cancel',
                        type: 'button',
                        className: 'mw-button mw-button-ghost',
                        disabled: unbinding,
                        onClick: () => setUnbindConfirm(null),
                      }, '取消'),
                      h('button', {
                        key: 'confirm',
                        type: 'button',
                        className: 'mw-button mn-danger',
                        disabled: unbinding,
                        onClick: () => { void unbind(device.deviceId) },
                      }, unbinding ? '解绑中…' : '确认解绑'),
                    ]),
                  ])
                  : null,
                deviceError?.deviceId === device.deviceId
                  ? h('div', {
                    key: 'error',
                    className: 'mw-prefs-error mn-device-row-error',
                  }, deviceError.message)
                  : null,
              ])
            }),
        ]),
      ])
    }

    function isStandalone() {
      if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
        return false
      }
      try {
        return window.matchMedia('(display-mode: standalone)').matches === true
      } catch {
        return false
      }
    }

    function startPresenceReporter() {
      if (typeof window === 'undefined' || typeof fetch !== 'function') {
        return () => {}
      }
      if (typeof document === 'undefined'
          || typeof document.addEventListener !== 'function') {
        return () => {}
      }
      if (!isStandalone()) return () => {}
      let active = false
      let timer = null
      let disposed = false

      async function hasLocalDevice() {
        try {
          const response = await fetch(`${API}/state`, {
            credentials: 'same-origin',
            headers: { Accept: 'application/json' },
          })
          if (!response.ok) return false
          const value = await response.json()
          return Boolean(value?.localDevice)
        } catch {
          return false
        }
      }

      function report(visible, keepalive = false) {
        if (typeof fetch !== 'function') return Promise.resolve()
        return fetch(`${API}/presence`, {
          method: 'POST',
          credentials: 'same-origin',
          keepalive,
          headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
          body: JSON.stringify({ visible }),
        }).catch(() => {})
      }

      function visible() {
        return typeof document === 'undefined' || document.visibilityState === 'visible'
      }

      function stopTimer() {
        if (timer !== null) {
          clearInterval(timer)
          timer = null
        }
      }

      function startHeartbeat() {
        stopTimer()
        if (!active || disposed || !visible()) return
        timer = setInterval(() => {
          if (active && visible()) void report(true)
        }, PRESENCE_INTERVAL_MS)
      }

      async function check() {
        if (disposed) return
        const present = await hasLocalDevice()
        if (disposed) return
        active = present
        if (!present) {
          stopTimer()
          return
        }
        if (visible()) {
          void report(true)
          startHeartbeat()
        } else {
          stopTimer()
        }
      }

      function onVisibilityChange() {
        if (!active) {
          void check()
          return
        }
        if (visible()) {
          void report(true)
          startHeartbeat()
        } else {
          stopTimer()
          void report(false, true)
        }
      }

      function onPageHide() {
        stopTimer()
        if (active) void report(false, true)
      }

      function onChanged() {
        void check()
      }

      document.addEventListener('visibilitychange', onVisibilityChange)
      window.addEventListener('pagehide', onPageHide)
      window.addEventListener('moss-notifications-changed', onChanged)
      void check()

      return () => {
        disposed = true
        stopTimer()
        document.removeEventListener('visibilitychange', onVisibilityChange)
        window.removeEventListener('pagehide', onPageHide)
        window.removeEventListener('moss-notifications-changed', onChanged)
      }
    }

    function apply(ctx) {
      ctx.slots.inject('settings.section', () => ctx.slots.register({
        name: 'settings.section',
        id: 'moss-notifications',
        order: 25,
        label: () => '通知',
        inject: () => ({}),
      }, NotificationsSection))
      if (typeof ctx.effect === 'function') {
        ctx.effect(() => startPresenceReporter(), 'moss-notifications: presence')
      } else {
        startPresenceReporter()
      }
    }

    exports.NotificationsSection = NotificationsSection
    exports.startPresenceReporter = startPresenceReporter
    exports.apply = apply
    exports.inject = ['slots']
    return module.exports
  },
  meta: () => ({
    stylesheets: {
      'moss-notifications.css': {
        text: () => `
.mn-prefs{max-width:640px}
.mn-head h2{margin:0;font-size:18px;line-height:26px;font-weight:600;color:var(--dsw-alias-label-primary)}
.mn-head p{margin:4px 0 16px;font-size:13px;line-height:20px;color:var(--dsw-alias-label-secondary)}
.mn-card{padding:14px 16px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-lg);background:var(--dsw-alias-card-fill)}
.mn-card-head{display:flex;align-items:center;justify-content:space-between;gap:12px}
.mn-card-title{font-size:14px;line-height:22px;font-weight:500;color:var(--dsw-alias-label-primary)}
.mn-status{display:inline-flex;align-items:center;gap:6px;font-size:13px;line-height:20px;color:var(--dsw-alias-label-secondary)}
.mn-dot{width:7px;height:7px;border-radius:50%;background:var(--dsw-alias-label-tertiary);flex:none}
.mn-status-CONNECTED{color:var(--dsw-alias-state-success-primary)}
.mn-status-CONNECTED .mn-dot{background:var(--dsw-alias-state-success-primary)}
.mn-status-DENIED{color:var(--dsw-alias-state-warn-primary)}
.mn-status-DENIED .mn-dot{background:var(--dsw-alias-state-warn-primary)}
.mn-status-RECONNECTING{color:var(--dsw-alias-state-business-primary,var(--dsw-alias-label-secondary))}
.mn-status-RECONNECTING .mn-dot{background:var(--dsw-alias-state-business-primary,var(--dsw-alias-label-tertiary));animation:mn-pulse 1.4s ease-in-out infinite}
@keyframes mn-pulse{0%,100%{opacity:1}50%{opacity:.35}}
@media (prefers-reduced-motion:reduce){.mn-status-RECONNECTING .mn-dot{animation:none}}
.mn-desc{margin:8px 0 12px;font-size:13px;line-height:20px;color:var(--dsw-alias-label-secondary)}
.mn-actions{display:flex;flex-wrap:wrap;align-items:center;gap:8px}
.mn-link-button{display:inline-flex;align-items:center;justify-content:center;text-decoration:none;box-sizing:border-box}
.mn-primary{background:var(--dsw-alias-label-primary);border-color:transparent;color:var(--dsw-alias-label-primary-foreground)}
.mn-primary:hover{background:var(--dsw-alias-label-primary);color:var(--dsw-alias-label-primary-foreground);opacity:.9}
.mn-secondary{border:1px solid var(--dsw-alias-border-l3);background:var(--dsw-alias-button-elevated-fill);color:var(--dsw-alias-label-primary)}
.mn-danger{border:1px solid var(--dsw-alias-state-error-primary);background:transparent;color:var(--dsw-alias-state-error-primary)}
.mn-danger:hover{border-color:var(--dsw-alias-state-error-primary);background:transparent;color:var(--dsw-alias-state-error-primary)}
.mn-prefs .mw-button:disabled{opacity:.48;cursor:default;pointer-events:none}
.mn-prefs .mn-link-button:disabled{opacity:.48;cursor:default;pointer-events:none}
.mn-confirm{margin-top:12px;padding:12px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-md);background:var(--dsw-alias-bg-base)}
.mn-confirm-title{margin:0 0 4px;font-size:13px;line-height:20px;font-weight:500;color:var(--dsw-alias-label-primary)}
.mn-confirm-text{margin:0 0 10px;font-size:13px;line-height:20px;color:var(--dsw-alias-label-secondary)}
.mn-notice{margin-top:12px;padding:8px 10px;border-radius:var(--dsw-radius-sm);font-size:13px;line-height:20px}
.mn-note{margin:10px 0 12px;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mn-power{border-top:1px solid var(--dsw-alias-border-l2);border-bottom:1px solid var(--dsw-alias-border-l2);padding:10px 0}
.mn-power-toggle{padding:0;border:0;background:transparent;color:var(--dsw-alias-label-secondary);font:inherit;font-size:13px;line-height:20px;cursor:pointer}
.mn-power-caret{margin-left:6px}
.mn-power-body{margin-top:8px}
.mn-power-line{margin:4px 0;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mn-devices{margin-top:16px}
.mn-devices-title{margin:0;font-size:14px;line-height:22px;font-weight:500;color:var(--dsw-alias-label-primary)}
.mn-devices-desc{margin:4px 0 10px;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mn-device{display:flex;flex-wrap:wrap;align-items:center;gap:10px;padding:11px 12px;margin-bottom:8px;border:1px solid var(--dsw-alias-border-l2);border-radius:var(--dsw-radius-md);background:var(--dsw-alias-card-fill)}
.mn-device-main{display:flex;flex-wrap:wrap;align-items:center;gap:8px;min-width:0;flex:1 1 180px}
.mn-device-name{min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:13px;line-height:20px;color:var(--dsw-alias-label-primary)}
.mn-local-tag{flex:none;padding:1px 6px;border-radius:999px;background:var(--dsw-alias-bg-base);color:var(--dsw-alias-label-secondary);font-size:11px;line-height:16px}
.mn-device-status{flex:none;min-width:0;font-size:12px;line-height:18px;color:var(--dsw-alias-label-tertiary)}
.mn-device-row-error,.mn-device-error-box{flex:1 1 100%;display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:8px}
.mn-device-loading{margin:8px 0}
.mn-unbind-button{flex:none}
.mn-device-confirm{flex:1 1 100%;margin-top:2px}
.mn-empty{padding:12px 0}
@media (max-width:767px){
  .mn-prefs{max-width:none;padding-bottom:16px}
  .mn-actions .mw-button,.mn-actions .mn-link-button{flex:1 1 auto}
  .mn-device-status{flex-basis:100%}
}
`,
      },
    },
  }),
})
