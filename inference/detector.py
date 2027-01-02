"""本机 Fish ATD 只输出解码标签、概率和采样位置，话轮事件由 Java 生成。"""

import argparse
import asyncio
from concurrent.futures import ThreadPoolExecutor
import os
import threading
from time import monotonic

import numpy as np
from aiohttp import web, WSMsgType

from inference_wire import local_only, message, serve

PROTOCOL = "atd-detector/1"
RATE = 16000
TICK = 320
SAMPLES = RATE * TICK // 1000
LOOKAHEAD = 240


class PreparedPool:
    """提前计算与来电无关的全零预滚。每次归还后从全新缓存开始，不复用任何来电状态。"""

    max_calls = 1

    def __init__(self, factory):
        self.slot = threading.Lock()
        self.factory = factory
        self.executor = ThreadPoolExecutor(1, thread_name_prefix="atd-zero")
        self.pending = self.executor.submit(self.prepare)
        self.stopping = False

    def prepare(self):
        engine = self.factory()
        engine.run_preroll_head()
        return engine

    async def startup(self, _app):
        # 预热失败直接停止启动，不能提前宣告就绪。
        await asyncio.wrap_future(self.pending)

    def status(self):
        pending = self.pending
        if self.stopping:
            return False, False
        if not pending.done():
            return False, True
        return not pending.cancelled() and pending.exception() is None, False

    def open(self):
        if self.stopping or not self.slot.acquire(blocking=False):
            return None
        try:
            ready, preparing = self.status()
            if not ready and not preparing:
                # 只在下一个真实请求到来时重试，失败时不循环占用设备。
                self.pending = self.executor.submit(self.prepare)
            return self.pending
        except Exception:
            self.slot.release()
            raise

    def close(self, engine):
        try:
            # 归还 Future 表示连首批 PCM 都尚未交给引擎。沿用同一次预滚，
            # 避免客户端在握手或准备阶段断开就追加一项永远用不到的预热。
            if engine is not self.pending and not self.stopping:
                self.pending = self.executor.submit(self.prepare)
        finally:
            self.slot.release()

    async def stop(self, _app):
        self.stopping = True
        self.executor.shutdown(wait=True, cancel_futures=True)


def result_tick(result, names, voice, index, playing, elapsed_ms):
    probability = dict(zip(names.values(), result.probs, strict=True))
    tick = dict(type="tick", k=index, end_ms=(index + 1) * TICK, playing=playing,
                token=names[result.decoded_token], raw=names[result.raw_token],
                agg=names[result.aggregated_token], agg_rule=result.aggregator_rule,
                rule=result.state_machine_rule, ms=round(elapsed_ms, 1),
                p_eot=round(probability["eager"] + probability["turn_end"], 4),
                p_speak=round(sum(probability[name] for name in voice), 4))
    if result.reset_due is not None:
        tick["context_reset"] = dict(reason=result.reset_due.reason, ctx_ticks=result.reset_due.ctx_chunks)
    return tick


async def stream(ws, engine, executor, short, voice, consume):
    # 严格按来帧顺序处理。播放状态在此前已齐备的音频块处理完后才切换。
    loop = asyncio.get_running_loop()
    playing, preroll, index = False, True, 0
    names = {name: short[name] for name in engine.turn_names}
    data = bytearray()
    await ws.send_json(dict(type="ready", protocol=PROTOCOL))
    async for msg in ws:
        if msg.type == WSMsgType.TEXT:
            try:
                control = message(msg.data)
                if set(control) != {"type", "value"} or control["type"] != "playing" or type(control["value"]) is not bool:
                    raise ValueError()
                playing = control["value"]
            except (ValueError, RecursionError):
                await fail(ws, "bad_control")
                return
        elif msg.type == WSMsgType.BINARY:
            if not msg.data or len(msg.data) % 2:
                await fail(ws, "bad_pcm")
                return
            data.extend(msg.data)
            if preroll and len(data) >= LOOKAHEAD * 2:
                # 提交前先标为已用。即便 await 被取消，工作线程也可能写入来电状态。
                consume()
                await loop.run_in_executor(executor, engine.run_preroll_tail, take(data, LOOKAHEAD))
                preroll = False
            while len(data) >= SAMPLES * 2:
                start = monotonic()
                raw = await loop.run_in_executor(executor, engine.step, take(data, SAMPLES), playing)
                tick = result_tick(raw, names, voice, index, playing, 1000 * (monotonic() - start))
                await ws.send_json(tick)
                index += 1
        else:
            return


