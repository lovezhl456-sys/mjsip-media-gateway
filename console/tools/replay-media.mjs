import assert from 'node:assert/strict';
import { pcmData } from './replay-sources.mjs';

// 与 tests/media/atd/phone_evidence.py 的 spans 保持一致。重叠判断用未合并的帧，
// 不能将中间低于 160 ms 的静音误算成开口时有声。
export function voiceSpans(pcm, channel) {
  const frames = [], merged = [];
  for (let i = 0; i < pcm.length; i += 640) {
    const stop = Math.min(pcm.length, i + 640);
    let power = 0, start = null, end = null;
    for (let j = i; j < stop; j += 4) {
      const value = pcm.readInt16LE(j + 2 * channel);
      power += value * value;
      if (Math.abs(value) >= 328) {
        start ??= j / 32;
        end = (j + 4) / 32;
      }
    }
    if (start === null || power < 10000 * ((stop - i) / 4)) continue;
    frames.push([start, end]);
    const last = merged.at(-1);
    if (last && start - last[1] < 160) last[1] = end;
    else merged.push([start, end]);
  }
  return { frames, merged };
}

function compare(row, column, value) {
  const cell = row[column];
  if (value == null) assert.equal(cell, '', column);
  else assert(cell !== '' && Math.abs(Number(cell) - value) <= 0.05001, column + ' 与逐通数据不符');
}

function receiving(frames, events, begin, stop) {
  const at = key => events.find(e => e[0] === key && e[1] >= begin)?.[1] ?? null;
  const ack = at('ACK_SENT'), sent = at('REPLY_SENT');
  // 未引入 REPLY_SENT 的历史版本，以合成完成作为找声的下限，绝不当成已发或已收到。
  const floor = ack === null ? at('AUDIO') : sent;
  const voice = (a, b) => a === null ? [] : frames.filter(([t]) => t >= a - 3 && t < b);
  const cue = voice(ack, Math.min(stop, sent ?? stop));
  const body = voice(floor, stop);
  const ackAt = cue[0]?.[0] ?? null;
  const replyAt = body[0]?.[0] ?? null;
  const ackEndAt = cue.at(-1)?.[1] ?? null;
  const replyEndAt = body.at(-1)?.[1] ?? null;
  return { receivedAt: ackAt ?? replyAt, receivedEndAt: replyEndAt ?? ackEndAt,
    ackAt, ackEndAt, replyAt, replyEndAt };
}

export function mediaTurns({ raw, script, asr, audio, row }) {
  const pcm = pcmData(audio, 2);
  const duration = pcm.length / 32;
  assert.equal(duration, raw.window_ms + raw.extend_ms);
  const sent = voiceSpans(pcm.subarray(0, raw.window_ms * 32), 0).merged;
  const { frames, merged } = voiceSpans(pcm, 1);
  assert.deepEqual(sent, raw.transmitted);
  assert.deepEqual(merged, raw.extended);
  const first = sent.filter(([, b]) => b <= raw.cue_actual - 80);
  const second = sent.filter(([a, b]) => b > raw.cue_actual - 80 && a < raw.end + 300);
  assert.deepEqual([first.at(-1)[1], second[0][0], second.at(-1)[1]],
    [raw.first_end, raw.follow_start, raw.follow_end]);
  const commits = raw.frames.events.filter(([k]) => k === 'COMMIT');
  compare(row, '提交数', commits.length);
  assert.equal(asr.turns.length, commits.length);
  const follow = raw.follow_start;
  const overlap = frames.some(([a, b]) => a <= follow && follow < b);
  compare(row, '插话时有声', Number(overlap));
  // 改口时两段脚本属于一次输入，不能人为制造第一轮漏答。附和保留输入，并单独审查是否误提交。
  const revision = raw.group === 'revision';
  const questions = revision ? [script.first + '，' + script.second] : [script.first, script.second];
  const turns = questions.map((question, index) => {
    const turn = index + 1;
    const startAt = index ? follow : first[0][0];
    const endAt = revision || index ? raw.follow_end : raw.first_end;
    const backchannel = raw.group === 'ack' && turn === 2;
    const events = raw.frames.events.filter(e => e[2] === turn);
    const i = commits.findIndex(e => e[2] === turn);
    const commitAt = commits[i]?.[1] ?? null;
    const stop = commits[i + 1]?.[1] ?? duration;
    const text = asr.turns[i];
    if (text) assert.deepEqual([text.begin, text.end], [commitAt, stop]);
    const receive = receiving(frames, events, commitAt ?? Infinity, stop);
    const { replyAt, ackAt, receivedEndAt } = receive;
    const oldStopAt = index && overlap && commitAt !== null
      ? frames.findLast(([a]) => a < commitAt)[1] : null;
    const oldTailMs = oldStopAt === null ? null : oldStopAt - follow;
    if (index || revision) compare(row, '旧声末尾', oldTailMs);
    const col = index || revision ? '追问' : '首问';
    for (const [name, time] of [['提交', commitAt], ['承接', ackAt], ['正文', replyAt]]) {
      compare(row, col + name, time === null ? null : time - endAt);
    }
    const empty = events.some(([key]) => key === 'EMPTY');
    const outcome = backchannel ? (commitAt == null ? 'backchannel' : 'unexpected_commit')
      : empty ? 'empty' : replyAt !== null ? 'content' : ackAt !== null ? 'ack_only' : 'no_audio';
    // 字幕以 COMMIT 切段。含承接语的整段不拆字，不按猜测生成正文原稿。
    const heardText = text?.text ?? '';
    return { turn, question, questionSource: 'script', startAt, endAt, commitAt,
      answer: replyAt !== null ? heardText : '', answerSource: heardText && replyAt !== null ? 'asr' : null,
      heardText, heardSource: text ? 'asr' : null, includesAck: ackAt !== null,
      ...receive, overlap: index === 1 && overlap, oldStopAt, oldTailMs, backchannel, outcome,
      truncated: receivedEndAt === duration, beyondWindow: receivedEndAt > raw.window_ms };
  });
  return { turns, durationMs: duration, media: { caller: sent, received: merged,
    windowMs: raw.window_ms, extensionMs: raw.extend_ms, channels: ['caller', 'received'] } };
}
