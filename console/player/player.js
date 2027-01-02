import {createTransport,loadStereo} from './audio.js'
import {draw,peaks,sections,stamp,turnAt,turnList,valid} from './timeline.js'

const mounts = new WeakMap()
const paths = {
  play: 'M7 4.8 19 12 7 19.2Z',
  pause: 'M6.5 5h3v14h-3ZM14.5 5h3v14h-3Z',
  replay: 'M4 10a8 8 0 1 1 2 7M4 5v5h5',
  loop: 'M4 10V8a3 3 0 0 1 3-3h12l-3-3m3 3-3 3M20 14v2a3 3 0 0 1-3 3H5l3 3m-3-3 3-3',
  select: 'M8 5H4v14h4M16 5h4v14h-4M9 11v2m3-5v8m3-6v4'
}
const icon = name => '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="' + paths[name] + '"/></svg>'
const points = [['startAt','提问'], ['endAt','停声'], ['ackAt','承接'], ['replyAt','正文']]
const modes = [['mix','合听'],['left','来电人'],['right','助手']]

function template() {
  return `<div class="ap-tools">
    <button type="button" class="ap-play" aria-label="播放">${icon('play')}</button>
    <div class="ap-clock"><strong>00:00.00</strong><span> / </span><span class="ap-total">--:--</span></div>
    <div class="ap-modes" role="group" aria-label="监听声道">
      ${modes.map(([mode, title]) => `<button type="button" data-mode="${mode}" aria-pressed="${mode==='mix'}">${title}</button>`).join('')}
    </div>
    <select class="ap-speed" aria-label="播放倍速">
      ${[.5,.75,1,1.25,1.5,2].map(rate=>`<option value="${rate}" ${rate===1?'selected':''}>${rate}×</option>`).join('')}
    </select>
  </div>
  <div class="ap-wave">
    <div class="ap-names">
      <span class="ap-left">来电人</span>
      <span class="ap-right">助手实收</span>
    </div>
    <div class="ap-track" role="slider" aria-label="双轨播放进度" aria-valuemin="0" aria-valuemax="0"
      aria-valuenow="0" aria-orientation="horizontal" aria-disabled="true" tabindex="-1"
      aria-keyshortcuts="Space ArrowLeft ArrowRight Home End [ ]"
      title="点击或拖动定位，空格播放，方向键微调，Shift 拖动或 [ ] 键标记区间">
      <div class="ap-highlight" hidden></div>
      <canvas class="ap-left" aria-hidden="true"></canvas>
      <canvas class="ap-right" aria-hidden="true"></canvas>
      <div class="ap-needle" hidden></div>
      <div class="ap-ticks" aria-hidden="true"></div>
    </div>
  </div>
  <div class="ap-actions">
    <select class="ap-turn" aria-label="选择话轮"></select>
    <div class="ap-points" role="group" aria-label="跳至本轮关键位置">
      ${points.map(([at, name])=>`<button type="button" data-cue="${at}">${name}</button>`).join('')}
    </div>
    <button type="button" class="ap-mark" aria-label="框选复听区间" title="框选复听区间" aria-pressed="false">${icon('select')}</button>
    <select class="ap-range" aria-label="复听范围"></select>
    <button type="button" class="ap-replay">${icon('replay')}复听</button>
    <button type="button" class="ap-loop" aria-label="循环复听" title="循环复听" aria-pressed="false">${icon('loop')}</button>
  </div>
  <div class="ap-info"><span role="status">正在读取双轨录音…</span><span class="ap-extent"></span></div>`
}

/** 只在调用者显式播放时出声。所有对外时间值统一为相对本通起点的毫秒。
 * @param {HTMLElement} root
 * @param {{audio: string, turns: Array<{turn:number, startAt:number, endAt:number}>}} call
 * @param {{at?:number, onTime?:(ms:number)=>void, onSelect?:(turn:number)=>void}} [options]
 */
