"""HTTP/WS 真回环，仅用替身验证协议与设备隔离，不连接外部服务。"""

import asyncio
import io
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from aiohttp import WSServerHandshakeError
from aiohttp.test_utils import TestClient, TestServer

import detector
import speech


class MockModels:
    def __init__(self):
        self.calls = []
        self.entered = asyncio.Event()
        self.released = asyncio.Event()
        self.released.set()
        self.closed = False
        self.deferred_asr = False
        self.output: bytes | Exception = b"\x01\x00" * 480

    async def load(self):
        pass

    def close(self):
        self.closed = True

    async def recognize(self, stop, pcm):
        self.calls.append(("asr", pcm))
        self.entered.set()
        self.stop = stop
        await self.released.wait()
        return "周五"

    async def short(self, stop, pcm):
        self.calls.append(("short", pcm))
        return "等一下"

    async def speak(self, stop, text, lang, speed):
        self.calls.append(("tts", text, lang, speed))
        if isinstance(self.output, Exception):
            raise self.output
        return self.output


class Speech(unittest.IsolatedAsyncioTestCase):
    audio = bytes(640)
    sentence = {"text": "您好。", "lang": "zh", "speed": 0.7}

    async def asyncSetUp(self):
        self.models = MockModels()
        self.client = TestClient(TestServer(speech.application(self.models)))
        await self.client.start_server()

    async def asyncTearDown(self):
        self.models.released.set()
        await self.client.close()
        self.assertTrue(self.models.closed)

    async def test_health_and_three_calls(self):
        status = await (await self.client.get("/health")).json()
        self.assertEqual(status["asr_decode"], "standard")
        self.models.deferred_asr = True
        self.assertEqual((await (await self.client.get("/health")).json())["asr_decode"], "deferred")
        self.assertEqual((status["protocol"],status["input_hz"],status["output_hz"]),
                         ("atd-inference/1",16000,24000))
        for path, text in (("/v1/asr", "周五"), ("/v1/short-asr", "等一下")):
            response = await self.client.post(path, data=self.audio)
            self.assertEqual(await response.json(), {"text":text})
            self.assertEqual(response.headers["Cache-Control"], "no-store")
        response = await self.client.post("/v1/tts", json=self.sentence)
        self.assertEqual(response.content_type, speech.PCM)
        self.assertEqual(await response.read(), self.models.output)
        self.assertEqual(self.models.calls, [("asr", self.audio), ("short", self.audio),
                                             ("tts", "您好。", "zh", 0.7)])

    async def test_rejects_browsers_and_no_legacy_session(self):
        for headers in ({"Origin":"http://127.0.0.1"}, {"Host":"example.invalid"}):
            self.assertEqual((await self.client.get("/health", headers=headers)).status,403)
        self.assertEqual((await self.client.get("/speech")).status,404)
        self.assertEqual((await self.client.post("/v1/tts", json={"instruction":"ignored"})).status,400)
        self.assertEqual(self.models.calls, [])

    async def test_invalid_audio_and_limits(self):
        for pcm, status in ((b"",400),(b"z",422),(bytes(638),422),
                            (bytes(speech.ASR_MAX+640),413)):
            response = await self.client.post("/v1/asr",data=io.BytesIO(pcm) if pcm else pcm)
            self.assertEqual(response.status,status)
        self.assertEqual((await self.client.post("/v1/asr",json={})).status,415)
        self.assertFalse(self.models.calls)
        valid = await self.client.post("/v1/asr",data=io.BytesIO(bytes(speech.ASR_MAX)))
        self.assertEqual(valid.status,200)

    async def test_invalid_tts_and_disabled_controls(self):
        for field, value in (("text"," "),("text","a"*1501),("text","\u0000"),("text","\ud800"),
                             ("lang","xx"),("speed",True),("speed",1.2),("history",[])):
            data = {**self.sentence,field:value}
            self.assertEqual((await self.client.post("/v1/tts",json=data)).status,400)
        for malformed in (b"\xff",b'{"text":"a","text":"b","lang":"en","speed":1}', b'[]'):
            res = await self.client.post("/v1/tts", data=malformed,headers={"Content-Type":"application/json"})
            self.assertEqual(res.status,400)
        self.assertFalse(self.models.calls)

    async def test_no_secret_in_failure_or_invalid_wave(self):
        for output in (b"", bytes(480), b"odd", bytes(speech.TTS_MAX+2)):
            self.models.output=output
            self.assertEqual((await self.client.post("/v1/tts",json=self.sentence)).status,422)
        self.models.output = RuntimeError("sensitive detail")
        res = await self.client.post("/v1/tts", json=self.sentence)
        self.assertEqual(res.status,503)
        self.assertNotIn("sensitive",await res.text())

    async def test_queue_bounded_and_short_independent(self):
        self.models.released.clear()
        tasks = [asyncio.create_task(self.client.post("/v1/asr",data=self.audio)) for _ in range(4)]
        try:
            done, pending = await asyncio.wait(tasks,timeout=1,return_when=asyncio.FIRST_COMPLETED)
            self.assertEqual(len(done),1)
            self.assertEqual(done.pop().result().status,503)
            self.assertEqual(len(self.models.calls),1)
            short = await self.client.post("/v1/short-asr",data=self.audio)
            self.assertEqual(await short.json(),{"text":"等一下"})
        finally:
            self.models.released.set()
            await asyncio.gather(*tasks)
        self.assertEqual({item.result().status for item in pending},{200})

    async def test_http_timeout_preserves_single_owner(self):
        async with TestClient(TestServer(speech.application(self.models,timeout=.1))) as client:
            self.models.released.clear()
            try:
                async with client.post("/v1/asr",data=self.audio) as response:
                    self.assertEqual(response.status,504)
                self.assertTrue(self.models.stop.is_set())
                async with client.post("/v1/tts",json=self.sentence) as response:
                    self.assertEqual(response.status,504)
                self.assertEqual(len(self.models.calls),1)
            finally:
                self.models.released.set()
            self.assertEqual((await client.post("/v1/tts",json=self.sentence)).status,200)

    async def test_timeout_and_cancel_retain_running_device(self):
        self.models.released.clear()
        device = speech.Device()
        with self.assertRaises(asyncio.TimeoutError):
            async with asyncio.timeout(.04):
                await device.infer(self.models.recognize, self.audio)
        self.assertTrue(self.models.stop.is_set())
        self.assertTrue(device.lock.locked())
        waiter = asyncio.create_task(device.infer(self.models.recognize, self.audio))
        await asyncio.sleep(0)
        waiter.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await waiter
        self.models.released.set()
        await asyncio.wait_for(device.infer(self.models.recognize,self.audio),1)
        self.assertEqual(len(self.models.calls),2)


