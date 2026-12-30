// Capture the existing Agent uplink for one explicitly selected local pilot call.
import {randomUUID} from "node:crypto";
import { closeSync, existsSync, linkSync, openSync, unlinkSync, writeSync } from "node:fs";

const [port, id, output] = process.argv.slice(2);
if (!/^\d+$/.test(port) || Number(port) < 1 || Number(port) > 65535 ||
    !/^probe-[a-f0-9]{32}$/.test(id) || !output) {
  throw new Error("用法：node scripts/capture-uplink.mjs HTTP端口 probe-ID 新文件.wav");
}
const endpoint = `127.0.0.1:${port}/v1/sessions/${id}`;
const response = await fetch("http://" + endpoint, {redirect: "error", signal: AbortSignal.timeout(4000)});
if (!response.ok) throw new Error("找不到指定拨测会话");
const session = await response.json();
if (session.id !== id || !["9904", "9900"].includes(session.called_number) ||
    session.media_client_attached !== false) {
  throw new Error("需要尚未连接 Agent 的 9904 或 9900 拨测电话");
}
const rate = session.model_sample_rate;
if (![8000, 16000].includes(rate)) throw new Error("不支持的上行采样率");
const header = Buffer.alloc(44);
header.write("RIFF", 0);
header.write("WAVEfmt ", 8);
header.writeUInt32LE(16, 16);
header.writeUInt16LE(1, 20);
header.writeUInt16LE(1, 22);
header.writeUInt32LE(rate, 24);
header.writeUInt32LE(rate * 2, 28);
header.writeUInt16LE(2, 32);
header.writeUInt16LE(16, 34);
header.write("data", 36);
if (existsSync(output)) throw new Error("目标文件已存在");
const partial = output + "." + randomUUID() + ".partial.wav";
const fd = openSync(partial, "wx", 0o600);
let bytes = 0;
let missingFrames = 0;
let silenceSamples = 0;
let previousSequence;
let previousSamples;
let firstNs;

function writeAll(buffer, offset) {
  let written = 0;
  while (written < buffer.length) {
    const size = writeSync(fd, buffer, written, buffer.length - written, offset + written);
    if (!size) throw new Error("WAV 写入中断");
    written += size;
  }
}

function appendFrame(data) {
  const frame = Buffer.from(data);
  if (frame.length < 28 || frame[0] !== 1 || frame[1] !== 1 || frame[2] !== 1 || frame[3] !== 0 ||
      frame.readUInt32BE(20) !== rate || frame.readUInt32BE(24) !== frame.length - 28) {
    throw new Error("上行帧格式异常");
  }
  const payload = frame.subarray(28);
  if (payload.length === 0 || payload.length % 2 !== 0) throw new Error("PCM 长度异常");
  const sequence = frame.readUInt32BE(8);
  const timestamp = frame.readBigUInt64BE(12);
  firstNs ??= timestamp;
  const lost = previousSequence === undefined ? 0 : (sequence - previousSequence - 1) >>> 0;
  if (lost >= 0x80000000) throw new Error("上行帧序号倒退");
  let padding = lost * (previousSamples ?? 0);
  // Sequence covers lost Agent frames. Timestamps also cover intervals with no frames
  // at the source. Anchor to the first timestamp so normal callback jitter does not accumulate.
  const timedStart = Math.round(Number(timestamp - firstNs) * rate / 1e9);
  const timeGap = timedStart - bytes / 2;
  const frameSamples = payload.length / 2;
  const gapFrames = Math.round(timeGap / frameSamples);
  if (gapFrames > 0) padding = Math.max(padding, gapFrames * frameSamples);
  const position = bytes + padding * 2;
  if (position + payload.length > 0xffffffff - 36) throw new Error("已达到 WAV 容量上限");
  writeAll(payload, 44 + position);
  bytes = position + payload.length;
  missingFrames += lost;
  silenceSamples += padding;
  previousSequence = sequence;
  previousSamples = payload.length / 2;
}

try {
  writeAll(header, 0);
  const ws = new WebSocket("ws://" + endpoint + "/media?capture=1");
  ws.binaryType = "arraybuffer";
  let stopTimeout;
  const stop = () => {
    if (stopTimeout) return;
    if (ws.readyState !== WebSocket.OPEN) { ws.close(); return; }
    ws.send(JSON.stringify({type: "capture_stop"}));
    stopTimeout = setTimeout(() => ws.close(1000, "capture stop timed out"), 2500);
  };
  process.once("SIGINT", stop);
  process.once("SIGTERM", stop);
  try {
    await new Promise((resolve, reject) => {
      ws.onmessage = ({data}) => {
        if (typeof data === "string") return;
        try {
          appendFrame(data);
        } catch (error) {
          ws.onmessage = null;
          ws.close();
          reject(error);
        }
      };
      ws.onclose = ({code, wasClean, reason}) => {
        if (code !== 1000 || !wasClean || reason !== "capture complete") reject(new Error(`音频连接异常结束（${code}）`));
        else if (!bytes) reject(new Error("未收到上行音频"));
        else resolve();
      };
      ws.onerror = () => reject(new Error("拨测音频连接失败"));
    });
  } finally {
    ws.onmessage = null;
    clearTimeout(stopTimeout);
    process.off("SIGINT", stop);
    process.off("SIGTERM", stop);
  }
} catch (error) {
  console.error("部分录音保存于 " + partial);
  throw error;
} finally {
  header.writeUInt32LE(36 + bytes, 4);
  header.writeUInt32LE(bytes, 40);
  try { writeAll(header, 0); } finally { closeSync(fd); }
  console.error(`序号缺帧 ${missingFrames}，补入静音 ${silenceSamples} 个采样点`);
}
// Publish only a completed file. linkSync also protects another process's output.
linkSync(partial, output);
unlinkSync(partial);
