/**
 * 仅离线导入冻结的合成实拨材料，不连接网关、数据库或推理服务。
 * node console/tools/import-replays.mjs --source <合成实拨根目录> --output <仓库外的archive目录>
 * 原始来电放在资料根目录的同级目录内，按已哈希的 manifest.json 校验。
 */
import assert from 'node:assert/strict';
import { existsSync, mkdirSync, readFileSync, realpathSync, renameSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { digest, readSources } from './replay-sources.mjs';
import { mediaTurns } from './replay-media.mjs';
import { gatewayBill, replayEvents } from './replay-events.mjs';

function makeCall(item) {
  const { batch, scenario, arm, codec, raw, script, plan, inputKey, firstAt, secondAt, evidence } = item;
  const id = batch + scenario + arm + codec;
  assert(/^[A-Za-z0-9]+$/.test(id));
  const { turns, durationMs, media } = mediaTurns(item);
  const events = replayEvents(item, turns);
  const fixed = Boolean(item.fixture);
  const model = fixed ? plan.model : plan.model.upstream_model;
  // 同一附和脚本有两种固定上游等待。LateFloorCause 的首段约 1.1 秒，
  // 另两批才使用 2.5 秒的等待，不能仅凭批次前缀相互比较。
  const delayedFixture = ['LateFloorSignal', 'LateFloorFixed'].includes(batch);
  const matchKey = digest(JSON.stringify([inputKey, model, scenario, delayedFixture]));
  for (const t of turns) {
    const req = events.filter(e => e.turn === t.turn && ['model_request', 'fixture_request'].includes(e.kind));
    t.requestSource = req[0]?.data.source ?? null;
    t.requests = req.length;
    t.cancelled = events.filter(e => e.turn === t.turn && e.kind === 'model_timing' && e.data.cancelled).length;
  }
  const { jar, flags } = plan.arms[arm];
  const release = arm === 'base' ? plan.release : jar.slice(0, 20);
  return { id, source: 'archive', startedAt: Math.round(raw.wall_ms), durationMs, status: 'closed',
    batch, scenario, arm, subject: script.first, codec, model, release,
    sourceScenario: script.id, inputKey, matchKey, group: raw.group,
    variant: fixed ? 'fixture' : arm === 'base' ? 'baseline' : 'candidate',
    fixture: fixed, flags, audio: 'archive/audio/' + id + '.wav', audioSha256: raw.wav_sha256,
    media: { ...media, firstOffsetMs: firstAt, secondOffsetMs: secondAt }, turns, events, dropped: raw.frames.lost,
    billing: gatewayBill(item), truncated: turns.some(t => t.truncated),
    evidence: { ...evidence, jarSha256: jar, rtpGap: raw.gap, rejected: raw.rejected,
      closeAt: events.find(e => e.kind === 'close')?.at ?? null, script: 'synthetic', transcript: 'received_asr' } };
}

function summary(calls, usage) {
  const bill = calls.reduce((sum, { billing: b }) => ({
    requests: sum.requests + b.requests,
    unknown: sum.unknown + b.unknown,
    actual: sum.actual + Math.round(b.actualUsd * 1e9),
    held: sum.held + Math.round(b.heldUsd * 1e9),
  }), { requests: 0, unknown: 0, actual: 0, held: 0 });
  const lines = usage.trim().split(/\r?\n/).map(line => line.split('\t'));
  const actual = lines.find(r => r[0] === 'mjsip_daily_gpt' && r[1] === 'ACTUAL');
  const pending = lines.find(r => r[0] === 'mjsip_daily_gpt' && r[1] === 'UNKNOWN');
  assert.equal(Number(actual[2]), bill.requests - bill.unknown);
  assert.equal(Number(pending[2]), bill.unknown);
  assert.equal(Number(actual[5]), bill.actual / 1e9);
  return { total: calls.length, fixed: calls.filter(c => c.fixture).length,
    inputKeys: new Set(calls.map(c => c.inputKey)).size,
    matched: new Set(calls.map(c => c.matchKey)).size,
    truncated: calls.filter(c => c.truncated).length,
    billing: { requests: bill.requests, unknown: bill.unknown, actualUsd: bill.actual / 1e9,
      heldUsd: bill.held / 1e9, isolatedHeldUsd: Number(pending[5]),
      inputTokens: Number(actual[3]), outputTokens: Number(actual[4]) } };
}

export function assemble(source) {
  const input = readSources(source);
  assert.equal(input.rows.length, 46);
  return assembleRows(input);
}

export function assembleRows({ rows, metadataSha256, usage }) {
  const calls = rows.map(makeCall);
  assert(calls.length > 0);
  assert.equal(new Set(calls.map(c => c.id)).size, calls.length);
  const audio = new Map(calls.map((c, i) => [c.id, rows[i].audio]));
  calls.sort((a, b) => b.startedAt - a.startedAt);
  return { archive: { calls, summary: summary(calls, usage), metadataSha256 }, audio };
}

function targetFolder(path) {
  const directory = resolve(path);
  const project = resolve(dirname(fileURLToPath(import.meta.url)), '../..');
  assert.equal(directory.startsWith(project + sep) || directory === project, false, '归档必须在仓库外');
  let existing = directory;
  while (!existsSync(existing)) existing = dirname(existing);
  assert.equal(realpathSync(existing), existing, '归档目录不能包含符号链接');
  return directory;
}

export function publishLocal({ archive, audio }, output) {
  const folder = targetFolder(output);
  const wav = targetFolder(join(folder, 'audio'));
  const path = join(folder, 'calls.json');
  // 防止错误指定到已有业务目录。重复执行只能更新同一个固定批次。
  if (existsSync(path)) {
    assert.equal(realpathSync(path), path);
    assert.equal(JSON.parse(readFileSync(path)).metadataSha256, archive.metadataSha256);
  }
  mkdirSync(wav, { recursive: true, mode: 0o700 });
  for (const call of archive.calls) {
    const dest = join(wav, call.id + '.wav');
    if (existsSync(dest)) {
      assert.equal(realpathSync(dest), dest);
      assert.equal(digest(readFileSync(dest)), call.audioSha256, '已有同名录音散列不符');
    } else {
      writeFileSync(dest, audio.get(call.id), { flag: 'wx', mode: 0o600 });
    }
  }
  const next = path + '.' + process.pid;
  writeFileSync(next, JSON.stringify(archive) + '\n', { flag: 'wx', mode: 0o600 });
  renameSync(next, path);
}

if (process.argv[1] && realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [, , sourceFlag, source, outputFlag, output] = process.argv;
  assert(sourceFlag === '--source' && source && outputFlag === '--output' && output && process.argv.length === 6,
    '请传入 --source <合成实拨根目录> --output <仓库外的archive目录>');
  const data = assemble(source);
  publishLocal(data, output);
  console.log(JSON.stringify(data.archive.summary));
}
