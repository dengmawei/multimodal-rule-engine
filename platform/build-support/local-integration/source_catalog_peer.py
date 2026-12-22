"""只在回环地址提供固定的外部只读目录，供同步客户端重放。"""

import argparse
import hmac
import json
import os
import re
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

FIXTURES = (Path(__file__).resolve().parents[2]
            / "contract-json/src/test/resources/source-catalog/v1")


def fixture(name):
    return json.loads((FIXTURES / name).read_text(encoding="utf-8"))


def server(token, scenario="complete", port=0):
    if not token or not re.fullmatch(r"[A-Za-z0-9._~-]{16,256}", token):
        raise ValueError("请用 CATALOG_PEER_TOKEN 指定临时回环凭据，至少 16 个 ASCII 令牌字符")

    # 授权边界独立于报文和请求参数。只允许读取外部样本来源。
    path = "/v1/spaces/plant-a/sources/kafka.gateway.BBBBBBBBBBBBBBBBBBBBBQ/catalog"
    pages = [fixture(f"hybrid/{name}.json")
             for name in fixture("hybrid/replay.json")["empty" if scenario == "empty" else "complete"]]
    version = pages[0]["snapshotVersion"]

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def reply(self, status, body):
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def error(self, status, code):
            self.reply(status, {"formatVersion": 1, "code": code, "retryable": status == 503})

        def do_GET(self):
            auth = self.headers.get_all("Authorization", [])
            if len(auth) != 1 or not hmac.compare_digest(
                    auth[0].encode("latin-1"), f"Bearer {token}".encode("ascii")):
                return self.error(401, "UNAUTHENTICATED")

            try:
                url = urlsplit(self.path)
                if url.path != path or url.netloc or url.fragment:
                    return self.error(403, "FORBIDDEN")
                query = parse_qs(url.query, strict_parsing=True, keep_blank_values=True,
                                 max_num_fields=2)
            except ValueError:
                return self.error(400, "INVALID_REQUEST")

            if (set(query) - {"pageNumber", "snapshotVersion"}
                    or any(len(values) != 1 for values in query.values())):
                return self.error(400, "INVALID_REQUEST")
            number = query.get("pageNumber", [""])[0]
            pinned = query.get("snapshotVersion", [None])[0]
            if (not re.fullmatch(r"[1-9][0-9]{0,9}", number)
                    or (number != "1" and pinned is None)
                    or (pinned is not None and not re.fullmatch(r"0|[1-9][0-9]{0,127}", pinned))):
                return self.error(400, "INVALID_REQUEST")
            if pinned is not None and pinned != version:
                return self.error(409, "SNAPSHOT_CHANGED")
            if int(number) > len(pages):
                return self.error(400, "INVALID_REQUEST")

            # 故障开关只在启动时设置。重复页模拟旧响应重达，缺页不能当作空目录。
            if number == "2" and scenario == "unavailable":
                return self.error(503, "SOURCE_UNAVAILABLE")
            if number == "2" and scenario == "gap":
                return self.reply(200, pages[2])
            if number == "2" and scenario == "duplicate" and not self.server.repeated:
                self.server.repeated = True
                return self.reply(200, pages[0])
            self.reply(200, pages[int(number) - 1])

        def do_POST(self):
            self.error(405, "READ_ONLY")

        do_PUT = do_PATCH = do_DELETE = do_POST

    peer = HTTPServer(("127.0.0.1", port), Handler)
    peer.repeated = False
    return peer


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", default="complete",
                        choices=("complete", "gap", "duplicate", "empty", "unavailable"))
    parser.add_argument("--port", type=int, default=0)
    args = parser.parse_args()
    with server(os.environ.get("CATALOG_PEER_TOKEN"), args.scenario, args.port) as peer:
        print(f"http://127.0.0.1:{peer.server_port}", flush=True)
        peer.serve_forever()