LABELS = {"a":"eager","b":"turn_end","c":"speak","d":"taken","e":"resumed","f":"backchannel"}


class MockEngine:
    turn_names = tuple(LABELS)

    def __init__(self):
        self.parts=[]

    def run_preroll_head(self):
        self.parts.append("head")

    def run_preroll_tail(self,audio):
        self.parts.append(len(audio))

    def step(self,audio,playing):
        self.parts.append((len(audio),playing))
        return SimpleNamespace(decoded_token="b",raw_token="c",aggregated_token="d",
                               aggregator_rule="ok",state_machine_rule="model",
                               probs=(.1,.5,.1,.05,.2,.05),
                               reset_due=SimpleNamespace(reason="soft",ctx_chunks=16) if playing else None)


class MockPool:
    max_calls=1

    def __init__(self):
        self.slot=threading.Lock()
        self.engine=MockEngine()

    def open(self):
        return self.engine if self.slot.acquire(False) else None

    def close(self, engine):
        self.slot.release()


class ZeroContext(unittest.IsolatedAsyncioTestCase):
    async def test_unconsumed_connections_share_one_preroll_even_while_preparing(self):
        release = threading.Event()
        calls = []

        def factory():
            calls.append(1)
            if len(calls) > 1 and not release.wait(5):
                raise TimeoutError()
            return MockEngine()

        pool = detector.PreparedPool(factory)
        try:
            await pool.startup(None)
            pool.close(await asyncio.wrap_future(pool.open()))
            pending = pool.pending
            app = detector.application(pool, LABELS, ("speak","taken","resumed","backchannel"), 8)
            async with TestClient(TestServer(app)) as client:
                status = await (await client.get("/health")).json()
                self.assertFalse(status["ok"])
                self.assertTrue(status["preparing"])
                # 连接已经升级，服务端仍在等上一次通话结束后的预滚。主动断开传输。
                for _ in range(3):
                    ws = await client.ws_connect("/v1/atd/session?sr=16000")
                    try:
                        await asyncio.wait_for(ws.close(), timeout=.05)
                    except TimeoutError:
                        pass
                    async with asyncio.timeout(1):
                        while pool.slot.locked():
                            await asyncio.sleep(.005)
                    self.assertIs(pool.pending, pending)
            for _ in range(20):
                lease = pool.open()
                self.assertIs(lease, pending)
                pool.close(lease)
            release.set()
            await pool.startup(None)
            self.assertEqual(pool.status(), (True, False))
            self.assertEqual(len(calls), 2)
        finally:
            release.set()
            await pool.stop(None)

    async def test_empty_calls_reuse_ready_engine_but_audio_rotates_and_failed_prepare_is_visible(self):
        calls = []

        def factory():
            calls.append(1)
            if len(calls) == 2:
                raise ValueError("synthetic")
            return MockEngine()

        pool = detector.PreparedPool(factory)
        app = detector.application(pool, LABELS, ("speak","taken","resumed","backchannel"), 8)
        app.on_startup.append(pool.startup)
        app.on_cleanup.append(pool.stop)
        url = "/v1/atd/session?sr=16000"
        async with TestClient(TestServer(app)) as client:
            initial = pool.pending
            for size in (0, 100, 478, 17 * 640):
                ws = await client.ws_connect(url)
                self.assertEqual((await ws.receive_json(timeout=1))["type"], "ready")
                if size:
                    await ws.send_bytes(bytes(size))
                if size >= 480:
                    self.assertEqual((await ws.receive_json(timeout=1))["type"], "tick")
                await ws.close()
                async with asyncio.timeout(1):
                    while pool.slot.locked():
                        await asyncio.sleep(.005)
                if size < 480:
                    self.assertIs(pool.pending, initial)
            with self.assertRaises(ValueError):
                await asyncio.wrap_future(pool.pending)
            status = await (await client.get("/health")).json()
            self.assertFalse(status["ok"])
            self.assertFalse(status["preparing"])
            self.assertEqual(len(calls), 2)
            # 失败后只按新连接重试一次，旧来电的引擎无论如何都不能交给下一通。
            ws = await client.ws_connect(url)
            self.assertEqual((await ws.receive_json(timeout=1))["type"], "ready")
            self.assertEqual(len(calls), 3)
            self.assertTrue((await (await client.get("/health")).json())["ok"])
            self.assertEqual(pool.pending.result().parts, ["head"])
            await ws.close()

    async def test_only_zero_context_is_prepared_and_no_caller_state_is_reused(self):
        pool = detector.PreparedPool(MockEngine)
        try:
            await pool.startup(None)
            first = await asyncio.wrap_future(pool.open())
            self.assertEqual(first.parts, ["head"])
            self.assertIsNone(pool.open())
            first.run_preroll_tail(bytes(240))
            pool.close(first)
            second = await asyncio.wrap_future(pool.open())
            self.assertIsNot(first, second)
            self.assertEqual(second.parts, ["head"])
            pool.close(second)
        finally:
            await pool.stop(None)


