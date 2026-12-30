"""无会话的本机语音推理。输入是一个识别窗口或一个已批准的合成分句。"""

import argparse
import asyncio
import threading

from aiohttp import web

from inference_wire import local_only, message, serve

ASR_MAX = 90 * 16000 * 2
TTS_MAX = 36 * 24000 * 2
PCM = "application/octet-stream"
HEALTH = dict(ok=True, protocol="atd-inference/1", asr="Qwen3-ASR-0.6B-8bit",
              short_asr="SenseVoiceSmall-int8", tts="Kokoro-82M-bf16",
              input_hz=16000, output_hz=24000)
NO_STORE = {"Cache-Control": "no-store"}


def parse_tts(raw):
    try:
        data = message(raw.decode("utf-8"))
        text, lang, speed = data["text"], data["lang"], data["speed"]
        if (len(data) != 3 or type(text) is not str or not text.strip() or len(text) > 1500
                or any(ord(c) < 32 and c not in "\t\r\n" for c in text)
                or lang not in ("zh", "en") or type(speed) not in (int, float)
                or speed not in (0.7, 1.0)):
            raise ValueError()
        text.encode("utf-8")  # 拒绝未配对的 UTF-16 代理项。
        return text, lang, float(speed)
    except (ValueError, KeyError, RecursionError):
        raise web.HTTPBadRequest() from None


class Device:
    """每个计算资源限一个在算、两个候补。排队的请求断开即可取消。"""

    def __init__(self):
        self.capacity = asyncio.Semaphore(3)
        self.lock = asyncio.Lock()
        self.running = None

    def release(self, completed):
        # 即便调用方已经离开，也要等不可抢占的算子结束才可使用设备。
        self.running = None
        self.lock.release()
        if not completed.cancelled():
            completed.exception()

    async def infer(self, operation, *args):
        stop = threading.Event()
        await self.lock.acquire()
        self.running = asyncio.create_task(operation(stop, *args))
        self.running.add_done_callback(self.release)
        try:
            return await asyncio.shield(self.running)
        finally:
            stop.set()


class Acoustics:
    def __init__(self, *, resident=False, deferred_asr=False):
        from cascade.acoustics import Models
        self.models = Models(prioritize=False, resident=resident)
        self.deferred_asr = deferred_asr

    async def load(self):
        await self.models.run(self.models.load)
        if self.deferred_asr:
            from asr_decoder import attach
            self.models.asr = await self.models.run(attach, self.models.asr)

    async def recognize(self, stop, audio):
        return await self.models.run(self.models.recognize, audio, stop)

    async def short(self, stop, audio):
        return await asyncio.wrap_future(self.models.fast.prepare(audio))

    async def speak(self, stop, text, lang, speed):
        return await self.models.run(self.models.speak, text, lang, speed)

    def close(self):
        self.models.close()
        self.models.fast.cpu.shutdown(wait=True, cancel_futures=True)


def application(models, timeout=15.0):
    # 短段识别使用 CPU。主识别与合成串行进入同一 Metal 资源。
    metal, cpu = Device(), Device()
    app = web.Application(middlewares=[local_only], client_max_size=ASR_MAX + 1,
                          handler_args={"auto_decompress": False})

    async def health(_request):
        mode = "deferred" if getattr(models, "deferred_asr", False) else "standard"
        return web.json_response(dict(HEALTH, asr_decode=mode), headers=NO_STORE)

    async def infer(request):
        tts = request.path == "/v1/tts"
        short = request.path == "/v1/short-asr"
        if request.content_type != ("application/json" if tts else PCM):
            raise web.HTTPUnsupportedMediaType()
        limit = 16384 if tts else ASR_MAX
        size = request.content_length
        if not size:
            raise web.HTTPBadRequest()
        if size > limit:
            raise web.HTTPRequestEntityTooLarge(max_size=limit, actual_size=size)
        if not tts and size % 640:
            raise web.HTTPUnprocessableEntity()
        device = cpu if short else metal
        if device.capacity.locked():
            raise web.HTTPServiceUnavailable()
        try:
            async with device.capacity, asyncio.timeout(timeout):
                raw = await request.read()
                if tts:
                    pcm = await device.infer(models.speak, *parse_tts(raw))
                    if (type(pcm) is not bytes or not 0 < len(pcm) <= TTS_MAX
                            or len(pcm) % 2 or not any(pcm)):
                        raise web.HTTPUnprocessableEntity()
                    return web.Response(body=pcm, content_type=PCM, headers=NO_STORE)
                operation = models.short if short else models.recognize
                text = await device.infer(operation, raw)
                if type(text) is not str or len(text) > 1800:
                    raise web.HTTPUnprocessableEntity()
                return web.json_response({"text": text}, headers=NO_STORE)
        except web.HTTPException:
            raise
        except TimeoutError:
            raise web.HTTPGatewayTimeout() from None
        except Exception:
            raise web.HTTPServiceUnavailable() from None

    async def lifecycle(_app):
        try:
            await models.load()
            yield
        finally:
            # 先等待设备结束，避免关闭正在用 Metal 的线程。
            pending = [d.running for d in (metal, cpu) if d.running is not None]
            if pending:
                await asyncio.gather(*pending, return_exceptions=True)
            models.close()

    app.cleanup_ctx.append(lifecycle)
    app.router.add_get("/health", health)
    for path in ("/v1/asr", "/v1/short-asr", "/v1/tts"):
        app.router.add_post(path, infer)
    return app


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=19372)
    parser.add_argument("--resident", action="store_true", help="允许识别与合成合用 1536 MiB 进程常驻额度")
    parser.add_argument("--deferred-asr", action="store_true", help="短句逐词解码合并提交计算，保持识别模型与解码参数")
    args = parser.parse_args()
    serve(application(Acoustics(resident=args.resident, deferred_asr=args.deferred_asr)), args.port)
