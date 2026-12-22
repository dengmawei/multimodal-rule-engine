"""F1 独立核对文件、HTTP 报文和权限边界，不依赖运行服务。"""

import json
import secrets
import unittest
from contextlib import contextmanager
from http.client import HTTPConnection
from pathlib import Path
from threading import Thread

from source_catalog_file import catalog_pages, read_rows
from source_catalog_peer import FIXTURES, fixture, server

LOCAL = "kafka.plantA.AAAAAAAAAAAAAAAAAAAAAQ"
PATH = "/v1/spaces/plant-a/sources/kafka.gateway.BBBBBBBBBBBBBBBBBBBBBQ/catalog"


class CatalogTest(unittest.TestCase):
    def test_excel_csv_and_json_agree(self):
        expected = [fixture(f"local/page-{i}.json") for i in (1, 2)]
        for ext in ("csv", "xlsx"):
            rows = read_rows(FIXTURES / f"local/catalog.{ext}")
            self.assertEqual(expected, catalog_pages(rows, "plant-a", LOCAL))
            self.assertEqual(4, len(rows) - 1)

    def test_wrong_scope_mixed_versions_or_business_list(self):
        rows = read_rows(FIXTURES / "local/catalog.csv")
        with self.assertRaises(ValueError):
            catalog_pages(rows, "plant-b", LOCAL)
        rows[-1][3] = "4"
        with self.assertRaises(ValueError):
            catalog_pages(rows, "plant-a", LOCAL)
        pairs = read_rows(Path(__file__).parent / "pump-samples/v1/pumps.csv")
        self.assertEqual(["P001", "G1", "D001.inlet", "D001.outlet"], pairs[1][:4])
        with self.assertRaises(ValueError):
            catalog_pages(pairs, "plant-a", LOCAL)

    @contextmanager
    def peer(self, scenario="complete"):
        token = secrets.token_urlsafe()
        with server(token, scenario) as peer:
            worker = Thread(target=peer.serve_forever, args=(0.02,))
            worker.start()

            def request(query, status=200, path=PATH, method="GET", auth=token):
                connection = HTTPConnection("127.0.0.1", peer.server_port, timeout=3)
                try:
                    headers = {"Authorization": f"Bearer {auth}"} if auth else {}
                    connection.request(method, path + "?" + query, headers=headers)
                    response = connection.getresponse()
                    self.assertEqual(status, response.status)
                    self.assertEqual("application/json", response.headers.get_content_type())
                    body = json.loads(response.read())
                    if status != 200:
                        self.assertEqual(fixture("hybrid/errors.json")[str(status)], body)
                    return body
                finally:
                    connection.close()

            try:
                yield request
            finally:
                peer.shutdown()
                worker.join()

    def test_pinned_snapshot_and_reread(self):
        with self.peer() as get:
            one = get("pageNumber=1")
            self.assertEqual("7", one["snapshotVersion"])
            self.assertEqual(one, get("pageNumber=1&snapshotVersion=7"))
            points = []
            for i in (1, 2, 3):
                page = get(f"pageNumber={i}&snapshotVersion=7")
                self.assertEqual(fixture(f"hybrid/page-{i}.json"), page)
                points.extend((row["deviceId"], row["field"]["pointCode"]) for row in page["items"])
            self.assertEqual([(d, p) for d in ("D001", "D002", "D003")
                              for p in ("inlet", "outlet")], points)

    def test_fault_sequences_and_explicit_empty(self):
        for scenario, numbers in (("empty", [1]), ("duplicate", [1, 2, 2, 3]), ("gap", [1, 2])):
            with self.peer(scenario) as get:
                pages = [get("pageNumber=1" if i == 1 else f"pageNumber={i}&snapshotVersion=7")
                         for i in numbers]
                self.assertEqual([fixture(f"hybrid/{name}.json")
                                  for name in fixture("hybrid/replay.json")[scenario]], pages)
                if scenario == "empty":
                    self.assertEqual((0, []), (pages[0]["totalPoints"], pages[0]["items"]))

    def test_denied_requests_return_no_catalog(self):
        with self.peer() as get:
            for status, code, options in (
                    (401, "UNAUTHENTICATED", {"auth": None}),
                    (401, "UNAUTHENTICATED", {"auth": "wrong"}),
                    (403, "FORBIDDEN", {"path": PATH.replace("plant-a", "plant-b")}),
                    (403, "FORBIDDEN", {"path": f"/v1/spaces/plant-a/sources/{LOCAL}/catalog"}),
                    (405, "READ_ONLY", {"method": "PUT"})):
                self.assertEqual({"formatVersion": 1, "code": code, "retryable": False},
                                 get("pageNumber=1", status, **options))

    def test_query_errors_and_transient_failure(self):
        with self.peer("unavailable") as get:
            for query in ("pageNumber=2", "pageNumber=0", "pageNumber=1&pageNumber=2",
                          "pageNumber=1&grant=true", "pageNumber=4&snapshotVersion=7"):
                self.assertEqual("INVALID_REQUEST", get(query, 400)["code"])
            self.assertEqual("SNAPSHOT_CHANGED", get("pageNumber=2&snapshotVersion=6", 409)["code"])
            self.assertEqual({"formatVersion": 1, "code": "SOURCE_UNAVAILABLE", "retryable": True},
                             get("pageNumber=2&snapshotVersion=7", 503))


if __name__ == "__main__":
    unittest.main()
