---
name: purrcat-review
description: 审查 PurrCat 变更、复盘历史修复、检查合并范围、构建签名 APK、准备标签或核对实际发布结果时使用。
---

# PurrCat 审查与发布

查阅[开发规范](../../../docs/code-standards.md)、[贡献约定](../../../CONTRIBUTING.md)和[构建指南](../../../docs/building.md)。分开记录代码审查、构建、验证、提交和发布。

1. 运行 `python3 tools/regressions.py review` 检查过去一天的提交。指定上次审查提交可用 `python3 tools/regressions.py review <提交>`。核实历史完整性，查看相同路径反复修改的差异、撤销、补丁和漏测入口。频繁修改只提供线索。
2. 逐项对照变更前后行为、失败分支、调用者和原始测试。关注越权、数据丢失、闪退、错误目标、状态覆盖和性能。将确认的问题写回[历史缺陷](../../../LESSONS.md)，高风险问题同时补上规范和检查。
3. 用 `python3 tools/regressions.py summary` 核实本地基础检查是否匹配当前代码。记录基准、当前提交、工作区差异、命令和实际结果。重新合并、修改或更换构建参数后，重新验证受影响的部分。设备验收按批次列出，区分真实通过、跳过和未运行。
4. 需要正式包时，按指南合并执行 Release 单测与打包，执行 `python3 tools/regressions.py report Release`。用 `apksigner verify --print-certs` 和 `zipalign -c -P 16 4` 校验安装包。核对应用 ID、证书摘要、版本、ABI、包内容与 SHA-256。按构建保留对应混淆映射用于诊断，不公开密钥和本机配置。
5. 仅在获授权的范围内操作远端。发布前确认标签未占用、提交匹配、检查通过、发布说明正确。完成后核对远端标签、工作流、Release、APK 和摘要。任一未确认的阶段单列。
