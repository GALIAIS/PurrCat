---
name: purrcat-runtime
description: 修改 PurrCat 的 CLI 清单、Agent 适配、安装更新、协议与网关、PRoot、Root、插件、终端或桌面连接时使用。核实协议兼容、迁移和隔离行为。
---

# PurrCat 运行时开发

核对[子系统索引](../../../docs/subsystems.md)、[组件构建](../../../docs/building.md)和[设备验收](../../../docs/device-testing.md)。从实际启动命令追踪到 Android 最后消费事件的位置。

- **组件**。核对 `runtime/components.json`、下载器、生成资源和最终 APK。固定上游版本、归档成员、摘要及配套关系。覆盖无安装、用户取消、断点续传、摘要错误、升级和冷启动。保留用户已安装版本和显式配置。分别验证原生 CLI 与 Pi。
- **协议**。逐个确认 Codex、Claude Code、Antigravity 与 Pi 的真实字段和结束标记。以脱敏样本验证流式增量、重复、缺失、审批、断线和恢复。只使用公开摘要与工具动作。测试不能把私人推理或密钥写进日志。
- **工作区**。核对 Android 授权、挂载记录、启动脚本和服务代次。PRoot 与 Root 独立验证。没有隔离 Root 环境时明确标记未测。复用已有宿主的设备不得替换或停止正式服务。
- **扩展和连接**。验证配置作用域、未知字段保留、禁用、重载、撤销和恢复。网络测试默认用本地样本与临时用户目录。桌面端变更在 `pc-agent-native` 运行 `go test ./...`，记录实际操作系统。

基础回归运行 `python3 tools/regressions.py check`，其中的 Node 自测和专项测试各用临时 HOME。新增历史用例要确保脚本真实执行并核对完成标记。需要检查上游时运行 `node tools/cli-watch.mjs`。更新失败回退到固定版本时，上游状态仍为未知。在线下载、真实模型调用和离线模拟的结果分别报告。
