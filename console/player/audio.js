// 同一份解码结果同时供两路波形和播放使用。只有显式播放才创建输出设备。
export async function loadStereo(path, signal) {
  if (typeof path !== 'string' || !path.trim()) throw new Error('missing')
  const clean = decodeURIComponent(path)
  const archive = /^(?:\.\/)?archive\/audio\/[^\\/:?#]+\.wav$/i
  const check = /^(?:\.\/|\/voice-center\/)?api\/recording\/[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}\.wav$/i
  if (!archive.test(clean) && !check.test(clean)) throw new Error('path')
  const url = new URL(path, document.baseURI)
  if (url.origin !== location.origin || !/^https?:$/.test(url.protocol)) throw new Error('origin')
  const response = await fetch(url, {
    mode: 'same-origin', redirect: 'error', cache: 'no-store',
    headers: {'X-Voice-Console': '1'}, signal
  })
  if (!response.ok) throw new Error('fetch')
  const decoder = new OfflineAudioContext(2, 1, 24000)
  const buffer = await decoder.decodeAudioData(await response.arrayBuffer())
  if (buffer.numberOfChannels !== 2 || !buffer.length) throw new Error('channels')
  return buffer
}

export function createTransport(buffer, update, failed) {
  let context, split, gains, source, frame, running = false, disposed = false
  let serial = 0, rate = 1, mode = 'mix', at = 0, began = 0, stopAt = 0, repeatAt = null
  const duration = buffer.duration * 1000

  function mix(next) {
    mode = next
    if (!gains) return
    for (const [i, gain] of gains.entries()) {
      gain.gain.value = mode === 'mix' ? .5 : mode === (i ? 'right' : 'left') ? 1 : 0
    }
  }

  function connect() {
    context = new AudioContext()
    split = context.createChannelSplitter(2)
    gains = [context.createGain(), context.createGain()]
    gains.forEach((gain, index) => {
      split.connect(gain, index)
      gain.connect(context.destination)
    })
    mix(mode)
  }

  function position() {
    if (!source) return at
    const cursor = at + (context.currentTime - began) * 1000 * rate
    if (cursor < stopAt) return cursor
    return repeatAt == null ? stopAt : repeatAt + (cursor - stopAt) % (stopAt - repeatAt)
  }

  function halt() {
    serial++
    running = false
    cancelAnimationFrame(frame)
    if (source) {
      source.onended = null
      source.stop()
      source.disconnect()
      source = null
    }
  }

  function pause(offset = position()) {
    halt()
    at = Math.max(0, Math.min(duration, offset))
    if (!disposed) update(at, false)
  }

  function tick() {
    if (!source || disposed) return
    update(position(), true)
    if (source && !disposed) frame = requestAnimationFrame(tick)
  }

  async function play(offset, speed, range, loop) {
    if (disposed) return
    halt()
    const token = serial
    rate = speed
    const start = range?.start ?? 0
    stopAt = range?.end ?? duration
    at = offset < start || offset >= stopAt ? start : offset
    repeatAt = loop ? start : null
    running = true
    update(at, true)
    if (token !== serial || disposed) return
    try {
      if (!context) connect()
      if (context.state !== 'running') await context.resume()
      if (token !== serial || disposed) return
      const next = context.createBufferSource()
      next.buffer = buffer
      next.connect(split)
      next.playbackRate.value = rate
      next.onended = () => {
        if (token === serial && !disposed) pause(stopAt)
      }
      began = context.currentTime
      // 循环和区间终点都由音频时钟控制，后台页限帧不会导致越界播放。
      if (loop) {
        next.loop = true
        next.loopStart = start / 1000
        next.loopEnd = stopAt / 1000
        next.start(0, at / 1000)
      } else {
        next.start(0, at / 1000, (stopAt - at) / 1000)
      }
      source = next
      tick()
    } catch {
      if (token !== serial || disposed) return
      pause(at)
      failed()
    }
  }

  function dispose() {
    disposed = true
    halt()
    split?.disconnect()
    gains?.forEach(gain => gain.disconnect())
    if (context && context.state !== 'closed') context.close().catch(() => {})
    buffer = null
  }

  return {play, pause, mix, position, dispose, get running() { return running }}
}
