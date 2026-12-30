"""短窗主识别的贪心解码。只改变本次推理的计算提交时机，不保存任何通话状态。"""
import json
from importlib.metadata import version
from pathlib import Path


def attach(model):
    reference = json.loads(Path(__file__).with_name("runtime-reference.json").read_bytes())
    if any(version(p) != reference["packages"][p] for p in ("mlx", "mlx-audio", "mlx-metal")):
        raise RuntimeError("主识别计算调度与当前推理库不匹配")
    # 通过模型自己提供的流式方法找到实际解码器，兼容外层加载器。
    engine = getattr(getattr(model, "stream_generate", None), "__self__", None)
    methods = ("make_cache", "_build_prompt", "_preprocess_audio", "get_audio_features",
               "_build_inputs_embeds", "_eos_token_ids", "extract_language")
    if not callable(engine) or any(not callable(getattr(engine, f, None)) for f in methods):
        raise RuntimeError("主识别模型缺少短窗推理接口")
    return WindowDecoder(engine)


class WindowDecoder:
    """供本机语音推理端使用，长音频与指定语言仍交原模型处理。"""

    def __init__(self, engine):
        self.engine = engine
        self._tokenizer = engine._tokenizer
        self.extract_language = engine.extract_language
        self.generate = engine.generate

    def stream_generate(self, audio, *, max_tokens, language=None):
        if language is not None or len(audio) > 16000 * 7 or max_tokens > 96:
            yield from self.engine.stream_generate(audio, max_tokens=max_tokens, language=language)
            return
        import mlx.core as mx
        from mlx_audio.lm.generate import generation_stream

        model = self.engine
        features, mask, count = model._preprocess_audio(audio)
        ids = model._build_prompt(count, None, None)
        if not 1 < ids.shape[1] <= 2048:
            yield from model.stream_generate(audio, max_tokens=max_tokens, language=None)
            return
        end = model._eos_token_ids()
        audio_states = model.get_audio_features(features, mask)
        embeddings = model._build_inputs_embeds(ids, audio_states)
        # 键值只属于当前请求。音频特征、嵌入与预填充保持惰性，沿用模型服务的内存池上限。
        cache = model.make_cache()

        def choose(scores):
            last = scores[:, -1, :]
            return mx.argmax(last - mx.logsumexp(last, keepdims=True), axis=-1)

        with mx.stream(generation_stream):
            # 保持原来的矩阵形状、逐词顺序与归一化。明确分开预填充和最后一词。
            model(ids[:, :-1], input_embeddings=embeddings[:, :-1], cache=cache)
            token = choose(model(ids[:, -1:], input_embeddings=embeddings[:, -1:], cache=cache))
            mx.async_eval(token)
            for _ in range(max_tokens):
                following = choose(model(token[None], cache=cache))
                mx.async_eval(following)
                current = int(token.item())
                if current in end:
                    break
                # 上层按词检查取消，只消费词号。没有概率使用者，不把整张词表送回 CPU。
                yield current, None
                token = following
