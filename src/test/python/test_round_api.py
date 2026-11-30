"""用本机回执夹具验证 Agent 实际命令行的 UTF-8 管道和目标编号核对。"""

import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer


CLIENT = Path(__file__).resolve().parents[3] / ".agents/skills/slow-sql-round-report/scripts/round_api.py"


class ReceiptHandler(BaseHTTPRequestHandler):
    def do_PUT(self):
        self.server.received = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        data = {"runId": 21, "targetId": self.server.receipt_target, "status": self.server.received["status"]}
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps({"code": 200, "data": data}).encode())

    def log_message(self, fmt, *args):
        pass


class RoundClientTest(unittest.TestCase):
    def submit(self, receipt_target):
        entry = {"runId": 21, "targetId": 34, "status": "NEEDS_EVIDENCE",
                 "summary": "缺少执行参数", "weeklyNote": "本周待补代表性参数"}
        with HTTPServer(("127.0.0.1", 0), ReceiptHandler) as server:
            server.receipt_target = receipt_target
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                env = dict(os.environ, AXONLINK_BASE_URL=f"http://127.0.0.1:{server.server_port}",
                           DII_SLOW_SQL_AGENT_TOKEN="local-test", PYTHONIOENCODING="gbk", NO_PROXY="127.0.0.1")
                result = subprocess.run([sys.executable, str(CLIENT), "submit", "-"], env=env,
                                        input=json.dumps(entry, ensure_ascii=False).encode("utf-8"),
                                        capture_output=True, timeout=15)
            finally:
                server.shutdown()
                worker.join()
            self.assertEqual(server.received["weeklyNote"], entry["weeklyNote"])
            return result

    def test_accepts_matching_receipt(self):
        result = self.submit(34)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout)["targetId"], 34)

    def test_rejects_other_targets_success_receipt(self):
        result = self.submit(35)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("回执", result.stderr.decode("utf-8"))


if __name__ == "__main__":
    unittest.main()