def take(data, count):
    samples = np.frombuffer(data[:2 * count], dtype="<i2").astype(np.float32) / 32768.0
    del data[:2 * count]
    return samples


async def fail(ws, code):
    if not ws.closed:
        await ws.send_json(dict(type="error", code=code))
        await ws.close()


def application(pool, short, voice, bits, *, initializer=None):
    app = web.Application(middlewares=[local_only])
    live: set[web.WebSocketResponse] = set()

    async def health(_request):
        busy = pool.slot.locked()
        ready, preparing = pool.status() if isinstance(pool, PreparedPool) else (True, False)
        return web.json_response(dict(ok=ready, preparing=preparing, protocol=PROTOCOL, backend="MLX Metal",
                                      model="fishaudio/realtime1-mini-atd", text_bits=bits, tick_ms=TICK,
                                      sessions=max(len(live), int(busy)), draining=not live and busy,
                                      max_sessions=pool.max_calls, pid=os.getpid()),
                                 headers={"Cache-Control": "no-store"})

    async def session(request):
        ws = web.WebSocketResponse(heartbeat=20, compress=False, max_msg_size=65536)
        if request.query.get("sr", str(RATE)) != str(RATE) or not ws.can_prepare(request).ok:
            raise web.HTTPBadRequest()
        # 请求断开后 GPU 算子可能仍在执行。仅在工作线程排空后归还模型席位。
        lease = pool.open()
        if lease is None:
            raise web.HTTPServiceUnavailable()
        executor = ThreadPoolExecutor(1, thread_name_prefix="atd-call", initializer=initializer)
        engine = lease

        def consume():
            nonlocal lease
            lease = engine

        try:
            await ws.prepare(request)
            live.add(ws)
            if isinstance(pool, PreparedPool):
                engine = await asyncio.shield(asyncio.wrap_future(engine))
            else:
                await asyncio.get_running_loop().run_in_executor(executor, engine.run_preroll_head)
            await stream(ws, engine, executor, short, voice, consume)
        except ConnectionError:
            pass
        except Exception:
            await fail(ws, "detector_error")
        finally:
            live.discard(ws)
            if isinstance(pool, PreparedPool) and lease is pool.pending:
                pool.close(lease)
            else:
                # 排在最后一次推理之后。初始化失败的工作线程也必须归还席位。
                try:
                    drained = executor.submit(lambda: None)
                except RuntimeError:
                    pool.close(lease)
                else:
                    drained.add_done_callback(lambda _done: pool.close(lease))
            executor.shutdown(wait=False)
        return ws

    async def shutdown(_app):
        for ws in list(live):
            await ws.close(code=1001)

    app.router.add_get("/health", health)
    app.router.add_get("/v1/atd/session", session)
    app.on_shutdown.append(shutdown)
    return app


def create(bits):
    import torch
    from atd_mlx import InferenceWorker, Stream
    from atd_server.events import SHORT, VOICE
    torch.set_num_threads(1)
    worker = InferenceWorker(bits)
    pool = PreparedPool(lambda: Stream(worker))
    app = application(pool, SHORT, VOICE, bits, initializer=lambda: torch.set_num_threads(1))
    app.on_startup.append(pool.startup)
    app.on_cleanup.append(pool.stop)
    app.on_cleanup.append(worker.shutdown)
    return app


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=19300)
    parser.add_argument("--bits", type=int, choices=(4, 8, 16), default=8)
    args = parser.parse_args()
    serve(create(args.bits), args.port)
