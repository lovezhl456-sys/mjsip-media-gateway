"""可选 CAM++ 声纹对比。仅接收本机单次请求，不保存样本、向量或通话标识。"""
import argparse
import asyncio
import math
import struct
from concurrent.futures import ThreadPoolExecutor

import numpy as np
from aiohttp import web

RATE = 16000
LIMIT = 4 * RATE * 2


class CamPlus:
    def __init__(self, path):
        import sherpa_onnx
        config = sherpa_onnx.SpeakerEmbeddingExtractorConfig(
            model=path, num_threads=1, provider="cpu", debug=False)
        self.model = sherpa_onnx.SpeakerEmbeddingExtractor(config)

    def vector(self, pcm):
        samples = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768
        if np.mean(samples * samples) < 1e-6:
            raise ValueError("语音能量不足")
        stream = self.model.create_stream()
        stream.accept_waveform(RATE, samples)
        stream.input_finished()
        if not self.model.is_ready(stream):
            raise ValueError("有效语音不足")
        feature = np.asarray(self.model.compute(stream))
        norm = np.linalg.norm(feature)
        if not np.isfinite(norm) or norm < 1e-8:
            raise ValueError("声纹无效")
        return feature / norm

    def score(self, ref, current):
        return float(self.vector(ref) @ self.vector(current))


def split(body):
    if len(body) < 4:
        raise ValueError()
    size, = struct.unpack_from(">I", body)
    other = len(body) - 4 - size
    if size % 2 or other % 2 or not 51200 <= size <= LIMIT or not 25600 <= other <= LIMIT:
        raise ValueError()
    return body[4:4 + size], body[4 + size:]


def application(model):
    app = web.Application(client_max_size=2 * LIMIT + 5)
    pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="cam-plus")
    busy = False

    async def compare(request):
        nonlocal busy
        if request.content_type != "application/octet-stream":
            raise web.HTTPUnsupportedMediaType()
        if not request.content_length or request.content_length > 2 * LIMIT + 4:
            raise web.HTTPBadRequest()
        if busy:
            raise web.HTTPServiceUnavailable()
        busy = True
        try:
            body = await asyncio.wait_for(request.read(), 0.6)
            ref, current = split(body)
            score = await asyncio.get_running_loop().run_in_executor(pool, model.score, ref, current)
            if not math.isfinite(score) or abs(score) > 1.0001:
                raise ValueError()
            return web.Response(body=struct.pack(">f", score), content_type="application/octet-stream")
        except ValueError:
            raise web.HTTPUnprocessableEntity() from None
        except (RuntimeError, TimeoutError):
            raise web.HTTPServiceUnavailable() from None
        finally:
            busy = False

    async def cleanup(_app):
        pool.shutdown(wait=True, cancel_futures=True)

    app.router.add_post("/v1/speaker", compare)
    app.on_cleanup.append(cleanup)
    return app


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", required=True)
    parser.add_argument("--port", type=int, required=True)
    args = parser.parse_args()
    web.run_app(application(CamPlus(args.model)), host="127.0.0.1", port=args.port, access_log=None)
