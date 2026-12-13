#!/usr/bin/env python3
"""Plan and run the regression checks documented in AGENTS.md."""
import argparse
import os
from pathlib import Path
import platform
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.galiais.agent"


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def verify():
    required = set()
    for file in [Path("AGENTS.md"), Path("docs/subsystems.md"), *Path(".agents/skills").glob("*/SKILL.md")]:
        for link in re.findall(r"\]\(([^)#]+)", file.read_text()):
            if "://" not in link and not (file.parent / link).exists():
                raise SystemExit(f"{file} 缺少引用 {link}")
    for line in Path("LESSONS.md").read_text().splitlines():
        if not line.startswith(("- JVM ", "- 设备 ", "- Node ")):
            continue
        kind = line.split()[1]
        for name in re.findall(r"`([^`]+)`", line):
            if kind == "Node":
                if not Path(name).is_file():
                    raise SystemExit(f"缺少运行时测试 {name}")
                continue
            source, package = ("test", PACKAGE) if kind == "JVM" else ("androidTest", PACKAGE + ".acceptance")
            owner, method = name.rsplit(".", 1)
            path = Path(f"app/src/{source}/java") / ((package + "." + owner).replace(".", "/") + ".kt")
            if not path.is_file() or not re.search(r"\bfun\s+" + re.escape(method) + r"\s*\(", path.read_text()):
                raise SystemExit(f"缺少回归用例 {name}")
            if kind == "JVM":
                required.add(f"{package}.{name}")
    if not required:
        raise SystemExit("未登记 JVM 回归用例")
    return required


def report(variant, required):
    directory = Path(f"app/build/test-results/test{variant}UnitTest")
    ran, broken = set(), []
    for file in directory.glob("TEST-*.xml"):
        suite = ET.parse(file)
        for case in suite.iter("testcase"):
            name = case.attrib["classname"] + "." + case.attrib["name"]
            if any(case.find(status) is not None for status in ["failure", "error", "skipped"]):
                broken.append(name)
            else:
                ran.add(name)
    missing = required - ran
    if broken or missing:
        raise SystemExit(f"{variant} 失败或跳过 {broken}，未通过登记用例 {sorted(missing)}")
    print(f"{variant} JVM 通过 {len(ran)} 项，已核对 {len(required)} 项历史回归")


def check():
    required = verify()
    with tempfile.TemporaryDirectory(prefix="purrcat-tests-") as home:
        subprocess.run(["node", "tools/self-test.mjs"], check=True, env=dict(os.environ, HOME=home))
    args = ["bash", "gradlew", ":app:testDebugUnitTest", ":app:compileDebugAndroidTestKotlin",
            "-PsolbraidDeviceAcceptance=true"]
    if platform.system() == "Linux" and platform.machine() in ("aarch64", "arm64"):
        args.extend(["-Pkotlin.compiler.execution.strategy=in-process", "--max-workers=3", "-PsolbraidAbis=arm64-v8a"])
        sdk = os.environ.get("ANDROID_HOME")
        if not sdk and Path("local.properties").is_file():
            sdk = next((s[8:] for s in Path("local.properties").read_text().splitlines() if s.startswith("sdk.dir=")), None)
        if sdk and (aapt := Path(sdk) / "build-tools/36.0.0/aapt2").is_file():
            args.append(f"-Pandroid.aapt2FromMavenOverride={aapt}")
    subprocess.run(args, check=True)
    report("Debug", required)
    print("设备测试已编译，实际运行见 docs/device-testing.md")


def main():
    os.chdir(ROOT)
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True, dest="command")
    commands.add_parser("plan").add_argument("paths", nargs="*")
    commands.add_parser("review").add_argument("base", nargs="?")
    commands.add_parser("report").add_argument("variant", choices=["Debug", "Release"])
    commands.add_parser("verify")
    commands.add_parser("check")
    args = parser.parse_args()
    if args.command == "review":
        since = f"{args.base}..HEAD" if args.base else "--since=24 hours ago"
        print(git("log", "--oneline", "--stat", since))
    elif args.command == "plan":
        paths = args.paths or git("ls-files", "--modified", "--others", "--exclude-standard").splitlines()
        print(git("rev-parse", "--short", "HEAD"), len(paths), "个文件")
        for line in Path("docs/subsystems.md").read_text().splitlines():
            refs = re.findall(r"\]\(\.\./([^)]*)\)", line)
            if any(path.startswith(ref) for ref in refs for path in paths):
                print(line.split("|")[1].strip(), line.split("|")[-2].strip())
        print("执行 python3 tools/regressions.py check，按 docs/device-testing.md 验收相关入口")
    elif args.command == "verify":
        print("项目引用有效，登记 JVM 回归", len(verify()), "项")
    elif args.command == "report":
        report(args.variant, verify())
    else:
        check()


if __name__ == "__main__":
    main()
