"""CCBS 慢 SQL 轮次 Agent 客户端，仅使用 Python 标准库。"""

import argparse
import json
import os
import sys
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        # 自定义凭据仅交给宿主配置的地址。
        return None


def connection_settings():
    origin = os.environ.get("AXONLINK_BASE_URL")
    token = os.environ.get("DII_SLOW_SQL_AGENT_TOKEN")
    if origin is not None or token is not None:
        if not (origin and origin.strip() and token and token.strip()):
            raise ValueError("请同时设置 AXONLINK_BASE_URL 和 DII_SLOW_SQL_AGENT_TOKEN，或都取消后使用 agent.local.json")
    else:
        # 配置随 Skill 安装。工作目录可能由任意调用方指定。
        config = Path(__file__).resolve().parents[1] / "agent.local.json"
        try:
            with config.open(encoding="utf-8-sig") as stream:
                settings = json.load(stream)
        except FileNotFoundError:
            raise ValueError("请在本 Skill 目录配置 agent.local.json，或同时设置平台地址和口令环境变量") from None
        except (UnicodeError, json.JSONDecodeError):
            raise ValueError("agent.local.json 须为 UTF-8 编码的有效 JSON") from None
        if not isinstance(settings, dict):
            raise ValueError("agent.local.json 须为含 baseUrl 和 token 的 JSON 对象")
        origin, token = settings.get("baseUrl"), settings.get("token")
        if not isinstance(origin, str) or not isinstance(token, str) or not (origin.strip() and token.strip()):
            raise ValueError("请在 agent.local.json 中填写非空字符串 baseUrl 和 token")

    # 先校验请求头可传输字符，避免底层 HTTP 库将无效的口令原样放入异常消息。
    if any(ord(char) < 32 or ord(char) == 127 or ord(char) > 255 for char in token):
        raise ValueError("Agent 口令含有 HTTP 请求头不支持的字符")
    origin = origin.rstrip("/")
    parsed = urlsplit(origin)
    if (parsed.scheme not in {"https", "http"} or not parsed.hostname
            or parsed.username is not None or parsed.password is not None
            or parsed.query or parsed.fragment):
        raise ValueError("请填写有效的平台地址，可含反向代理前缀")
    return origin, token


def request(method, path, payload=None, query=None):
    origin, token = connection_settings()
    url = origin + "/api/ai/dao-index/slow-sql/ai/agent" + path
    if query:
        url += "?" + urlencode(query)
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload is not None else None
    headers = {"X-Slow-Sql-Agent-Token": token, "Accept": "application/json"}
    if body is not None:
        headers["Content-Type"] = "application/json; charset=utf-8"
    req = Request(url, data=body, method=method, headers=headers)
    try:
        with build_opener(NoRedirect()).open(req, timeout=120) as response:
            envelope = json.load(response)
    except HTTPError as error:
        try:
            message = json.load(error).get("message")
        except (ValueError, AttributeError):
            message = None
        detail = str(message or "平台请求未成功").replace(token, "[已隐藏]")
        raise ValueError("HTTP {}：{}".format(error.code, detail)) from None
    if not isinstance(envelope, dict):
        raise ValueError("平台返回的内容缺少响应对象")
    if envelope.get("code") != 200:
        detail = str(envelope.get("message", envelope.get("code"))).replace(token, "[已隐藏]")
        raise ValueError("平台拒绝请求：{}".format(detail))
    if not isinstance(envelope.get("data"), dict):
        raise ValueError("平台成功响应缺少轮次分析数据")
    return envelope["data"]


def positive_id(value):
    if isinstance(value, bool) or not str(value).isascii() or not str(value).isdigit() or int(value) < 1:
        raise ValueError("编号必须为正整数")
    return int(value)


def submit(filename):
    if filename == "-":
        entry = json.load(sys.stdin.buffer)
    else:
        with open(filename, encoding="utf-8-sig") as stream:
            entry = json.load(stream)
    if not isinstance(entry, dict):
        raise ValueError("单条结果须为 JSON 对象")
    run_id = positive_id(entry["runId"])
    target_id = positive_id(entry["targetId"])
    body = {field: entry[field] for field in ("status", "summary", "weeklyNote")}
    for field in ("evidence", "recommendation", "acceptance"):
        body[field] = entry.get(field)
    receipt = request("PUT", f"/runs/{run_id}/targets/{target_id}/result", body)
    if (receipt.get("runId"), receipt.get("targetId"), receipt.get("status")) != (
        run_id, target_id, body["status"]
    ):
        raise ValueError("平台回执与提交的任务、目标或状态不一致，请核对目标清单后续作")
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    rounds = actions.add_parser("rounds")
    targets = actions.add_parser("targets")
    targets.add_argument("run_id", type=int)
    for command in (rounds, targets):
        command.add_argument("--page", type=int, default=1)
        command.add_argument("--size", type=int, default=50)
    start = actions.add_parser("open")
    for arg in ("round", "environment", "week-start", "skill-version"):
        start.add_argument("--" + arg, required=True)
    start.add_argument("--source-version", type=int, required=True, help="rounds 列出的输入版本，存量轮次可为 0")
    start.add_argument("--revision", type=int, default=1)
    put = actions.add_parser("submit")
    put.add_argument("file", help="带 runId 和 targetId 的单条 JSON，- 表示标准输入")
    args = parser.parse_args()
    if args.action == "open":
        data = request("POST", "/runs", {
            "round": args.round, "environment": args.environment, "weekStart": args.week_start,
            "skillVersion": args.skill_version, "analysisRevision": args.revision,
            "sourceVersion": args.source_version,
        })
        if data.get("sourceVersion") != args.source_version or not data.get("runId"):
            raise ValueError("平台未返回对应输入版本的任务编号，请重新读取轮次")
    elif args.action == "submit":
        data = submit(args.file)
    else:
        path = "/rounds" if args.action == "rounds" else f"/runs/{positive_id(args.run_id)}/targets"
        data = request("GET", path, query={"page": args.page, "size": args.size})
    print(json.dumps(data, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    # Agent 通过管道读取中文 JSON；Windows 的重定向输出可能使用本地代码页。
    if not sys.stdout.isatty():
        sys.stdout.reconfigure(encoding="utf-8")
    if not sys.stderr.isatty():
        sys.stderr.reconfigure(encoding="utf-8")
    try:
        main()
    except (ValueError, KeyError, OSError, URLError) as exc:
        sys.exit(str(exc))
