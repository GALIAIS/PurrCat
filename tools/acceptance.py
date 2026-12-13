"""Bind named Android test runs to the two installed acceptance APKs."""
import hashlib
import json
from pathlib import Path
import re
import secrets
import subprocess

TARGET = "com.galiais.agent.acceptance"
OUTPUT = Path("app/build/outputs/apk")


def hashes(abi):
    def sha256(path):
        digest = hashlib.sha256()
        with path.open("rb") as stream:
            for block in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(block)
        return digest.hexdigest()
    return {"appSha256": sha256(OUTPUT / "debug" / f"app-{abi}-debug.apk"),
            "testSha256": sha256(OUTPUT / "androidTest/debug/app-debug-androidTest.apk")}


def select(selectors, inventory):
    methods, filters = set(), []
    for label in selectors:
        if not re.fullmatch(r"\w+(?:#\w+)?", label):
            raise SystemExit(f"设备用例格式无效 {label}")
        selector = TARGET + "." + label
        selected = {m for m in inventory if m == selector.replace("#", ".") or m.startswith(selector + ".")}
        if not selected or methods.intersection(selected):
            raise SystemExit(f"未知或重复的设备用例 {label}")
        methods.update(selected)
        filters.append(selector)
    if not methods:
        raise SystemExit("未指定设备用例")
    return sorted(methods), ",".join(filters)


def validate(request, result):
    data = result.get("maintenance")
    if not isinstance(data, dict) or result.get("resultCode") != -1 or data.get("ok") is not True:
        raise SystemExit("未取得成功结束的设备验收记录")
    if data.get("target") != TARGET or data.get("runner") != TARGET + ".test":
        raise SystemExit("验收包名不匹配")
    for key in ("run", "appSha256", "testSha256", "liveRuntime"):
        if data.get(key) != request[key]:
            raise SystemExit(f"设备或批次不匹配 {key}")
    methods = request["methods"]
    events = data.get("events")
    if not methods or not isinstance(events, list) or len(events) != 2 * len(methods):
        raise SystemExit("设备测试状态数量不完整")
    passed, running = set(), None
    for event in events:
        if not isinstance(event, dict) or event.get("count") != len(methods):
            raise SystemExit("设备报告用例总数不符")
        method, code = event.get("method"), event.get("code")
        if method not in methods or method in passed or type(code) is not int:
            raise SystemExit(f"意外或重复的用例 {method}")
        if code == 1 and running is None:
            running = method
        elif code == 0 and running == method:
            passed.add(method)
            running = None
        else:
            raise SystemExit(f"设备测试失败、跳过或顺序异常 {method} {code}")
    if passed != set(methods):
        raise SystemExit("设备报告缺少所选用例")
    return sorted(passed)


def visual(args, reports):
    if not args.baseline and not args.frames:
        raise SystemExit("指定基准图和当前图目录，或指定帧数据")
    if args.frames and (not args.budget_ns or args.max_miss is None or not 0 <= args.max_miss <= 100):
        raise SystemExit("请使用既定帧预算和最大超时率")
    if args.baseline:
        subprocess.run(["java", "-Djava.awt.headless=true", "tools/UiSnapshotCheck.java",
                        *args.baseline, reports / "diff"], check=True)
    if args.frames:
        stats = json.loads(subprocess.check_output(
            ["node", "tools/catalog-frames.mjs", "--budget-ns", str(args.budget_ns), *args.frames]))
        print(json.dumps(stats, indent=2))
        sample = stats["fixed"]
        if stats["lostReports"] or 100 * sample["over"] > args.max_miss * sample["samples"]:
            raise SystemExit("存在丢帧报告或超出既定帧预算")


def commands(parser):
    start = parser.add_parser("device-plan", help="构建独立验收包并登记期望执行的设备用例")
    start.add_argument("selectors", nargs="+", help="测试类或 Class#method")
    start.add_argument("--abi", choices=["arm64-v8a", "x86_64"], default="arm64-v8a")
    start.add_argument("--live-runtime", action="store_true")
    parser.add_parser("device-report", help="核对独立包的 result.json").add_argument("result", type=Path)
    ui = parser.add_parser("visual", help="检查同一设备配置的四组截图和帧报告")
    ui.add_argument("--baseline", nargs=2, metavar=("REFERENCE", "CURRENT"))
    ui.add_argument("--frames", nargs="+")
    ui.add_argument("--budget-ns", type=int)
    ui.add_argument("--max-miss", type=float)


def start(args, inventory, build, save):
    methods, selector = select(args.selectors, inventory)
    build(args.abi)
    nonce = secrets.token_hex(16)
    save("request-" + nonce, {"run": nonce, "abi": args.abi, "methods": methods,
                             "liveRuntime": args.live_runtime, **hashes(args.abi)})
    print("请先核对并安装本次独立验收包。根据真机指南补充所选场景的参数。")
    print("-e maintenanceRun", nonce, "-e class", selector, "-e liveRuntime", str(args.live_runtime).lower())


def finish(path, reports, save):
    result = json.loads(path.read_text())
    nonce = result.get("maintenance", {}).get("run", "")
    if not isinstance(nonce, str) or not re.fullmatch("[a-f0-9]{32}", nonce):
        raise SystemExit("设备报告缺少有效的批次标识")
    request_file = reports / ("request-" + nonce + ".json")
    if not request_file.exists():
        raise SystemExit("未登记或已使用的设备批次")
    request = json.loads(request_file.read_text())
    if hashes(request["abi"]) != {k: request[k] for k in ("appSha256", "testSha256")}:
        raise SystemExit("本地验收包已变更，请重新生成计划")
    methods = validate(request, result)
    save("device-" + nonce, {**request, "status": "passed", "sdk": result.get("sdk"),
                             "device": result.get("device"), "android": result.get("android")})
    request_file.unlink()
    print("独立包实测通过", len(methods), "项", nonce)
