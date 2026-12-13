# Super Agent 使用与验收

## 工单验收与交付

首页「验收」与看板「验收与合并」打开同一弹窗。打开后重新采集变更。直接在当前目录完成的工单由用户确认归档，不执行 Git 合并。隔离工单提供两条路径。

- 留空测试文件，生成拟合入的集成版本，核对差异后选择「人工验收并合并」。没有自动测试结论。
- 输入目标分支已跟踪的 Node 测试文件相对路径，例如 `test/bounds.test.cjs`。确认信任项目后运行所选测试。仅接受 Node 内置测试框架的有效报告。空文件、失败、跳过、待办、中断、超时或缺少报告均不能取得测试通过凭据。修改测试入口后需要另行复核。

本地检查使用内置 Node、临时检出目录、独立环境和文件读取限制。当前不安装依赖，不执行模型提供的命令。含符号链接或子模块的项目需人工验收。项目代码可能联网，Node 权限机制无法隔离恶意程序。仅对可信项目运行测试。报告保存检查路径、工具版本、计数、退出码、时间和 Git 对象标识，不保存原始输出。结果只覆盖所选文件，不代表整套回归。

验收凭据有效期为 30 分钟。候选目录、暂存区、分支、目标提交、集成内容、提交说明、合并方式和测试文件参与校验。模型意见不授予合并权限。修改后刷新变更并复验。发送前记录合并请求，响应丢失时只调用 `worktree/inspect`。结果未知时保留现场。已交付且待清理的目录不会随批量清除记录而删除。

## 前置条件与取消

| 前置条件 | 派发要求 |
| --- | --- |
| 按执行方式 | 涉及隔离目录时等待交付。双方都在当前目录执行时，前置工单完成并等待验收即可 |
| 交付后 | 所有前置工单已合并或归档 |
| 实测通过后 | 所有前置工单都有有效的自动测试或维护规则通过凭据。人工验收不能满足此条件 |
| 失败后 | 所有前置工单执行结束，至少一个失败。全部成功时跳过该分支 |
| 执行结束后 | 所有前置工单已结束执行，允许失败 |

除默认方式外，必须指定前置工单。前置记录未保存、合并结果待核对时，下游继续等待。取消会停止所有后代，验收回调不能恢复合并权限。已经发出的合并需先核对结果。清除记录只允许解除已经交付的默认依赖。其他条件需先处理下游。

清理隔离目录时核对仓库、目录和分支。目录已消失但同名分支仍存在时保留分支，避免误删。目录与分支均已清理时，重复清理视为成功。

## 维护计划

在 Super Agent 看板打开「维护」，选择「新建计划」。选择目标、频率、有效期和设备条件。「预览计划」只展示授权范围。「只读试跑」读取所选目标，不保存计划或调用模型。电脑检查使用「试连电脑」，会连接配对端。确认启用后按条件进行首次巡检。编辑前先暂停并撤权，重新启用会产生新版本。

| 检查 | 覆盖范围 | 无法通过的情况 |
| --- | --- | --- |
| 项目文件 | Git 根目录、当前分支、一个已提交的 UTF-8 文件，最多 2 MB | 身份或分支改变、缺失、空文件、冲突标记、JSON 语法错误、不支持的文件类型 |
| 用量账本 | 当前环境按计划时区计算的当日费用估算 | 超出告警金额、无数据、部分请求缺少计价 |
| 插件 | 版本、状态、执行级别和授予的权限 | 插件停用、权限变化、安全模式、版本或位置变化 |
| 电脑 | 配对信息、固定证书或中继身份、连通回执 | 缺少凭证、身份变化、回执缺失、紧急停止 |

文件检查直接读取 Git 对象，不执行项目脚本，不覆盖未提交的内容。提交监听在运行环境在线时有效。文件未变化可略过，每七天强制复查。失败不更新基线。同一计划、版本、输入和分钟内的重复触发会合并。连续异常聚合并退避，报告保留最近 90 条记录，可复制导出。

JobScheduler 按充电和网络条件分组，最多保留四个任务。设备过热、电量低、存储空间不足时延后。系统休眠、强停和厂商后台限制会影响实际时间。调度器不会自行启动特权运行环境。离线时记录首次漏检时间，条件恢复后合并补跑。重试和提交触发不改变原定周期。每日与每周计划按所选时区计算，短周期按实际经过的时长计算。暂停会撤销后续派发和旧工单的交付授权。删除计划保留已有工作树，工单需单独处理。

## 修复和费用

只读巡检无需 Agent。自动修复默认关闭，仅限信任项目。确认授权后，文件缺失、空内容、冲突标记或 JSON 格式错误可生成隔离工单。项目、分支、原提交、输入摘要、角色、服务商和授权版本需匹配。每个计划每天最多授权一至三轮。无进展、问题重复、时限用尽、费用未知、报告不全或修改其他文件会停止自动返工。

