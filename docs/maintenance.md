# PurrCat 工程维护

[项目规则](../AGENTS.md)负责开发流程。[应用内维护](super-agent-testing.md)负责用户授权的巡检计划。仓库检查不会启动用户环境、调用模型、升级组件或推送代码。

## 从改动确定验证范围

在仓库根目录使用 Python 3.10 及以上、Node.js 24、JDK 17 和 Android SDK 36。工作区与归档测试还会调用 Git、ripgrep、zip 和 unzip。打包还需要[离线组件](building.md)。

```sh
python3 tools/regressions.py plan
python3 tools/regressions.py plan --all --json
python3 tools/regressions.py plan app/src/main/java/com/galiais/agent/ui/Theme.kt
python3 tools/regressions.py plan --base origin/main --json
python3 tools/regressions.py review
```

默认检查暂存、未暂存和未跟踪文件。指定基准时还包括该提交与 HEAD 的差异，改名会检查新旧两个路径。只指定路径可在改动前预演。审查分支时可传入共同祖先作为基准。`--all` 检查全仓文件。未归类的应用、运行时或桌面源码需先补齐归属再通过检查。

[矩阵](../tools/maintenance.json)的路径相对仓库根目录。主应用 Kotlin 路径省略 `app/src/main/java/com/galiais/agent/`。匹配区分大小写，星号可跨目录。一个文件可影响多组测试。每个 JUnit 测试类至少登记一次。新增或移动测试时同步核实路径、所在模块和用户入口。矩阵覆盖测试类，功能覆盖仍需根据调用链判断。

| 审查优先级 | 确认缺陷时看什么 | 处理 |
| --- | --- | --- |
| P0 | 越权、数据损失、错误交付或无法恢复 | 优先止损，验证隔离、恢复和失败分支 |
| P1 | 关键功能不可用、错误结果、明显卡顿或状态丢失 | 复现真实入口并检查相邻路径 |
| P2 | 局部体验、文案、可维护性 | 核实同类入口并保留对照 |

计划中的优先级只安排审查顺序。共享基础组件、未归类路径和实际调用者需要人工复核。确认的缺陷写明现象、影响、触发条件和可重复的验证。复发时更新[历史记录](../LESSONS.md)，检查旧测试漏掉的状态。

## 基础检查和证据

```sh
python3 tools/regressions.py verify
python3 tools/regressions.py check
python3 tools/regressions.py summary
```

- `verify` 检查规则入口、技能引用、测试注解、矩阵和登记用例。跨提交时给 `verify` 或 `check` 传入 `--base`，核对旧登记有没有被移除。
- `check` 运行维护工具自测、临时 HOME 下的 Node 自测与专项测试、全部 Debug 单测，编译设备测试，并检查变更。检查期间源码发生变化会失败。报告在 `app/build/reports/maintenance/check.json`。失败或中断不沿用上次通过结果。
- `summary` 校验当前工作区与基础检查是否匹配。它不代表设备验收。单独使用 `report Debug` 或 `report Release` 只核对已有 Gradle 报告的完整性，须结合对应构建的退出状态判断。
- 修改桌面原生端还需在 `pc-agent-native` 执行 `go test ./...`。Linux 的结果不能证明其他系统的专有功能。
- 维护工具回归可单独执行 `python3 tools/test_regressions.py`。新增历史用例须在对应入口真实执行。避免在测试中触及用户账号、真实工作树或远端服务。

## 设备验收

按[真机指南](device-testing.md)选择测试入口。先结束上一批并保存结果。以聊天顶部为例，以下用例使用独立虚拟屏。

```sh
python3 tools/regressions.py device-plan ChatTopEdgeTest
```

1. 命令只构建独立包和登记本次批次。核对包名、签名、目标和授权后按指南安装。真机需要有效的运行环境或专门配置时，选择对应场景参数。使用真实运行环境的批次须显式传入 `--live-runtime`。不要混用运行条件不同的测试。
2. 使用末行生成的 `-e` 参数替换原来的类名和运行环境参数。运行 `adb shell am instrument -w`，添加生成的参数、场景专用参数和运行器 `com.galiais.agent.acceptance.test/com.galiais.agent.acceptance.DeviceAcceptanceRunner`。只有明确使用虚拟屏的测试才适合在用户使用设备时运行。
3. 保存并核对报告。

```sh
adb pull /sdcard/Android/data/com.galiais.agent.acceptance/files/device-acceptance/result.json app/build/reports/maintenance/result.json
python3 tools/regressions.py device-report app/build/reports/maintenance/result.json
```

报告绑定本次批次、实际安装的两个 APK、运行模式与所选方法。缺项、跳过、失败、版本不符和重复导入都会失败。通过后保留 `device-批次号.json`。它只证明对应包和所选方法在该设备上通过。代码变化后重新构建并按影响范围复测。原始结果可能含测试日志，分享前先脱敏。

## 界面与性能

用同一设备配置和同一运行器取得[四种模式截图及逐帧数据](device-testing.md)。保留原始基准，比较输出写入 `app/build/reports/maintenance/diff`。帧预算和允许的超时率取自本次验收前已确认的目标。

```sh
python3 tools/regressions.py visual --baseline "$REFERENCE" "$CURRENT"
python3 tools/regressions.py visual --frames "$FRAMES" --budget-ns "$BUDGET_NS" --max-miss "$MAX_MISS_PERCENT"
```

截图缺失、尺寸不符或变化超过既有阈值会失败。帧报告缺失、重复、记录丢失或超时率超过目标也会失败。截图比较仅覆盖这四种样本。动画、真实业务页面、权限弹窗和手势另做行为验收。

## 自动检查

[维护工作流](../.github/workflows/maintenance.yml)在分支推送、拉取请求和手动触发时运行。基础检查使用 Node.js 24，工单验收还会按[组件清单](../runtime/components.json)中的内置 Node.js 版本复测。每周一 UTC 03:25 还运行全量基础检查和上游巡检。仓库管理员可以将 `Project regression` 和 `Native desktop` 设为合并必需检查。只有托管平台启用分支保护后才能强制阻止合并。发布标签还需通过 [Release 报告及安装包校验](../.github/workflows/android.yml)。

执行 `node tools/cli-watch.mjs` 可单独查询上游。Codex、Claude 和 Antigravity 使用当前架构的运行时更新器，Claude 以可配套 SDK 的版本为准。Pi 按需安装，只列出 npm 版本。连接或校验失败显示 `unknown` 并返回非零。发现新版本时查阅发布说明，核实协议、配套文件和摘要，验证迁移、取消、恢复及冷启动后再按授权更新。每次复盘同时核实哪些测试能捕获同类问题，维护规则的变更也要经过测试与审查。
