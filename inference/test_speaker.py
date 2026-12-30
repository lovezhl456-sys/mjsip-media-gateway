import struct
import unittest
from aiohttp.test_utils import AioHTTPTestCase
from speaker import application, split


class Score:
    def score(self, reference, current):
        return 0.75


class TestSpeaker(AioHTTPTestCase):
    async def get_application(self):
        return application(Score())

    async def test_binary_score_only(self):
        data = struct.pack(">I", 51200) + bytes(51200 + 25600)
        res = await self.client.post("/v1/speaker", data=data)
        self.assertEqual(200, res.status)
        self.assertEqual(struct.pack(">f", .75), await res.read())

    async def test_truncated_or_not_pcm(self):
        for body in (b"abc", struct.pack(">I", 51200) + bytes(51200 + 25599),
                     struct.pack(">I", 1024) + bytes(1024 + 51200)):
            with self.assertRaises(ValueError):
                split(body)
            res = await self.client.post("/v1/speaker", data=body)
            self.assertEqual(422, res.status)
        res = await self.client.post("/v1/speaker", json={"incorrect": True})
        self.assertEqual(415, res.status)