工作树仅隔离文件变更。Agent 可能将项目内容发送给服务商，也可能请求工具权限。维护验收必须在实际集成树上重跑同一条规则，不能改成人工免检。验收和合并前都要核对授权提交。目标分支前移后须重新巡检。只允许压缩交付该文件的快照，避免引入未验收的中间历史。规则通过仅说明该文件满足约定。

「维护」中的「预算」为同一 Git 仓库及其工作树共用。普通目录按真实目录区分。规划、工单、审查、返工和聊天委派共享名额，模型发送前在事务中预留每日轮次。一轮可能发出多次 API 请求。无账本记录或价格缺失时显示待核算。设置严格金额上限会暂停无法约束最坏费用的模型调用。已开始的请求仍可能计费。日常聊天本身不计入编排轮次。

## 持久化和恢复

[本机状态库](../app/src/main/java/com/galiais/agent/engine/SuperAgentStore.kt)按运行模式和 Linux 环境保存工单、计划、巡检记录、预算与执行意图。旧工单按标识幂等导入，缺少修订号时从零开始，保留原文件和删除标记。无法解析的条目显示数量，不自动派发。Hub 负责工作树和真实交付回执。恢复时优先检查已有交付，未确认的模型操作保留在「执行记录」。核对会话和现场后可人工确认已停止。确认不会重发命令，也不会补造费用或测试结果。

目前由一部手机持有调度权。电脑和插件检查只获取状态，不自动执行任意命令。没有双端故障接管、通用外部写入重放、自动推送或发布。

## 验证入口

- `node tools/test-super-agent-worktrees.mjs` 使用独立 Git 仓库和真实 Node 测试，覆盖审核后编辑、目标前移、联合校验、重复交付、进程终止、过期凭据、部分暂存、删除与乱序保存。
- `node tools/test-super-agent-maintenance.mjs` 检查提交事件、身份、真实目录、账本汇总、规则复验、超范围文件与交付凭据。
- `SuperAgentCoordinatorTest`、`MaintenancePolicyTest` 使用可控宿主和模拟时钟验证多依赖、取消、读写失败、跨环境恢复、30 天周期、跨夏令时、1000 次异常、授权和预算。
- `MaintenanceStoreTest` 在独立 Android 安装中并发申请额度，关闭并重开 SQLite 核对未决操作、修订冲突、去重和删除标记。
- `SuperAgentDeliveryTest` 使用独立设备包的 PRoot、Hub、Node、Git 和 Compose，测试计划与报告、提交监听、撤权和交付。费用边界使用本地模拟请求，未调用付费模型。按[真机指南](device-testing.md)追加 `-e systemSchedule true` 可验证系统唤醒与漏检补跑。

## 2026-12-13 验证

本轮增加 18 项 JVM 回归。修复前分三批复现 13 项、3 项和 2 项失败。修复后 41 项协调器测试和 15 项维护策略测试全部通过。Debug 与 Release 各通过 983 项 JVM 测试，无失败或跳过，均包含 40 项登记的历史回归。两种构建运行同一套测试。

| 级别 | 修复与验证重点 |
| --- | --- |
| P0 | 取消后禁止迟到回调恢复交付。合并请求发送前复核授权，结果不明时仅核对回执。拒绝跨环境清理、删除失去归属证明的同名分支和交付授权范围外的提交 |
| P1 | 前置条件和持久化确认共同约束派发。深层跳过不再遗留排队任务。延迟补检保留首次漏检时间，重试不推迟下一轮计划 |
| P2 | 区分人工验收、实测、等待和取消。损坏报告不再显示测试通过，缺失计数不显示负数。恢复旧工单时清除已撤销的审批 |

`python3 tools/regressions.py check` 通过 Node 全量自测、Debug 单测和设备测试编译。工作树与维护用例使用临时 Git 仓库，覆盖同名分支重建和授权提交变化。Release 使用独立正式签名，已校验单一签名者、V1 至 V3 签名和 16 KiB 对齐。

OnePlus PJZ110 搭载 Android 16，独立验收安装通过 10 个不同用例。覆盖零 Agent 冷启动与工作区、四个安装入口取消、SQLite 并发与恢复、系统巡检和工单交付、目录失效恢复、外部目录读写、两项界面反馈、图片预览以及正式 APK 证书解析。正式包只做归档解析，未覆盖安装。

首次长任务遇到控制通道断开，复测又发现首帧挂载前读取按钮会失败。修复测试时序后，启用系统调度的完整用例耗时 119.856 秒，测试运行器正常退出。临时占满槽位后，Android 自行唤醒补检，仅产生一条记录。核对了提交、下一次计划和撤销。真实 Git 仓库中，验收后编辑会阻止合并并保留修改，重新验收后目标分支只增加一个提交。关闭系统调度选项复跑同一用例也通过，未重复计数。

实际启动 Codex 0.177.3、Claude Code 2.1.346 和 Antigravity 1.5.29。三者均使用独立用户目录与本地模拟服务商，验证正常完成、中断、重试和请求被拒。未接入付费模型或真实配对电脑，未连续运行一个月。跨夏令时、异常聚合、插件权限与设备身份变化由自动化测试构造输入。

