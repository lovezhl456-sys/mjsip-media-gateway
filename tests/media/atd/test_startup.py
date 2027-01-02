"""本机媒体先启动时，测试仍要等待整个应用接受请求。"""
from io import BytesIO
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

from atd.fault_runtime import startup_ready
from phone import wait_until


def up():
    stream = BytesIO(b'{"status":"UP"}')
    stream.status = 200
    return stream


def failure(code):
    return HTTPError("http://127.0.0.1/actuator/health/readiness", code, "", {}, BytesIO())


class StartupTest(unittest.TestCase):
    @patch("atd.fault_runtime.urlopen")
    def test_media_up_while_application_refuses_traffic(self, request):
        failed = failure(503)
        request.side_effect = [up(), failed, up(), up()]
        self.assertFalse(startup_ready("http://127.0.0.1"))
        self.assertTrue(failed.closed)
        self.assertTrue(startup_ready("http://127.0.0.1"))
        self.assertEqual([row.args[0] for row in request.call_args_list], [
            "http://127.0.0.1/healthz", "http://127.0.0.1/actuator/health/readiness"
        ] * 2)

    @patch("atd.fault_runtime.urlopen")
    def test_unavailable_fails_at_deadline(self, request):
        request.side_effect = [up(), failure(503)]
        with self.assertRaisesRegex(AssertionError, "not ready"):
            wait_until(lambda: startup_ready("http://127.0.0.1"), "not ready", timeout=0)

    @patch("atd.fault_runtime.urlopen")
    def test_wrong_endpoint_and_server_error_propagate(self, request):
        for code in (404, 500):
            with self.subTest(code=code):
                request.side_effect = [up(), failure(code)]
                with self.assertRaisesRegex(RuntimeError, f"readiness.*{code}"):
                    startup_ready("http://127.0.0.1")
