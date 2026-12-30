/** 无需网络和语音服务。指定 ATD_REPLAY_SOURCE 可额外核验本机冻结资料。 */
import assert from 'node:assert/strict';
import test from 'node:test';
import { assemble } from './import-replays.mjs';
import { gatewayBill, replayEvents } from './replay-events.mjs';
import { voiceSpans } from './replay-media.mjs';
import { digest, inputKey, pcmData } from './replay-sources.mjs';

test('左右轨独立，短静音只在展示区间合并，不能用于重叠判定', () => {
  const pcm = Buffer.alloc(3 * 640);
  for (const [i, channel] of [[0, 0], [2, 0], [1, 1]]) {
    for (let j = 0; j < 160; j++) pcm.writeInt16LE(328, i * 640 + j * 4 + channel * 2);
  }
  assert.deepEqual(voiceSpans(pcm, 0), { frames: [[0, 20], [40, 60]], merged: [[0, 60]] });
  assert.deepEqual(voiceSpans(pcm, 1).frames, [[20, 40]]);
  assert.throws(() => pcmData(pcm, 2));
});

test('任一段语音、开始偏移或编码变化都不应配对', () => {
  const a = [digest('left'), digest('right')];
  const ids = [['PCMA', 100, 300, a], ['PCMU', 100, 300, a], ['PCMA', 101, 300, a],
    ['PCMA', 100, 301, a], ['PCMA', 100, 300, [...a].reverse()]];
  assert.equal(new Set(ids.map(args => inputKey(...args))).size, ids.length);
});

test('晚到的 EOT 回调不能冒充最后一帧语音', () => {
  const raw = { gateway: [], gap: 0, rejected: 0, frames: {
    first_input: 5.75, lost: 0, events: [['LAST_VOICE', 1940, 1, 1020], ['EOT', 1941, 1, 1880]] } };
  const row = { 去静音合计: 0, RTP缺口: 0, 拒收: 0, 帧记录丢失: 0 };
  const [voice, end] = replayEvents({ raw, row }, []);
  assert.equal(voice.at, 1005.75);
  assert.equal(voice.data.estimated, true);
  assert.equal(voice.data.callbackAt, 1940);
  assert.equal(end.at, 1941);
});

test('网关 499 不计入已结算，每通不能分摊全日费用', () => {
  const raw = { gateway: [{ status: 499 }],
    prior: { chargedNanoUsd: 1000, heldNanoUsd: 800 }, after: { chargedNanoUsd: 1000, heldNanoUsd: 900 } };
  const row = { 网关请求: 1, 主动撤销: 1 };
  assert.deepEqual(gatewayBill({ raw, row }),
    { requests: 1, actualUsd: 0, heldUsd: 0.0000001, unknown: 1, source: 'gateway_delta' });
  assert.throws(() => gatewayBill({ raw, row: { ...row, 主动撤销: 0 } }));
});

const source = process.env.ATD_REPLAY_SOURCE;
test('核对整批合成实拨、未收到正文、误接附和、改口、截断和匹配边界', { skip: !source }, () => {
  const { archive, audio } = assemble(source);
  const { calls, summary } = archive;
  assert.equal(calls.length, 46);
  assert.equal(calls.flatMap(c => c.turns).length, 88);
  assert.equal(summary.fixed, 20);
  assert.equal(summary.inputKeys, 13);
  assert.equal(summary.truncated, 9);
  assert.deepEqual(summary.billing, { requests: 45, unknown: 4, actualUsd: 0.0020135,
    heldUsd: 0.002988625, isolatedHeldUsd: 0.000988625, inputTokens: 9845, outputTokens: 2058 });
  for (const c of calls) {
    assert.equal(c.source, 'archive');
    assert.equal(digest(audio.get(c.id)), c.audioSha256);
    assert.match(c.audio, /^archive\/audio\/[A-Za-z0-9]+\.wav$/);
    assert(c.events.every((e, i) => e.at >= 0 && e.at >= (c.events[i - 1]?.at ?? 0)));
    assert(c.events.every(e => e.turn === 0 || c.turns.some(t => t.turn === e.turn)));
    assert.equal(c.billing.requests, c.events.filter(e => e.kind === 'model_timing').length);
    for (const t of c.turns) {
      assert(t.endAt > t.startAt);
      assert.equal(t.receivedAt, t.ackAt ?? t.replyAt);
      if (t.replyAt === null) assert.equal(t.answer, '');
      if (t.answer) assert.equal(t.answerSource, 'asr');
    }
  }
  const get = id => calls.find(c => c.id === id);
  const empty = get('CueClockXemptycueOnPCMU').turns;
  assert.equal(empty[0].outcome, 'empty');
  assert(empty[0].ackAt > 0 && empty[0].replyAt === null && empty[1].replyAt > 0);
  const mistaken = get('LunaGuardB04allPCMU');
  assert.equal(mistaken.turns[1].outcome, 'unexpected_commit');
  assert.equal(mistaken.turns[0].cancelled, 1);
  const corrected = get('LunaEdgeC16allPCMU');
  assert.equal(corrected.turns.length, 1);
  assert.equal(corrected.turns[0].requests, 2);
  assert.equal(corrected.turns[0].cancelled, 1);
  const late = get('LateFloorFixedXB04bargePCMU');
  assert.equal(late.turns[1].outcome, 'backchannel');
  assert.equal(late.turns[0].truncated, true);
  assert.equal(late.matchKey, get('LateFloorSignalXB04bargePCMU').matchKey);
  assert.notEqual(late.matchKey, get('LateFloorCauseXB04bargePCMU').matchKey);
  assert.equal(late.inputKey, get('LunaGuardB04allPCMU').inputKey);
  assert.notEqual(get('CueClockXslowcueOnPCMU').inputKey, get('LunaMainS22allPCMU').inputKey);
  assert.equal(get('LunaMainS22allPCMU').matchKey, get('LunaStartS22basePCMU').matchKey);
  assert.equal(get('LunaMainS11allPCMA').turns[1].requests, 0);
  assert.doesNotMatch(JSON.stringify(archive), /(?:https?:\/\/|\/Users\/|[\w-]+@|Bearer |password|[?&]key=)/i);
});