## 2026-12-12 验证

2026-12-12 的 Debug 和 Release 分别通过 965 项 JVM 测试，没有失败或跳过。Node 全量自测通过。独立 Android 安装通过数据库和交付两项设备测试，覆盖升级后读写、共享预算、真实仓库检查、报告、提交事件与撤权。设备低电量时验证了延后路径，未在充电状态下等待下一次系统唤醒。

实际启动 Codex 0.177.3、Claude Code 2.1.346 和 Antigravity 1.5.29，使用临时用户目录与模拟服务商，完成、中断、重试和服务商拒绝均通过。没有调用真实付费模型，也没有连接真实配对电脑。长期运行、跨时区、插件权限变化和设备身份变化使用模拟输入验证。

以下为早期版本的测试记录。版本、测试数量和构建统计仅适用于当时的版本。

## Earlier validation

This audit exercises the production coordinator for Codex, Claude Code and
Antigravity, real Git worktrees, and installed CLI processes. It does not require
paid model requests or alter provider credentials.

## Fixes

- Serialize worktree preparation so concurrent tickets do not collide with the
  runtime's repository lock. Retain ownership metadata when cancellation arrives
  during preparation, and check cancellation again after diff collection.
- Use a dedicated read-only workspace diff RPC for tickets without isolation;
  managed-worktree validation still protects merge and discard operations.
- Restore interrupted, queued and approval-waiting tickets as blocked, requiring
  explicit retry. Increasing the worker limit immediately drains the queue.
- Give every engine adapter the same task-completion contract. Cancelled, failed,
  incomplete and truncated turns cannot become successful worker results. Empty
  turns cannot reuse an earlier task's answer. Reject duplicate task waiters.
- Preserve a newly created child when effort configuration fails, and apply
  configuration again on retry instead of silently ignoring errors.
- Publish Claude's prompt/running state before sending the RPC, allowing fast
  completion events to remain authoritative. Bound interruption acknowledgement
  and completion waits; close an unresponsive query while retaining its transcript
  for the next send. An interrupted result always fails its worker waiter.
- Validate Antigravity's result status in addition to its exit code. Cancellation
  remains cancellation even when the CLI handles SIGTERM and exits with code 0,
  or when it arrives before process creation.
- Only suppress future ticket persistence after record deletion succeeds. Surface
  filesystem failures and allow retries after cleanup or record deletion fails.
- Distinguish inherited provider settings, explicit official providers and routing
  groups. Clear stale model/effort choices when switching provider selection.
- Render large ticket boards through a finite lazy viewport.

## Automated coverage

`SuperAgentCoordinatorTest` executes the actual coordinator with a controlled host:
all three engine routes, provider/model/effort propagation, queue limits, serialized
preparation, increasing parallelism, approvals, cancellation, retry, merge, discard,
deletion failure, effort failure, interrupted restoration, runtime reset, trust
revocation, diff failure, merge conflict, delayed cleanup, and provider persistence.

`node tools/test-super-agent-worktrees.mjs` creates disposable Git repositories and
checks isolated changes, subdirectories, Unicode and space-containing filenames,
dirty-target rejection, successful merge, conflict rollback, idempotent discard,
ownership validation, 350-file preview bounds and ticket persistence.

`node tools/self-test.mjs` includes those Git tests, the production stream parser,
and Claude interruption lifecycle tests. The latter cover missing results, hung or
failed control acknowledgements, normal completion, idle sessions and protecting a
new turn from an old interruption request.

`node tools/test-super-agent-clis.mjs` is an opt-in test requiring installed CLIs.
It starts actual Codex app-server, the production Claude SDK host and the production
Antigravity stream driver against deterministic localhost model endpoints. Each
must complete a streamed answer, interrupt a held request, successfully retry, and
report a rejected model request as failure. It also applies Claude effort settings.
The tested installations are Codex 0.172.0, Claude Code 2.1.332 and Antigravity 1.5.18.
The provider-error fixture uses HTTP 400; upstream authentication and retry
behavior are outside this fixture's assertions.

The Android unit suite and release build run with the project's local ARM64 SDK
and signing configuration. Release packaging verifies runtime assets, native
components and the Claude SDK, including the new interruption lifecycle module.
The final unit run passed 153 tests, including 14 coordinator regression tests.
Runtime self-tests and all three installed CLI tests passed. Packaging verifies
75 runtime assets, 14 ARM64 native files and 30 SDK files.

## Limits

The CLI suite validates protocol execution against localhost. It does not certify
every external provider, account, model, permission-controlled tool or model's code
quality. Git mutations and coordinator scheduling have independent regression
tests; they are not represented as a single Android UI-driven model-editing test.
The prior device-control requests were cancelled, so interactive tap/scroll checks
have not been certified. Installation/startup health is checked separately through
the application's self-build watchdog.
