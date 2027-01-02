"""不启动设备，验证新调度与原模型之间的边界、逐词顺序、终止和请求隔离。"""
import contextlib
import sys
import types
import unittest
from unittest.mock import patch

import asr_decoder


class Model:
    _tokenizer = object()
    generate = object()
    extract_language = object()

    def __init__(self):
        self.windows = []
        self.standard = []

    def stream_generate(self, audio, **options):
        self.standard.append((len(audio), options))
        yield 20, None

    def _preprocess_audio(self, audio):
        return audio, 1, 1

    def _build_prompt(self, count, language, controls):
        import numpy as np
        return np.array([[10, 11, 12]])

    def _eos_token_ids(self):
        return {2, 3}

    def get_audio_features(self, *args):
        return args[0]

    def _build_inputs_embeds(self, ids, audio):
        return ids[:, :, None]

    def make_cache(self):
        self.windows.append([])
        return self.windows[-1]

    def __call__(self, ids, **args):
        import numpy as np
        active = args['cache']
        active.append(ids.tolist()[0])
        score = np.zeros((1, ids.shape[1], 8))
        score[0, -1, [0, 4, 5, 2, 6][min(4, len(active)-1)]] = 1
        return score


def fake_device():
    import numpy as np
    core: types.ModuleType = types.ModuleType("mlx.core")
    vars(core).update(argmax=np.argmax, stream=lambda _: contextlib.nullcontext(),
                      logsumexp=lambda x, keepdims: np.logaddexp.reduce(x, axis=None, keepdims=keepdims),
                      async_eval=lambda value: None)
    root = types.ModuleType("mlx")
    vars(root)["core"] = core
    generator = types.ModuleType("mlx_audio.lm.generate")
    vars(generator)["generation_stream"] = object()
    return patch.dict(sys.modules, {"mlx": root, "mlx.core": core, generator.__name__: generator})


class GreedyTest(unittest.TestCase):
    def setUp(self):
        self.model = Model()
        self.wrapper = asr_decoder.WindowDecoder(self.model)

    def test_preparation_token_order_and_termination(self):
        with fake_device():
            self.assertEqual(list(self.wrapper.stream_generate([1], max_tokens=5)), [(4, None), (5, None)])
            self.assertEqual(list(self.wrapper.stream_generate([2], max_tokens=1)), [(4, None)])
        self.assertEqual(self.model.windows, [[[10, 11], [12], [4], [5], [2]], [[10, 11], [12], [4]]])

    def test_closed_iteration_cannot_decide_next_window(self):
        with fake_device():
            pending = self.wrapper.stream_generate([1], max_tokens=5)
            self.assertEqual(next(pending), (4, None))
            pending.close()
            self.assertEqual(list(self.wrapper.stream_generate([2], max_tokens=5)), [(4, None), (5, None)])
        self.assertEqual(len(self.model.windows[0]), 3)
        self.assertIsNot(self.model.windows[0], self.model.windows[1])

    def test_unsupported_shape_and_forced_language_follow_standard_path(self):
        for n, limit, lang in [(112001, 70, None), (3200, 97, None), (3200, 30, "zh")]:
            self.assertEqual(list(self.wrapper.stream_generate(bytes(n), max_tokens=limit, language=lang)), [(20, None)])
            self.assertEqual(self.model.standard[-1], (n, dict(max_tokens=limit, language=lang)))
        self.assertEqual(self.model.windows, [])

    def test_incompatible_library_is_rejected_before_serving(self):
        with patch.object(asr_decoder, "version", return_value="0.0"):
            with self.assertRaisesRegex(RuntimeError, "不匹配"):
                asr_decoder.attach(self.model)


if __name__ == "__main__":
    unittest.main()
