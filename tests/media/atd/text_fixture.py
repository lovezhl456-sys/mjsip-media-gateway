"""只接受无凭据的本机文字测试请求，合成错误、空流和分段回复。"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import time


class LocalText(ThreadingHTTPServer):
    def __init__(self, port, model):
        super().__init__(("127.0.0.1", port), Stream)
        self.model = model
        self.mode = ""
        self.requests = []

    def reset(self, mode):
        self.mode = mode
        self.requests.clear()


class Stream(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length", -1))
        if ("Authorization" in self.headers or self.path != "/v1/chat/completions"
                or not 0 < length <= 131072):
            self.send_error(400)
            return
        data = json.loads(self.rfile.read(length))
        if data.get("model") != self.server.model or data.get("stream") is not True:
            self.send_error(400)
            return
        messages = data["messages"]
        self.server.requests.append(messages)
        changed = "鞋" in messages[-1]["content"]
        if not changed and self.server.mode == "error":
            self.send_error(503)
            return
        if changed:
            body = "建议穿运动鞋，鞋底防滑，走山路更稳。"
        elif self.server.mode == "empty":
            body = ""
        else:
            body = "出发前先查天气，再准备饮用水和食物。带一件外套，记得检查路况，放好手机和备用电池。"
        events = [dict(choices=[dict(index=0, delta=dict(content=body[i:i+7]))])
                  for i in range(0, len(body), 7)]
        events += [dict(choices=[dict(index=0, delta={}, finish_reason="stop")]),
                   dict(choices=[], usage=dict(prompt_tokens=21, completion_tokens=32 if body else 0))]
        chunks = [("data: " + json.dumps(dict(pkt, model=self.server.model), ensure_ascii=False)
                   + "\n\n").encode() for pkt in events] + [b"data: [DONE]\n\n"]
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Content-Length", str(sum(map(len, chunks))))
        self.end_headers()
        try:
            for chunk in chunks:
                self.wfile.write(chunk)
                self.wfile.flush()
                time.sleep(0.015)
        except (BrokenPipeError, ConnectionResetError):
            pass
