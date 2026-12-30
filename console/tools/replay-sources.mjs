/** 仅读取复核过的合成来电。批次摘要同时锁住索引、事件、字幕、脚本和逐通 WAV 摘要。 */
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync, realpathSync } from 'node:fs';
import { join, resolve } from 'node:path';

const CSV = '核验/实收明细.csv';
const CSV_SHA = '72e2a56bb0894769f99337239db22016c114888004edc6be77752699ec9fba4b';
const METADATA_SHA = '484a3e5c0f0ef55e93a1e2f2bd1668ba8f3072ba9e5e1d34e5930c6bd81dfb7a';
export const digest = bytes => createHash('sha256').update(bytes).digest('hex');

function bytes(root, path) {
  const target = resolve(root, path);
  assert.equal(realpathSync(target), target, '不接受指向其他位置的链接');
  return readFileSync(target);
}

export function readSources(directory) {
  const root = realpathSync(directory);
  const files = new Map();
  function get(path) {
    if (!files.has(path)) files.set(path, bytes(root, path));
    return files.get(path);
  }
  const csv = get(CSV);
  assert.equal(digest(csv), CSV_SHA, '请指定已核验的 46 通合成录音资料目录');
  // 冻结版 CSV 只含无引号的数字、枚举和相对路径。
  const [header, ...lines] = csv.toString().trim().split(/\r?\n/).map(line => line.split(','));
  const index = lines.map(values => {
    assert.equal(values.length, header.length);
    const row = Object.fromEntries(header.map((key, i) => [key, values[i]]));
    const { 批次: batch, 题号: scenario, 方案: arm, 编码: codec } = row;
    const stem = [scenario, arm, codec].join('-');
    const folder = '实拨/' + batch + '/' + arm + '/';
    assert.equal(row.录音, folder + stem + '.wav');
    const trace = folder + stem + '.json';
    const plan = '实拨/' + batch + '/plan.json';
    const asr = '核验/' + batch + '/实收辅助转写/' + stem + '.json';
    const fixture = scenario.startsWith('X') ? folder + 'timing-' + scenario.slice(1) + '.json' : null;
    for (const path of [trace, plan, asr, fixture]) if (path) get(path);
    return { row, batch, scenario, arm, codec, trace, plan, asr, fixture };
  });
  const selection = '方法/selected-calls.json';
  get(selection);
  const usage = get('核验/isolated-usage.tsv');
  const manifest = [...files.keys()].sort().map(k => k + '\0' + digest(files.get(k)) + '\n').join('');
  assert.equal(digest(manifest), METADATA_SHA, '原始索引和复核材料不匹配，拒绝导入');
  const json = key => JSON.parse(files.get(key));
  const list = json(selection);
  const scripts = [...list.main, ...list.counterexamples];
  const rows = index.map(item => {
    const { batch, scenario, arm, codec, row } = item;
    const raw = json(item.trace);
    const plan = json(item.plan);
    const asr = json(item.asr);
    const fixture = item.fixture && json(item.fixture);
    const script = scripts.find(s => s.id === (fixture ? plan.source : scenario));
    assert(script && script.codec === codec);
    assert(plan.plan.some(([id, name]) => id === (fixture ? scenario.slice(1) : scenario) && name === arm));
    assert.equal(fixture ? plan.model : plan.model.upstream_model, fixture ? 'local-clock' : 'gpt-6-luna');
    assert.equal(raw.wav, row.录音.split('/').at(-1));
    const audio = bytes(root, row.录音);
    assert.equal(digest(audio), raw.wav_sha256, '双声道录音散列不符');
    assert.deepEqual([raw.name, raw.arm, raw.codec, raw.released], [scenario, arm, codec, true]);
    assert.deepEqual([asr.id, asr.arm, asr.codec, asr.sha256], [scenario, arm, codec, raw.wav_sha256]);
    const input = verifyInput(root, raw, script, fixture);
    return { batch, scenario, arm, codec, row, raw, asr, fixture, plan, script, audio, ...input,
      evidence: { captureSha256: digest(get(item.trace)), asrSha256: digest(get(item.asr)),
        planSha256: digest(get(item.plan)), scriptSha256: digest(get(selection)), csvSha256: CSV_SHA,
        manifestSha256: raw.manifest_sha256, sourceSha256: raw.source_sha256, encodedSha256: raw.encoded_sha256,
        ...(fixture && { fixtureSha256: digest(get(item.fixture)) }) } };
  });
  return { rows, metadataSha256: METADATA_SHA, usage: usage.toString() };
}

export function inputKey(codec, firstAt, secondAt, sources) {
  return digest(JSON.stringify([codec, firstAt, secondAt, ...sources]));
}

function verifyInput(root, raw, script, fixture) {
  const dir = script.group === 's' ? (script.id === 'S11' ? '合成输入' : '独立复核输入')
    : join('P0迭代', '输入', script.group);
  const folder = resolve(root, '..', dir);
  const manifest = bytes(folder, 'manifest.json');
  assert.equal(digest(manifest), raw.manifest_sha256, '原始输入清单被修改');
  const source = JSON.parse(manifest).find(r => r.id === script.id);
  const recipe = fixture?.recipe ?? source;
  const { first_at_ms: firstAt, second_at_ms: secondAt } = recipe;
  assert.deepEqual([recipe.first, recipe.second, recipe.codec], [script.first, script.second, script.codec]);
  assert.deepEqual([recipe.cue_ms, recipe.end_ms, recipe.window_ms], [raw.cue, raw.end, raw.window_ms]);
  const buffer = Buffer.alloc(16 * raw.window_ms);
  for (const [i, key] of ['first_wav', 'second_wav'].entries()) {
    assert.equal(source[key], recipe[key]);
    const wave = bytes(folder, source[key]);
    assert.equal(digest(wave), raw.source_sha256[i], '原始分段录音散列不符');
    const pcm = pcmData(wave, 1);
    assert.equal(pcm.copy(buffer, (i ? secondAt : firstAt) * 16), pcm.length);
  }
  assert.equal(digest(buffer), raw.input, '脚本偏移或拼接后输入与实拨不一致');
  return { inputKey: inputKey(raw.codec, firstAt, secondAt, raw.source_sha256), firstAt, secondAt };
}

// 仅支持该批次无扩展头的 8 kHz PCM，拒绝把其他格式误读为双声道。
export function pcmData(wav, channels) {
  assert.equal(wav.toString('ascii', 0, 4), 'RIFF');
  assert.equal(wav.toString('ascii', 8, 16), 'WAVEfmt ');
  assert.equal(wav.readUInt32LE(4), wav.length - 8);
  assert.equal(wav.readUInt32LE(16), 16);
  assert.equal(wav.readUInt16LE(20), 1);
  assert.equal(wav.readUInt16LE(22), channels);
  assert.equal(wav.readUInt32LE(24), 8000);
  assert.equal(wav.readUInt16LE(34), 16);
  assert.equal(wav.toString('ascii', 36, 40), 'data');
  assert.equal(wav.readUInt32LE(40), wav.length - 44);
  assert.equal((wav.length - 44) % (channels * 2), 0);
  return wav.subarray(44);
}
