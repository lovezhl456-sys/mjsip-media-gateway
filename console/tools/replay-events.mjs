import assert from 'node:assert/strict';

const KINDS = {
  EOT: 'turn_end', FINAL: 'asr_request', RESULT: 'asr_final', PART_TEXT: 'asr_partial',
  PAUSE_OK: 'playback_paused', RESUME_OK: 'playback_resumed',
  SYNTH: 'tts_request', AUDIO: 'tts_audio', REPLY_SENT: 'first_sent',
};
const round = value => Math.round(value * 1000) / 1000;

function javaEvent([rawKind, at, turn, value], firstInput, turns) {
  const kind = KINDS[rawKind] || rawKind.toLowerCase();
  const event = { at, turn, kind };
  if (kind === 'last_voice') {
    // 旧版只存首、末 ATD_INPUT 时间和 20 ms 媒体位置。第 1 帧处理后 position 为 20。
    // 回调时间属于 EOT 附近，不能把它当成用户末声。外部听感一律另用左轨 caller_end。
    event.at = round(firstInput + value - 20);
    event.data = { callbackAt: at, speechEndAt: event.at, estimated: true, source: 'media_position' };
    event.position = value;
  } else if (kind === 'preview') {
    event.data = { result: ({ 1: 'hit', 2: 'join', 3: 'miss' })[value] ?? 'other' };
  } else if (kind === 'trim' || kind === 'ack_begin') {
    event.data = { durationMs: value };
  } else if (kind !== 'close') {
    event.position = value;
  }
  if (kind === 'commit') {
    // 历史事件只有数值。脚本仅说明说了什么，不能声称识别或提交的文字一致。
    event.text = turns[turn - 1].question;
    event.data = { textSource: 'script' };
  }
  return event;
}

function modelEvents({ raw, fixture }, events) {
  // 网关事件按请求时刻关联已开始的听取轮，撤回的草稿可能与同一轮正式请求共存。
  const owner = at => events.findLast(e => e.kind === 'listen' && e.at <= at)?.turn ?? 0;
  for (const [index, r] of raw.gateway.entries()) {
    const turn = owner(r.begin_ms);
    const data = { request: index + 1, source: 'gateway', revision: r.revision };
    events.push({ kind: 'model_request', turn, at: r.begin_ms, data });
    if (r.first_ms > 0) {
      events.push({ kind: 'llm_first', turn, at: round(r.begin_ms + r.first_ms), data });
    }
    events.push({ kind: 'model_timing', turn, at: round(r.begin_ms + r.duration_ms),
      data: { ...data, status: r.status, durationMs: r.duration_ms, firstMs: r.first_ms || null,
        cancelled: r.status === 499 } });
  }
  // 固定回复只有本机写出时间，不能据此标为外部模型返回或计入用量。
  for (const r of fixture?.wire ?? []) {
    const at = round((r.start - raw.origin_ns) / 1e6);
    const turn = owner(at);
    const data = { request: r.number, source: 'fixture' };
    events.push({ kind: 'fixture_request', turn, at, data });
    if (r.arrivals.length) {
      events.push({ kind: 'fixture_write', turn, at: round((r.arrivals[0] - raw.origin_ns) / 1e6), data });
    }
  }
}

export function replayEvents(item, turns) {
  const { raw, row } = item;
  const events = raw.frames.events.map(e => javaEvent(e, raw.frames.first_input, turns));
  const trimmed = events.filter(e => e.kind === 'trim').reduce((sum, e) => sum + e.data.durationMs, 0);
  assert.equal(trimmed, Number(row.去静音合计));
  assert.equal(raw.frames.lost, Number(row.帧记录丢失));
  assert.equal(raw.gap, Number(row.RTP缺口));
  assert.equal(raw.rejected, Number(row.拒收));
  modelEvents(item, events);
  for (const t of turns) {
    const turn = t.turn;
    const add = (kind, at, data) => {
      if (at !== null) events.push({ kind, at, turn, data });
    };
    add('caller_start', t.startAt, { source: 'left', backchannel: t.backchannel });
    add('caller_end', t.endAt, { source: 'left' });
    add('received_ack', t.ackAt, { source: 'right', endAt: t.ackEndAt });
    add('received_content', t.replyAt, { source: 'right', endAt: t.replyEndAt });
    if (t.truncated) add('recording_cut', t.receivedEndAt, { source: 'right' });
    if (t.overlap) {
      add(t.backchannel ? 'backchannel_overlap' : 'barge', t.startAt, { source: 'stereo' });
      add('old_stop', t.oldStopAt, { source: 'right', durationMs: t.oldTailMs });
    }
  }
  return events.sort((a, b) => a.at - b.at);
}

export function gatewayBill({ raw, row }) {
  const requests = raw.gateway.length;
  const unknown = raw.gateway.filter(r => r.status === 499).length;
  assert.equal(requests, Number(row.网关请求));
  assert.equal(unknown, Number(row.主动撤销));
  assert(raw.gateway.every(r => [200, 499].includes(r.status)));
  // 只显示该次调用期间的差额。逐通 token 未采集，整批专库预留与共享额度不能叠加。
  const actualUsd = (raw.after.chargedNanoUsd - raw.prior.chargedNanoUsd) / 1e9;
  const heldUsd = (raw.after.heldNanoUsd - raw.prior.heldNanoUsd) / 1e9;
  assert.equal(unknown > 0, heldUsd > 0);
  assert.equal(requests > unknown, actualUsd > 0);
  return { requests, actualUsd, heldUsd, unknown, source: 'gateway_delta' };
}
