"""两个模型端点仅接受 Java 中控的本机请求。"""

import json
import logging

from aiohttp import web

HOST = "127.0.0.1"


@web.middleware
async def local_only(request, handler):
    sock = request.transport.get_extra_info("sockname")
    if (request.remote != HOST or request.headers.get("Host") != f"{HOST}:{sock[1]}"
            or "Origin" in request.headers):
        raise web.HTTPForbidden()
    if "Content-Encoding" in request.headers:
        raise web.HTTPUnsupportedMediaType()
    return await handler(request)


def fields(pairs):
    data = dict(pairs)
    if len(data) != len(pairs):
        raise ValueError("duplicate key")
    return data


def message(text):
    data = json.loads(text, object_pairs_hook=fields)
    if type(data) is not dict:
        raise ValueError("expected object")
    return data


def serve(app, port):
    if not 1024 <= port <= 65535:
        raise SystemExit("端口超出允许范围")
    # 不把请求行、音频、合成文本或供应商异常写到日志。
    logging.getLogger("aiohttp.server").disabled = True
    web.run_app(app, host=HOST, port=port, access_log=None, handler_cancellation=True)
