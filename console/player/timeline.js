export const valid = ms => Number.isFinite(ms) && ms >= 0

export function stamp(ms, precise = true) {
  const value = valid(ms) ? Math.floor(ms) : 0
  const pad = n => String(n).padStart(2, '0')
  const base = pad(Math.floor(value / 60000)) + ':' + pad(Math.floor(value / 1000) % 60)
  return precise ? base + '.' + pad(Math.floor(value / 10) % 100) : base
}

export function turnList(turns) {
  return (Array.isArray(turns) ? turns : [])
    .filter(t => Number.isInteger(t?.turn) && t.turn > 0)
    .sort((a, b) => a.turn - b.turn)
}

export function turnAt(turns, ms) {
  return turns.findLast(turn => valid(turn.startAt) && turn.startAt <= ms)
}

// 不从已发分句反推实收音频。只有显式区间和音频边界可用于截取。
export function sections(turns, turn, duration, selection) {
  const result = []
  function add(id, name, start, end) {
    if (valid(start) && valid(end) && start < end && start < duration) {
      result.push({id, name, start, end: Math.min(duration, end)})
    }
  }
  if (turn) {
    const next = turns.find(t => t.turn > turn.turn && valid(t.startAt))
    const heard = [turn.replyEndAt, turn.receivedEndAt].filter(valid)
    const end = heard.length ? Math.max(valid(turn.endAt) ? turn.endAt : 0, ...heard) : next?.startAt ?? duration
    add('turn', '整轮', turn.startAt, end)
    add('question', '提问句', turn.startAt, turn.endAt)
    add('ack', '承接语', turn.ackAt, turn.ackEndAt)
    if (valid(turn.replyEndAt)) add('answer', '正文', turn.replyAt, turn.replyEndAt)
    else add('tail', '正文起', turn.replyAt, end)
    if (Array.isArray(turn.sentences)) turn.sentences.forEach((sentence, i) => {
      add('sentence-' + i, '第 ' + (i + 1) + ' 句', sentence?.startAt, sentence?.endAt)
    })
  }
  if (!result.length) add('full', '全通', 0, duration)
  if (selection) add('custom', '选区', selection.start, selection.end)
  return result
}

// 先提取等时峰值，再按画布宽度聚合。静音处不补造波形。
export function peaks(samples, limit = 8192) {
  const output = new Float32Array(Math.min(limit, samples.length))
  const scale = samples.length / output.length
  for (let i = 0, j = 0; i < output.length; i++) {
    let peak = 0
    const end = Math.floor((i + 1) * scale)
    for (; j < end; j++) peak = Math.max(peak, Math.abs(samples[j]))
    output[i] = peak
  }
  return output
}

export function draw(canvas, values) {
  const width = canvas.clientWidth, height = canvas.clientHeight
  if (!width || !height) return
  const dpr = Math.min(3, window.devicePixelRatio || 1)
  canvas.width = Math.round(width * dpr)
  canvas.height = Math.round(height * dpr)
  const ctx = canvas.getContext('2d')
  ctx.scale(dpr, dpr)
  ctx.fillStyle = getComputedStyle(canvas).color
  const stride = values.length / width
  for (let x = 0; x < width; x += 2) {
    let level = 0
    const end = Math.min(values.length, Math.ceil((x + 2) * stride))
    for (let i = Math.floor(x * stride); i < end; i++) level = Math.max(level, values[i])
    if (level === 0) continue
    const h = Math.min(1, Math.sqrt(level)) * (height - 2)
    ctx.fillRect(x, (height - h) / 2, 1.5, h)
  }
}