class Detector(unittest.IsolatedAsyncioTestCase):
    url="/v1/atd/session?sr=16000"

    async def asyncSetUp(self):
        self.pool = MockPool()
        app = detector.application(self.pool, LABELS, ("speak","taken","resumed","backchannel"), 8)
        self.client = TestClient(TestServer(app))
        await self.client.start_server()

    async def asyncTearDown(self):
        await self.client.close()

    async def test_ticks_and_playback_metadata_no_events(self):
        status = await (await self.client.get("/health")).json()
        self.assertEqual(status["protocol"],"atd-detector/1")
        self.assertEqual((status["sessions"],status["draining"],status["tick_ms"],status["text_bits"]),
                         (0, False, 320, 8))
        ws=await self.client.ws_connect(self.url)
        self.assertEqual(await ws.receive_json(), {"type":"ready","protocol":"atd-detector/1"})
        # 17 帧包含首拍和 15 毫秒前视。后续 16 帧正好再跨过一拍。
        for _ in range(17):
            await ws.send_bytes(bytes(640))
        await ws.send_json({"type":"playing","value":True})
        await ws.send_bytes(bytes(16*640))
        one,two=await ws.receive_json(timeout=1),await ws.receive_json(timeout=1)
        self.assertEqual((one['k'],one['end_ms'],one['playing']), (0,320,False))
        self.assertEqual((two['k'],two['end_ms'],two['playing']), (1,640,True))
        self.assertEqual(self.pool.engine.parts,["head",240,(5120,False),(5120,True)])
        self.assertNotIn("context_reset",one)
        self.assertEqual(two["context_reset"],{"reason":"soft","ctx_ticks":16})
        for tick in (one,two):
            self.assertNotIn("events",tick)
            self.assertEqual((tick["raw"],tick["agg"],tick["token"]),("speak","taken","turn_end"))
            self.assertEqual((tick["p_eot"],tick["p_speak"]),(.6,.4))
        await ws.close()

    async def test_engine_error_releases_without_transcript(self):
        def fail(_pcm, _playing):
            raise RuntimeError("sensitive detail")
        self.enterContext(patch.object(self.pool.engine, "step", fail))
        ws=await self.client.ws_connect(self.url)
        await ws.receive_json()
        await ws.send_bytes(bytes(17*640))
        self.assertEqual(await ws.receive_json(timeout=1),{"type":"error","code":"detector_error"})
        await ws.close()
        async with asyncio.timeout(1):
            while self.pool.slot.locked():
                await asyncio.sleep(.005)
        self.assertEqual((await (await self.client.get("/health")).json())["sessions"],0)

    async def test_rejects_bad_handshake_busy_and_reuses_slot(self):
        for url,headers,status in (("/v1/atd/session?sr=8000",{},400),
                                    (self.url,{"Origin":"http://localhost"},403)):
            with self.assertRaises(WSServerHandshakeError) as err:
                await self.client.ws_connect(url, headers=headers)
            self.assertEqual(err.exception.status,status)
        for payload,code in ((b'x',"bad_pcm"),('{"type":"playing","value":1}',"bad_control"),
                             ('{"type":"turn_end"}',"bad_control")):
            ws=await self.client.ws_connect(self.url)
            self.assertEqual((await ws.receive_json())['type'],"ready")
            with self.assertRaises(WSServerHandshakeError) as err:
                await self.client.ws_connect(self.url)
            self.assertEqual(err.exception.status,503)
            if isinstance(payload,bytes):
                await ws.send_bytes(payload)
            else:
                await ws.send_str(payload)
            self.assertEqual((await ws.receive_json())["code"],code)
            await ws.close()
            async with asyncio.timeout(1):
                while self.pool.slot.locked():
                    await asyncio.sleep(.005)


if __name__ == "__main__":
    unittest.main()
