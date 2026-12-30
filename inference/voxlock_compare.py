"""离线对照专用。只接收明确标为叠说的本机片段和独立目标参考，不改变在线原音。"""
import argparse
from pathlib import Path
import wave

import numpy as np
import onnxruntime as ort


class TargetSpeech:
    def __init__(self, directory):
        options = ort.SessionOptions()
        options.intra_op_num_threads = 1
        options.inter_op_num_threads = 1
        self.enroll, self.chunk = [
            ort.InferenceSession(str(Path(directory) / file), options, providers=["CPUExecutionProvider"])
            for file in ("enroll.onnx", "chunk_int8.onnx")]
        for model, role in ((self.enroll, "enroll"), (self.chunk, "chunk")):
            fields = model.get_modelmeta().custom_metadata_map
            required = {"model_type": "voxlock", "sample_rate": "16000", "model_role": role,
                        "window_type": "hann", "n_fft": "512", "hop_length": "128",
                        "voice_sample_seconds": "3"}
            if any(fields.get(key) != value for key, value in required.items()):
                raise ValueError("不兼容的 VoxLock 模型")
        if (self.enroll.get_modelmeta().custom_metadata_map["model_version"] != fields["model_version"]
                or fields["state_shape"] != "6,32,256" or fields["frames_per_chunk"] != "100"):
            raise ValueError("VoxLock 配套版本或状态维度不一致")
        self.gain = float(fields["output_gain"])

    def extract(self, reference, mixed):
        if (reference.ndim != 1 or mixed.ndim != 1 or len(reference) < 48000 or
                not 1024 <= len(mixed) <= 16000 * 30 or not np.all(np.isfinite(mixed))):
            raise ValueError("需要三秒独立参考及不超过三十秒的叠说片段")
        ref = reference[:48000].astype(np.float32)
        if not np.isfinite(ref).all() or np.mean(ref ** 2) < 1e-6:
            raise ValueError("参考无效或近乎静音")
        mag, context = self.enroll.run(None, {"enroll": ref[None, :]})
        # 每次重新注册并清空状态。保留原音长度，分块之间只传递同一段的状态。
        h = np.zeros((6, 32, 256), np.float32)
        c = np.zeros_like(h)
        padded = np.pad(mixed.astype(np.float32), (256, 256), mode="reflect")
        wave_sum = np.zeros_like(padded)
        weight_sum = np.zeros_like(padded)
        weights = np.hanning(513)[:-1].astype(np.float32) ** 2
        count = 1 + len(mixed) // 128
        for start in range(0, count, 100):
            size = min(100, count - start)
            lo = start * 128
            block = padded[lo:lo + 512 + 128 * (size - 1)]
            frames, h, c = self.chunk.run(None, {"wav": block[None, :], "enroll_mag": mag,
                                                  "context": context, "h": h, "c": c})
            if frames.shape != (1, size, 512) or not np.all(np.isfinite(frames)):
                raise ValueError("无效的分离结果")
            for j, frame in enumerate(frames[0]):
                pos = lo + j * 128
                wave_sum[pos:pos + 512] += frame
                weight_sum[pos:pos + 512] += weights
        out = self.gain * wave_sum[256:-256] / np.maximum(weight_sum[256:-256], 1e-8)
        if not np.isfinite(out).all():
            raise ValueError("分离结果异常")
        return np.clip(out, -1, 1)


def read_pcm(path, seconds):
    with wave.open(str(path), "rb") as stream:
        if (stream.getframerate(), stream.getsampwidth(), stream.getnchannels()) != (16000, 2, 1):
            raise ValueError("输入要求 16 kHz 单声道 PCM16 WAV")
        if stream.getnframes() > 16000 * seconds:
            raise ValueError("超过片段时长上限")
        return np.frombuffer(stream.readframes(stream.getnframes()), dtype="<i2").astype(np.float32) / 32768


def main():
    parser = argparse.ArgumentParser()
    for name in ("models", "reference", "overlap", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args()
    reference, mixed = read_pcm(args.reference, 30), read_pcm(args.overlap, 30)
    result = TargetSpeech(args.models).extract(reference, mixed)
    with args.output.open("xb") as file, wave.open(file, "wb") as stream:
        stream.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
        stream.writeframes((result * 32767).round().astype("<i2").tobytes())


if __name__ == "__main__":
    main()