export function mountPlayer(root, call, {onTime, onSelect, at = 0} = {}) {
  mounts.get(root)?.dispose()
  const view = document.createElement('div')
  view.className = 'atd-player'
  view.setAttribute('role', 'group')
  view.setAttribute('aria-label', '双轨录音复听')
  view.innerHTML = template()
  root.replaceChildren(view)
  const get = selector => view.querySelector(selector)
  const all = selector => [...view.querySelectorAll(selector)]
  const track = get('.ap-track'), needle = get('.ap-needle'), highlight = get('.ap-highlight')
  const play = get('.ap-play'), speed = get('.ap-speed'), turnSelect = get('.ap-turn')
  const scope = get('.ap-range'), loop = get('.ap-loop'), mark = get('.ap-mark')
  const note = get('[role=status]'), elapsed = get('.ap-clock strong')
  const turns = turnList(call.turns)
  const abort = new AbortController()
  const listen = (element, type, fn) => element.addEventListener(type, fn, {signal: abort.signal})
  const pressed = button => button.getAttribute('aria-pressed') === 'true'
  const toggle = (button, value = !pressed(button)) => button.setAttribute('aria-pressed', String(value))
  const relative = ms => 100 * ms / duration + '%'
  const clamp = ms => Math.max(0, Math.min(duration, ms))
  let position = valid(at) ? at : 0, duration = 0, transport, pendingPlay = false, pendingClip = null
  let turn = turnAt(turns, position) ?? turns[0], ranges = [], custom, active, drag
  let peaksByLane, resize, theme, disposed = false, playing = false, lastMs = -1
  const chosen = () => ranges.find(r => r.id === scope.value) ?? ranges[0]
  const controls = all('button,select')
  controls.forEach(el => el.disabled = true)
  for (const item of turns) turnSelect.add(new Option('第 ' + item.turn + ' 轮', item.turn))
  if (!turns.length) turnSelect.add(new Option('全通', ''))
  turnSelect.value = String(turn?.turn ?? '')

  function update(ms, running) {
    if (disposed) return
    position = ms
    if (playing !== running) {
      playing = running
      play.innerHTML = icon(running ? 'pause' : 'play')
      play.setAttribute('aria-label', running ? '暂停' : '播放')
    }
    const rounded = Math.round(ms)
    if (lastMs === rounded) return
    lastMs = rounded
    elapsed.textContent = stamp(ms)
    track.setAttribute('aria-valuenow', String(rounded))
    track.setAttribute('aria-valuetext', stamp(ms))
    needle.style.left = relative(ms)
    onTime?.(rounded)
  }

  function showRange(range) {
    if (!range) { highlight.hidden = true; return }
    highlight.hidden = false
    highlight.style.left = relative(range.start)
    highlight.style.width = relative(range.end - range.start)
    get('.ap-extent').textContent = stamp(range.start) + ' – ' + stamp(range.end)
  }

  function hint() {
    if (pressed(mark)) note.textContent = '在波形上拖动，框选要复听的片段'
    else if (pressed(loop)) note.textContent = '循环已开，播放时仅重复所选区间'
    else note.textContent = '拖动定位 · Shift 拖动框选 · 空格播放'
  }

  function refresh(rangeId) {
    if (!duration) return
    turnSelect.value = String(turn?.turn ?? '')
    turnSelect.disabled = !turns.length
    for (const button of all('[data-cue]')) {
      const ms = turn?.[button.dataset.cue]
      button.disabled = !valid(ms) || ms > duration
      button.title = button.disabled ? '没有可定位的录音时间' : '跳至' + button.textContent + ' ' + stamp(ms)
    }
    ranges = sections(turns, turn, duration, custom)
    scope.replaceChildren(...ranges.map(r => new Option(r.name, r.id)))
    if (ranges.some(r => r.id === rangeId)) scope.value = rangeId
    showRange(chosen())
    hint()
  }

  function focusTurn(value) {
    if (disposed) return
    const item = turns.find(t => t.turn === (value?.turn ?? value))
    const explicit = value?.range === true && valid(value.startAt) && valid(value.endAt) && value.startAt < value.endAt
    if ((!item || item === turn) && !explicit) return
    if (item) turn = item
    custom = explicit ? {start: value.startAt, end: value.endAt} : null
    if (active && playing) transport.pause()
    active = null
    refresh(explicit ? 'custom' : 'turn')
  }

  function chooseTurn(item) {
    if (!item || item === turn) return
    focusTurn(item.turn)
    onSelect?.(item.turn)
  }

  function start(ms = position, range = active) {
    if (!transport || disposed) return
    active = range ?? (pressed(loop) ? chosen() : null)
    hint()
    transport.play(ms, Number(speed.value), active, pressed(loop))
  }

  function seek(ms, resume = false) {
    if (disposed || !Number.isFinite(ms)) return
    if (!transport) {
      position = Math.max(0, ms)
      pendingPlay = resume
      return
    }
    active = null
    if (pressed(loop) && (ms < chosen().start || ms >= chosen().end)) toggle(loop, false)
    hint()
    if (resume && ms < duration) start(clamp(ms))
    else transport.pause(clamp(ms))
  }

  function playClip(startAt, endAt) {
    if (disposed || !valid(startAt) || !valid(endAt) || endAt <= startAt) return
    if (!transport) { pendingClip = [startAt, endAt]; return }
    if (startAt >= duration) return
    selectRange(startAt, Math.min(duration, endAt))
    start(startAt, chosen())
  }

  function togglePlay() {
    if (transport?.running) transport.pause()
    else start()
  }

  function selectRange(startAt, endAt) {
    if (endAt <= startAt) return
    custom = {start: startAt, end: endAt}
    active = null
    toggle(mark, false)
    refresh('custom')
    transport.pause(startAt)
  }

  listen(play, 'click', togglePlay)
  listen(speed, 'change', () => {
    if (transport?.running) start(transport.position())
  })
  for (const button of all('[data-mode]')) listen(button, 'click', () => {
    for (const other of all('[data-mode]')) toggle(other, other === button)
    view.dataset.mode = button.dataset.mode
    transport.mix(button.dataset.mode)
  })
  listen(turnSelect, 'change', () => {
    chooseTurn(turns.find(t => t.turn === Number(turnSelect.value)))
    if (valid(turn?.startAt)) seek(turn.startAt)
  })
  for (const button of all('[data-cue]')) listen(button, 'click', () => {
    seek(turn[button.dataset.cue], playing)
  })
  listen(scope, 'change', () => {
    if (active) transport.pause()
    active = null
    showRange(chosen())
    hint()
  })
  listen(get('.ap-replay'), 'click', () => start(chosen().start, chosen()))
  listen(loop, 'click', () => {
    toggle(loop)
    active = chosen()
    if (playing) start(transport.position())
    hint()
  })
  listen(mark, 'click', () => { toggle(mark); hint(); track.focus() })

  function point(event) {
    const rect = track.getBoundingClientRect()
    return clamp((event.clientX - rect.left) / rect.width * duration)
  }
  listen(track, 'pointerdown', event => {
    if (!transport || event.button !== 0 || drag) return
    const from = point(event)
    drag = {id: event.pointerId, from, resume: playing, select: event.shiftKey || pressed(mark)}
    track.focus({preventScroll: true})
    track.setPointerCapture(event.pointerId)
    transport.pause(from)
  })
  listen(track, 'pointermove', event => {
    if (drag?.id !== event.pointerId) return
    const to = point(event)
    if (drag.select) showRange({start: Math.min(drag.from, to), end: Math.max(drag.from, to)})
    transport.pause(to)
  })
  listen(track, 'pointerup', event => {
    if (drag?.id !== event.pointerId) return
    const {from, resume, select} = drag, to = point(event)
    drag = null
    if (select && Math.abs(from - to) > 10) {
      selectRange(Math.min(from, to), Math.max(from, to))
    } else {
      chooseTurn(turnAt(turns, to))
      showRange(chosen())
      seek(to, resume)
    }
  })
  listen(track, 'lostpointercapture', () => {
    if (drag) { drag = null; showRange(chosen()) }
  })
  listen(track, 'keydown', event => {
    if (!transport || event.altKey || event.metaKey || event.ctrlKey) return
    const step = event.shiftKey ? 2000 : 250
    const targets = {ArrowLeft: position - step, ArrowRight: position + step, Home: 0, End: duration}
    if (Object.hasOwn(targets, event.key)) {
      const ms = clamp(targets[event.key])
      chooseTurn(turnAt(turns, ms))
      seek(ms, playing)
    } else if (event.key === ' ') togglePlay()
    else if (event.key === '[') selectRange(position, custom?.end > position ? custom.end : duration)
    else if (event.key === ']') selectRange(custom?.start < position ? custom.start : 0, position)
    else if (event.key === 'Escape') { toggle(mark, false); hint() }
    else return
    event.preventDefault()
  })

  function redraw() {
    if (disposed || !peaksByLane) return
    all('canvas').forEach((canvas, i) => draw(canvas, peaksByLane[i]))
  }

  async function load() {
    let buffer
    try { buffer = await loadStereo(call.audio, abort.signal) }
    catch (error) {
      if (disposed) return
      view.classList.add('ap-failed')
      note.textContent = error.message === 'channels'
        ? '录音缺少左右双声道，无法分轨复听。'
        : '无法读取或解码双轨录音，可继续查看事件。'
      return
    }
    if (disposed) return
    duration = buffer.duration * 1000
    peaksByLane = [0, 1].map(i => peaks(buffer.getChannelData(i)))
    transport = createTransport(buffer, update, () => { note.textContent = '无法播放录音，请检查浏览器音频权限后重试。' })
    get('.ap-total').textContent = stamp(duration)
    const ticks = get('.ap-ticks')
    for (let i = 0; i <= 5; i++) {
      const tick = document.createElement('span')
      tick.textContent = stamp(duration * i / 5, duration % 5000 !== 0)
      tick.style.left = (i * 20) + '%'
      ticks.append(tick)
    }
    track.setAttribute('aria-valuemax', String(Math.round(duration)))
    track.setAttribute('aria-disabled', 'false')
    track.tabIndex = 0
    needle.hidden = false
    controls.forEach(el => el.disabled = false)
    refresh(custom ? 'custom' : 'turn')
    resize = new ResizeObserver(redraw)
    resize.observe(track)
    theme = new MutationObserver(redraw)
    theme.observe(document.documentElement, {attributes: true, attributeFilter: ['data-theme']})
    redraw()
    if (pendingClip) playClip(...pendingClip)
    else seek(position, pendingPlay)
  }

  function dispose() {
    if (disposed) return
    disposed = true
    abort.abort()
    resize?.disconnect()
    theme?.disconnect()
    transport?.dispose()
    peaksByLane = null
    view.remove()
    mounts.delete(root)
  }

  const api = {seek, focusTurn, playClip, dispose}
  mounts.set(root, api)
  load()
  return api
}
