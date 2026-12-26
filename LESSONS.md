# PurrCat 历史缺陷

改动前按受影响的入口查阅。每项保留触发条件、遗漏原因、用户可见结果和能捕获它的测试。复发时更新原条目，记录独立复现日期和新证据。涉及闪退、越权或数据损坏的规则立即写入开发规范。其余同因问题在三个不同日期复发时也写入规范。

每节的 JVM 和设备行列出相对 `com.galiais.agent` 和 `com.galiais.agent.acceptance` 的测试方法。Node 行列出脚本路径，Python 行列出维护工具测试类和方法。设备行只代表必须验收的入口。

## 轮次结束掩盖拒绝记录并残留活动标识

2026-12-25 真实 Hub 的 ACP 样本中，一轮成功结束后，5 个工具里 3 个被拒绝或取消的在恢复记录中也显示成功。中断时尚未结束的工具在历史里同样显示完成。现在等待监测、历史和恢复记录共用工具终态判断，重复回执只能补充详情。另在独立验收包对两个原生引擎注入相同的活动轮次，Claude Code 结束后仍保留活动 ID。原生引擎共用轮末清理、耗时和工具状态处理，Codex 文件预览仍需回执或补丁确认。

- Node `tools/self-test.mjs` `tools/test-tool-details.mjs`
- JVM `ToolDetailsTest.nativeTurnSettlementKeepsDenialsDurationsAndUnconfirmedCodexPreviews`
- 设备 `TurnHubTest.mixedWritesSurviveReopenAndUndo`

## 编辑重发被拒绝后草稿丢失文档

2026-12-25 在独立验收包里离开聊天页，模拟 Codex 回退成功、首次提交被拒绝，1 份文档恢复了 0 份。编辑重发曾只暂存图片。现在图片与文档一起暂存，编辑时保留普通草稿，明确失败后按会话恢复。重开后只有手动发送才会再次提交，核对目标会话和文档内容。未知结果继续等待历史回执。

- JVM `ChatComposerAndDraftTest.editRetryKeepsSelectionsChipsAndTheOrdinaryDraftSeparate` `ChatComposerAndDraftTest.editDoesNotConsumeIdenticalDraftFilesAcrossMigration`
- 设备 `SessionStartupTest.rejectedEditRestoresDocumentForExplicitRetryAfterSwitch`

## 手动刷新抢先结束首次列表同步

2026-12-25 独立验收包挂起首次 Codex 列表读取，再触发手动刷新。第二个请求未返回时已同时出现 loading=true 和 initialSyncDone=true。旧启动任务等待的读取被取消后仍启动版本探测并释放首屏。现在环境准备和列表读取分开，替换读取继续等待环境准备，仅有效的首次读取触发预热和工单恢复。断开时取消列表和预热任务，按运行模式保留或清空会话。

- 设备 `SessionStartupTest.supersededInitialRefreshWaitsForReplacement` `SessionStartupTest.hubRecoveryKeepsApprovalAndNeverResendsUnknownSubmission`

## 安装状态失败后本地会话列表为空

2026-12-25 已握手的 Codex 在 `cli/status` 失败时仍被安装状态过滤，列表等了 12 秒也没有会话。初次网络回调还会抢在刷新列表前重复同步扩展。现在先用服务完成握手的通道，保留服务商同步和桌面路由确认，在列表后读取版本、环境和扩展，再恢复工单。另一个引擎的探测失败不能抹去已重连的通道。聊天页订阅插件快照，插件列表返回残缺数据时拒绝更新。Hub 重启后检查原生审批和结果未知的消息，禁止自动重发。

- JVM `RuntimeKeepAliveTest.missingSiblingProbeCannotDropAReattachedChannel` `RuntimeKeepAliveTest.fastReattachDecisionAndGenerationValidationContracts`
- 设备 `SessionStartupTest.localHistorySurvivesOptionalProbe` `SessionStartupTest.hubRecoveryKeepsApprovalAndNeverResendsUnknownSubmission`

## 轮次重复提交、恢复报告误计与跨分片串文

2026-12-24 Android 的通用引擎只发 clientMessageId，运行时仅读取 requestId，重复发送相同附件会再次启动任务。两端统一提交标识，运行中沿用原轮次，终态回读历史。工具开始和结束写入带序号的增量日志，意图同步落盘，普通终态由下一次意图或完整快照刷盘。启动时校验日志顺序，损坏文件留存，扫描只报告候选，不自动执行。流式回复截断后按消息保留状态，防止下一分片混入伪造的后续轮次。空闲 Bot 房间的分页只用于浏览，写入前恢复所有旧轮次。

- JVM `StreamingLifecycleTest.turnBoundarySurvivesEveryChunkSplitWithoutHidingCode` `BotCoordinatorTest.editsReloadPartialRoomBeforeSavingOlderRounds` `SwarmIntegrationTest.idleBoardDoesNotOccupyTheChatHeader` `SettingsAndProviderUiTest.collapsedToolsRemainSearchableAndDoNotHideControlSurfaces`
- Node `tools/test-pi-roam-adoptions.mjs`
- 设备 `BotRoomAcceptanceTest.idleRoomPagesKeepEqualTimestampsAndOtherRoomsSeparate` `ChatTopEdgeTest.codexEditedFilesShowAfterStreaming` `ChatTopEdgeTest.claudeEditedFilesShowAfterStreaming`

## Codex 和 Claude Code 的已编辑文件缺失或包含未成功的操作

2026-12-24 Codex 的轮次补丁曾只进入差异抽屉，空的完成通知会覆盖预览。Claude Code 主要依赖编辑输入，忽略了工具结果里的实际补丁。时间线还会把拒绝和失败的操作计入汇总。用合成事件复现错误计数，另用重新加载历史的样本复现卡片消失。现在优先使用已完成的原生编辑，按路径补齐轮次差异。解析历史时也用会话目录对齐绝对路径和相对路径，避免同一文件重复计数。重载时只给 ID 匹配的轮次恢复本地补丁。命令行修改在本地 Git 仓库按轮次前后的路径变化补充，排除原有修改和有并发冲突的目录。

2026-12-25 再次复现。Codex 在运行中只发累计差异、轮末只发完成条目，或 Claude Code 只收到工具回执、重复收到工具开始消息时，逐文件行和汇总会消失或显示输入估算。独立验收包回放两种只有终态的事件，均等不到汇总。现在按操作和路径拆分展示，保留已确认的实际补丁，按工具 ID 合并轮末结果。脚本修改已有改动的文件或从工作区进入子项目时，旧补查会返回空。Hub 仅在内存限量保留轮前文本，成功命令指向的仓库才参与轮后对比，比较后释放。缺少可归属的证据时跳过。

2026-12-25 真机接临时 Hub 复现同一路径的工具补丁遮住后续脚本修改。保留操作行，汇总、重开和撤销以可归属的整轮差异为准。受管发送在派发前等轮前采集完成。目录冲突、失联、工具失败或回执过期时放弃补查。轮前补丁反向匹配失败时不得覆盖之后的人工修改。纯问答释放令牌，只在原有四个名额内留一份最长 30 秒的文本，同目录下次重新核验 Git 状态、路径、硬链接、设备、inode、大小和时间戳。

- JVM `ToolDetailsTest.worktreeTotalSurvivesReplayWithoutCountingNativeRowsTwice`
- 设备 `TurnHubTest.mixedWritesSurviveReopenAndUndo` `ChatTopEdgeTest.overlappingOrMovedTurnsNeverClaimWorkspaceChanges`
- JVM `ToolDetailsTest.onlySuccessfulShellPathsSelectSubprojects` `ToolDetailsTest.toolPatchesNeedConfirmationAndRespectTheActualResult` `ToolDetailsTest.traceKeepsOneExpandableRowPerFileAndPerOperation` `ToolDetailsTest.lateClaudeAnnouncementDoesNotReplaceConfirmedPatchWithInputEstimate` `ToolDetailsTest.codexFinalEditsMergeOnlyConfirmedItemsFromThisTurn` `ToolDetailsTest.claudeResultWithoutStartNeedsUnambiguousEvidence`
- 设备 `ChatTopEdgeTest.codexLiveEditRowsFromProtocol` `ChatTopEdgeTest.claudeLiveEditRowsFromProtocol` `ChatTopEdgeTest.codexFinalItemRestoresEditSummary` `ChatTopEdgeTest.claudeResultRestoresEditSummary` `ChatTopEdgeTest.codexShellEditShowsProjectSummary` `ChatTopEdgeTest.claudeShellEditShowsProjectSummary`
- JVM `ToolDetailsTest.editedFilesOnlyCountConfirmedPathsAndKeepStatusOnlyCompletions` `ToolDetailsTest.codexDiffOnlyTurnAddsOneCardWithoutDuplicatingNativeChanges` `ToolDetailsTest.codexRawCreatedAndDeletedContentsAndEmptyPreviewsHaveAccurateStats` `ToolDetailsTest.claudeStructuredPatchReportsAppliedHunksAndDoesNotBorrowOtherToolResults` `ToolDetailsTest.reloadingHistoryKeepsLocalFileSummaryOnlyForTheSameTurn` `PerfAndFlickerTest.cachedPreviewNeverOverwritesALiveReplyOrNewerMetadata`
- Node `tools/test-turn-file-revert.mjs`

## CLI 下载退回单连接后残留分片

2026-12-24 某个分段收到长度错误的 HTTP 206 响应时，安装器停止并行任务后直接退回单连接。先前的分片和元数据仍留在缓存，且刚被终止的下载进程也可能留下恰好符合预期长度的文件。现在只接收正常退出并通过范围检查的分片。无效分段响应触发回退时，等待所有并行任务退出，再统一清理该文件的分片和元数据。用户取消或普通网络重试仍保留可续传的有效分片。

- Node `tools/test-audit-batch4-m6.mjs` `tools/test-resumable-download.mjs`

## 空闲时会话首页读取全部 Bot 历史，取消加载后误报离线

2026-12-24 仅打开会话页，Bot 观察器也会反序列化当前环境的全部轮次。空闲且归属完整时改用会话索引，未标记空闲的环境保留完整恢复。当前版本只读写分表，在保存事务内更新空闲标记，不再迁移旧单表或安装旧版回写触发器。第一次实现按需读取时，退出房间取消读取也会清空在线状态，再次进入发送时提示“请先启动运行环境”。详情读取现在沿用观察器同步的连接状态。

- JVM `BotCoordinatorTest.idleBotInboxDoesNotLoadRoomHistoryUntilOpened` `BotCoordinatorTest.botStartupRecoversLiveWorkAndDoesNotHideLegacyKeysOrSkipScheduledWork` `BotCoordinatorTest.cancellingRoomLoadDoesNotTakeTheNextVisitOffline`
- 设备 `BotRoomAcceptanceTest.diskCommitRestoresSessionsAndDeletesOnlyTheSelectedEnvironment`

## Codex 原生子代理挤占会话首页

2026-12-24 一轮并行任务会生成多条原生子线程。列表和独立面板将它们逐条展示，项目和进行中计数也包含了这些线程。列表和实时通知统一解析 Codex 的父线程信息。默认只收起同一实例下有明确父级的原生子代理，待审批时显示。保留搜索、详情、普通委派和用户分支，不删除历史。

- JVM `ConversationListFilterTest.nativeCodexChildrenStayOutOfInboxCountsAndProjectsButRemainSearchable` `ConversationListFilterTest.codexSpawnMetadataRecognizesClonesWithoutConfusingCopiesOrOtherAgents` `ConversationListFilterTest.panelHidesCodexWorkersButKeepsApprovalAndExplicitDetail`

## 集群看板插入覆盖草稿、相同版本的明细未展开和桌面策略回读丢失

2026-12-24 看板插入曾替换整份草稿，摘要与详情共用内容版本时可能只显示末尾 80 条。改为在选区插入，按会话、版本、偏移和条数判断是否沿用结果。桌面编队统一写入 concurrencyLimit 并兼容旧字段，暂时收起桌面未执行的组策略控件，清空操作需收到桌面确认。

- JVM `SwarmIntegrationTest.swarmInsertionPreservesDraftAndMovesCaret` `SwarmIntegrationTest.parseSwarmSnapshotHandlesFullAndAbsentPayloads` `PiRoamAdoptionsTest.pcSwarmStateParsesUnlimitedScaleProvidersGroupsAndCursors`
- Node `tools/test-pi-roam-adoptions.mjs` `tools/test-agy-swarm-reader.mjs` `tools/test-computer-use-guard.mjs`

## 外部 Agent 版本查询拖延会话加载

2026-12-24 Hub 启动时会同步自检更新版 Antigravity，Android 配置 Hub 还会等待所有外部 Agent 返回版本，Hub 重启时任一扩展同步失败也可能阻断历史重开。保留必要配置和本地 CLI 状态读取，先刷新会话或重开历史，后台单独执行版本查询和可选同步。用隔离的测试程序阻塞版本命令，确认 Hub 仍能返回列表，同一安装的两个分身只进行一次首次自检。

- Node `tools/test-agent-hub-configure.mjs`

## 插件框架安全纵深、微内核解耦与流式能力升级（Wave 0–4）

2026-12-18 多 Agent 架构审查发现插件系统存在四类系统性隐患：1) Android `decodeSduiBitmap` 对 `image` 节点直读任意本地文件路径、`ArtifactStudioSheet` 缺少原生 HTTP CSP 响应头、`CodexTurnTimeline` 双重渲染未限流 `messageFooter` 且手输 `/plugin-cmd` 未接管直接发给模型；2) `plugin-kernel.mjs` 存在多观察者/多钩子覆盖泄漏、卸载后悬垂句柄、`apiVersion` 脆弱子串匹配、`studioOverride` 绕过安全模式、回滚绕过层级校验及无中断换盘/启动死循环自愈；3) 沙箱插件默认落回 `trusted-in-process`、缺少受控 `net.http`/`secrets.local`/`llm.invoke` 能力代理、协议转换器仅返回 `{headers}` 时抹除 `body` 且全量缓冲不支持真 SSE 流式、Codex/Claude 未接通 `hooks.prompt` 与会话事件；4) SDUI 扩展节点 `remember(node)` 按引用失效且 `rememberPluginCards` 忽略 `refreshIntervalMs` 与实时推送、市场目录缺少过期/撤回/密钥轮换治理。现已完成 Wave 0–4 全量改造：拆离 `plugin-store.mjs`/`plugin-broker.mjs`/`plugin-templates.mjs`/`studio-overrides.mjs`/`self-build-service.mjs`/`host-control-server.mjs`/`plugin-translator-bridge.mjs`，补齐 `PluginTurnInterceptor.kt` 跨 6 引擎桥接、SDUI 推送与安全护栏、`purrcat-market-v2` 与 `@purrcat/plugin-sdk` 单一事实来源及三套 `process-isolated` 官方示范插件。

- JVM `PluginFrameworkV2Test.sduiImageSourceRejectsLocalFilesystemPathsAndAllowsValidBase64DataUri` `PluginFrameworkV2Test.sanitizeInlineSduiNodesEnforcesNodeCountAndDepthBounds` `PluginFrameworkV2Test.studioViewerSecurityHeadersProvideStrictCspAndNoSniff` `PluginFrameworkV2Test.matchTypedHostPluginSlashCommandMatchesOnlyHostPluginsCaseInsensitively` `PluginFrameworkV2Test.pluginCapabilityRiskTierAndAllowedDomainsAndBotLlmInvokeContracts` `PluginFrameworkV2Test.workbenchTestKindsCoverSlotsAndHooksAndRequireAuthForDomainChanges`
- Node `tools/test-plugin-v2-architecture.mjs`

## 本机私有环境配置对非登录引擎不可见且 Claude 独立进程缺少加密变量

2026-12-17 核查环境变量全链路发现两处结构断层：一是 `run-linux.sh` 以 `env -i` 非登录方式启动后台引擎，`~/.bashrc` 不会执行，导致写入 `~/.galiais/github.env` 的 `GH_TOKEN`/`GITHUB_TOKEN` 等私有凭据对全部 Agent 与内建终端不可见；二是 `EnvSshRepository` 仅将 Android Keystore 加密 Secret 同步至 `agent-hub.mjs` 进程内存，独立运行的 `claude-host.mjs` 进程 `inMemoryEnvSecrets` 恒为空。现将环境中心升级为统一分层引擎：`loadEffectiveUserEnvDetailed` 按 `toolchain < local_file(严格 0600 私有 drop-in) < global < project` 合并并支持 `${VAR}` 展开与循环保护，补充 `claude-host.mjs` `env/syncSecrets` 跨进程内存秘钥同步、受保护键扩展（含 `LD_PRELOAD`/`LD_LIBRARY_PATH` 与插件令牌）、本机私有文件发现与一键 Keystore 加密导入、`~/.gitconfig` 身份与 SSH/OpenPGP 签名同步、GitHub 双键联动及来源/PATH 诊断快照。

- JVM `EnvHubSuiteTest.sensitiveEnvKeyDetectionMatchesSecretsWithoutFalsePositives` `EnvHubSuiteTest.validateEnvEntryBlocksAllProtectedKeys` `EnvHubSuiteTest.detectEnvReferenceIssuesFindsCyclesAndMissingRefs` `EnvHubSuiteTest.runtimeSnapshotAndLocalDiscoveryJsonParsing`
- Node `tools/test-env-hub.mjs`

## 高频核心 Composable 未标注 @UiComposable 触发 x86_64 CI Compose IR 栈溢出

2026-12-17 在 GitHub Actions `ubuntu-24.04`（x86_64 默认 `-Xss1024k`，ARM64 本机默认 `2040k` 掩盖）干净非增量编译 `:app:compileDebugKotlin` / `:app:compileReleaseKotlin` 复现：Compose 编译器 2.3.21 的 `ApplierInferencer.restartable` 在排空 `pending` 观察者队列时存在重入递归（队列长度 `N` 直接展开为 `O(N)` 层调用栈）；字母序靠后的 `SolFoundationCore.kt`（`Text` 2,874 处、`Surface` 286 处）、`UiPrimitives.kt`（`CompactActionButton` 805 处）、`SolIcon.kt`（`SolIcon` 364 处）及 `Components.kt` / 递归 SDUI 节点未声明 `@UiComposable`，在全仓首次推断解析时触发超 2,500 帧递归导致 `StackOverflowError`；此外 `test-provider-parameters.mjs` 清理临时目录前未等待子进程退出偶发 `ENOTEMPTY`。现为上述核心原语与递归 SDUI Composable 显式标注 `@UiComposable` 封闭 applier 目标，并在 `test-provider-parameters.mjs` 清理前等待子进程退出并带重试删除。

- JVM `SelfEvolvingPluginModelTest.recursiveSduiComposablesDeclareUiComposableToAvoidApplierInferencerStackOverflow`
- Node `tools/test-provider-parameters.mjs`

## 划掉任务卡片重开每次闪现重新连接后台引擎

2026-12-17 在 ColorOS 16（OnePlus 13 Root 模式）真机实测复现：划掉最近任务卡片会触发系统 Athena `o-kill(40)` 强杀 `com.galiais.agent` UI 宿主进程（Linux chroot 内 4 路 `guest-mux` 守护进程全程存活），重新打开 App 后每次都出现 2.6–3.5 秒的「正在重新连接后台引擎」。根因叠加四处：`VmRuntimeService.runtimeMain()` 在无活跃回合时每次冷跑全量资产校验、`syncResolvConf` 与 `syncHotRuntimeScripts`；`CliRpcConnection` 未直连同 UID 已就绪的 Unix 套接字，而是串行拉起 4 份 `su` + `chroot` + `node guest-mux.mjs` 代理进程并阻塞在 `cli/status` 与 `remote/list`；`chroot-keepalive.sh` 的 `revive_app_service_if_needed` 在宿主已死时仍死守 8 秒节流且首次即同步调用 `tempwhitelist`；首页 `ConversationListScreen` 在首帧 `connecting` 即立刻渲染 `RuntimeCard`。现新增 `RuntimeReattach.kt` 实现同 UID 世代校验的 `LocalSocket` 直连、空闲健康基线快速并行重连（4 通道并行建连、0 额外 Node 代理进程，异常自动回退完整路径），优化 Root 守卫宿主已死时 2 秒直连 `am` 复活（仅失败回退 `tempwhitelist`），并为首页瞬态重连卡片补 450ms 宽限防闪（保留停止/待命/报错/首次安装 0ms 即时展示）。

- JVM `RuntimeKeepAliveTest.fastReattachDecisionAndGenerationValidationContracts` `RuntimeKeepAliveTest.transientRuntimeCardDeferralSuppressesFastReconnectFlashWithoutHidingActionableStates`
- Node `tools/test-keepalive.mjs`

## TUN 假通探测与模型目录重试跳过退避导致 10 秒空转失败

2026-12-17 线上日志实测复现：在系统 TUN VPN 节点抖动或代理上游断流（`loadCodeAssist: EOF`）期间，`probeOutboundNetwork` 仅做裸 TCP 握手而被本地 TUN 栈毫秒级假通放行，且 `needsNetworkWait` 分支直接跳过指数退避仅睡 `350ms`，导致 `agent-hub.mjs` 在 8.7 秒内空转烧完全部 10 次重试并笼统报错「后台断网导致模型配置未加载」；此外模型目录为空时未区分登录态/地区不可重试错误。现将探测与恢复退避抽离至 `network-recovery.mjs`：默认及 HTTP/HTTPS/SOCKS5/SOCKS4a 代理均升级为端到端 TLS + `HEAD /` 实测（拒绝 `EOF` 与 `502/503/504`）；探针首次即通过时强制执行指数退避与防高频 `network/poke` 抖动门控；读取 `agy` 日志定位真实原因并对 `401/403` 鉴权与地区错误快速失败；同步扩展 Android 瞬态网络聚焦正则与 Claude/Codex 建连失败退避。

- JVM `NetworkResilienceTest.identifiesTransientNetworkFocusStringsWithoutClearingNormalTaskFocus`
- Node `tools/test-network-recovery.mjs` `tools/self-test.mjs`

## 本机构建更新后运行环境启动失败无法自动与手动回滚

2026-12-17 核查本机构建与自更新回滚链路发现三处联动隐患：一是看门狗 `self-update-watchdog.sh` 仅校验 UI 首帧即判健康退出，若新版本破坏本地 Linux 运行环境或 Agent Hub 启动不会触发自动回滚；二是 `SettingsSelfBuildScreen` 读取回滚状态、手动回滚与清理缓存全经 `hubRequest("selfBuild/...")` 绕道 Node Agent Hub，运行环境起不来时整个回滚入口完全消失或不可点击；三是故障版本之上再次安装可能覆盖真正稳定的旧版备份。现改为两阶段健康校验（UI 首帧 + 运行环境与 Hub 就绪，报错或降级安全模式秒级快速回滚）、不健康当前版本保留既有已验备份、冻结可信应急看门狗副本，并将宿主状态查询/回滚/清理直连 Android RootDaemon 并在首页与运行环境异常卡片露出直达回滚入口。

- JVM `SelfBuildWatchdogHardeningTest.runtimeHealthClassificationCoversReadyErrorDegradedAndSkipped` `SelfBuildWatchdogHardeningTest.buildWatchdogApplyEnvAndConfigVerifyRuntimeRoundTrip` `SelfBuildWatchdogHardeningTest.hostDirectRollbackDecouplesFromRuntimeAndAgentHub`
- Node `tools/test-self-update-watchdog.mjs`

## 静态流超时误杀与工具调用缺少网关前置天花板

2026-12-17 在 ACP / Pi / Antigravity / Claude 调用链路复核发现两类底层隐患：一是仅靠静态流静默超时无法区分长耗时编译与进程假死，且活跃工具无超时上限、Pi 驱动缺少停滞看门狗；二是 `bypassPermissions` 与本地 `fs/*` / `terminal/create` 缺少独立于底层 CLI 的网关前置策略拦截。新增轻量 `/proc` 活体看门狗（`liveness-oracle.mjs`）与网关 PreToolUse 天花板（`pre-tool-gate.mjs`），统一接入全部驱动与 SEL 脱敏审计链。

- Node `tools/test-liveness-oracle.mjs` `tools/test-pre-tool-gate.mjs`

## 可滚标签栏与分段栏尾部多出空段或残字死区

2026-12-17 在资源库 7 标签及同类可滚/自适应分段栏复现。固定 12 dp 内距使贴边溢出几十 dp，末端在轨道内距与边缘渐隐后仅露出空白或半笔残字；`SolSegmentedControl(scrollable = true)` 在 `widthIn(min = ...)` 下过度拉伸，`SolTabs` 对短标签叠加额外最小宽并高估文本宽度，`SegmentedPillBar(fillWidth = false)` 在窄屏超宽时缺少按比例缩容与内圆角裁切，4 处尾随 Lambda `Layout` 在固有测量期间污染指示器状态。统一改用无副作用显式 `MeasurePolicy` 与 `planScrollableTabWidths` / `solScrollableTabEdgeFade`：可滚标签栏在舒适内距下能全部放下时铺满无溢出、真溢出时统一微调内距保证清晰露出下一项或齐平贴边，`SolTabs` 仅在显式覆写或规划后保底最小宽，`SegmentedPillBar(fillWidth = false)` 补齐超宽缩容与内圆角裁切。

- JVM `UiTransitionAndTabStabilityTest.scrollableTabWidthPlannerEliminatesNearFitOverhangAndTrailingDeadZones`

## 设置搜索漏项与标签切换丢失现场

2026-12-16 用 Debug 产物复现。「副屏」无结果，「保活」和「投递箱」只打开默认标签。旧测试只核对部分页面路径，无法发现控件位置和标签变化。首页与搜索共用目录，校验页面、标签和控件三者一致。搜索只导航，不能修改屏幕选择或启动服务。标签分别保存滚动位置，分享草稿和提取码只在当前页面内存中保留。停止和重启入口统一检查运行中的任务。

- JVM `SettingsAndProviderUiTest.settingsSearchUnderstandsControlNamesAndScreenChoices` `SettingsAndProviderUiTest.settingsResultsOpenTheRightTabAndControl` `SettingsAndProviderUiTest.catalogIncludesEveryNavigableDestinationExactlyOnce` `SettingsAndProviderUiTest.inboxNavigationOnlyPreparesAnIsolatedPageDraft` `SettingsAndProviderUiTest.runtimeStopAndRestartUseLiveTaskStateAndOnlyExecuteOnceAfterConfirmation` `SettingsAndProviderUiTest.summariesDistinguishUnavailableDisplaysAndDesktopSelectionFromConnectivity`
- 设备 `SectionSpacingTest.settingsFocusScrollsOnceAndEachTabKeepsItsPosition` `SectionSpacingTest.inboxDeepLinkSelectsDropModeWithoutStartingServers`

## 主分支混入临时补丁和合并记录

2026-12-16 在临时仓库复现。末笔提交标题正常时，先前的临时补丁也能进入主分支。推送检查应读取 Git 传入的远端旧提交和实际目标提交，逐笔核对标题与父提交数量。工作分支可暂存草稿。

- Python `RepositoryTest.test_commit_check_reads_the_proposed_range` `RepositoryTest.test_main_push_rejects_fixups_and_merges`

## 只读 Bot 模式未确认与 OMP 服务商重复

2026-12-16 隔离复现。OpenCode 仅返回配置选项，OMP 拒绝切换，旧实现仍按请求的权限派发。创建与复用都核对 CLI 确认的模式和审批旁路，缺少确认时停止。完全访问保留各自原生模式。更新 OMP 配置前检查根键和服务商直接子键，识别带引号的等价键，拒绝重复项与无法安全改写的格式。

- JVM `BotCoordinatorTest.nativeModesDoNotConfuseNoPromptWithFullAccess`
- Node `tools/test-live-context-usage.mjs` `tools/test-unified-gateway-models.mjs`

## 搜索密钥跨服务复用与域名过滤遗漏

2026-12-16 用虚构密钥和本地回包复现。分开保存服务、地址和全局密钥会把旧密钥交给新地址。改为一次保存，按服务和规范化端点隔离凭据，旧版未绑定凭据需重新输入。服务商可能忽略查询中的域名提示，返回前还要逐项过滤。

- JVM `ProviderModelCapabilityTest.searchKeyBelongsToOneVendorAndEndpoint`
- Node `tools/test-web-search-proxy.mjs`

## 插件停用与急停后仍有手机请求

2026-12-16 隔离复现。异步健康检查与排队操作可能晚于插件停用结束，旧批次也可能在急停恢复后重新取得许可。服务句柄绑定激活实例，出队前复核取消信号。批次固定启动代次并在急停时取消。常驻宿主检测断连并取消未完成的触点。写入后回执丢失或提交失败时，禁止再次发送。

- Node `tools/self-test.mjs`
- JVM `MobileUseAndParityTest.lostControlAcknowledgementNeverReplaysAMutation` `MobileUseAndParityTest.emergencyStopCancelsWaitingBatchAndRejectsOldGeneration`

## 外发号码、短信正文与副屏回退不一致

2026-12-16 隔离复现。号码后缀匹配和无效条目被丢弃会扩大允许范围，审批只显示前 500 字也会掩盖不同的结尾。按完整号码授权，清空名单需确认，审批和发送共用正文限制、卡槽与请求快照。草稿、联系人、日历和系统面板在打开前核对主屏权限。

- JVM `MobileUseAndParityTest.outboundApprovalUsesExactRecipientAndEntireBody` `MobileUseAndParityTest.privateDisplayForbidsUiFallbackButAllowsBackgroundOperations`

## 升级探针未响应与子会话归属误判

2026-12-16 隔离复现。超时被误判为后台已退出。升级时重试状态未知的通道，未确认空闲则保留任务。OpenCode 按 ID 回放曾跳过父会话检查，重名角色也会选中首项。改为同一读快照核对父子归属，并在提示不能区分时返回空结果。

- JVM `RuntimeKeepAliveTest.muxReloadProbeHandlesLegacyTryAgainAndSeparatesReplayFromActiveWork`
- Node `tools/test-subagent-all-agents.mjs`

## OMP 与 OpenCode 原生配置入口报未知 Agent

2026-12-14 对照运行端路径与 Hub 实测复现。Agent 管理详情里的原生配置入口对所有引擎开放，但 `agent-config.mjs` 的规格表只有 Codex、Claude Code、Antigravity 和 Pi，OMP 与 OpenCode（含遗留 `opencode` 别名）点击后返回「未知 Agent」，配置变更检查也因相同校验失败被静默忽略。Hub 的重载入口还把 OMP/OpenCode 排除在释放实例白名单之外，配置页的「重启 Agent」无法生效。

为 OMP 与 OpenCode 补齐全局/项目原生配置、指令、规则与代理目录，兼容 `opencode` 别名并允许 `.jsonc` 文本配置；配置检查与重载入口使用同一套引擎标识。重载白名单加入 OMP/OpenCode，Android 按 Hub 释放流程等待下次发送。测试验证读写、备份、修订号与 Hub 列表/重载。

- Node `tools/self-test.mjs` `tools/test-agent-hub-configure.mjs`

## Pi、OMP 与 OpenCode 实时上下文缺少本轮明细

2026-12-14 在隔离会话复现。OMP 会话转录读取和 OpenCode SQLite 消息读取只返回上下文总量 `used/size`，丢弃本轮输入、未缓存输入、缓存读写、输出与推理；Android 的 `usage_update` 处理也只更新总占用并沿用旧明细。轮内多步、缓存命中较高的请求因此长期显示上一轮或零值。OMP/OpenCode 原生存储解析统一输出归一化明细，Hub 实时探针将明细透传到应用，应用在上下文更新时合并完整字段并保留纯总量更新的旧行为。

- Node `tools/test-live-context-usage.mjs`
- JVM `PiAndUniversalParityTest.liveUsageUpdatePreservesContextAndTokenBreakdown`

## OMP Code Mode 结果重复脚本

2026-12-13 在 OMP 19.4.11 的 ACP eval 上复现。OMP 在开始事件的内容块中发送 `[js]\n<script>`，完成更新又把同一块和真实输出合并；旧实现把内容块一起拼进结果，时间线已在「编排脚本」展示脚本，结果区再次出现。`cells` 多单元格形式还会被误判为终端命令，长脚本超过运行时 12k 输入缓存后回显过滤失效。

编排脚本只从 rawInput 读取，结果仅保留真实输出。多单元格 `cells` 识别为脚本输入；完成更新缺少 rawInput 时使用开始事件缓存的回显文本，缓存只保留匹配所需的前缀。OMP、Pi、OpenCode 的 start/result 形态分别加入回归。

- JVM `ToolDetailsTest.ompEvalEchoedScriptIsNotRenderedAsResult` `ToolDetailsTest.multiCellEvalInputCountsAsScript` `ToolOrchestrationUiTest.ompMultiCellEvalIsOrchestration`
- Node `tools/test-tool-details.mjs`

## OMP 与 Pi 工具结果和编辑卡片丢失

2026-12-14 对照 ACP 事件与历史记录复现。OpenCode 把传输状态放在 `metadata` 包装中，Pi/OMP 把结果放进 `{content, details, structuredContent}` 信封，直接拼接会让真实输出被 JSON 或簿记字段遮住；Pi 的终端输出与退出码只出现在 `_meta`，OMP 的替换式编辑只在 `details` 或 `old_string`/`new_string` 中给出补丁，旧时间线和历史恢复因此丢失命令、输出或差异卡片。

只保留用户可见输出并从终端元数据、rawInput 与 details 补全命令、退出码和差异卡片，历史记录缺少 diffs 时从工具输入重建；回显脚本按调用输入过滤，真实 JSON 内容保持不变。

- JVM `ToolDetailsMetadataTest.openCodeTransportMetadataNeverReachesTheTimeline` `ToolDetailsMetadataTest.ompToolResultEnvelopeKeepsContentOnly` `ToolDetailsTest.piBashTerminalMetadataSuppliesCommandOutputCwdAndExitCode` `AcpFileDiffTest.piEditArrayBecomesOneFileEdit` `AcpFileDiffTest.ompReplacePayloadBecomesOneFileEdit`
- Node `tools/test-tool-details.mjs`

## 系统入口复用旧审批和运行状态

2026-12-15 在 JVM 中先后构造同一引擎、会话和请求编号的两条不同命令。旧通知匹配了替换后的命令。单看请求编号不能区分重连后的操作。运行通知的附加参数也会因系统复用同一操作而被覆盖。

审批操作绑定本次请求的独立标识，执行前重新核对解锁状态和当前请求。运行操作按状态版本区分，磁贴与通知共用防重入检查。旧版缺少标识的审批只引导用户进入会话。重放同一组输入后，旧操作已被拒绝。

- JVM `AuditBatch1M3Test.decisionsRequireUnlockedDeviceAndExactLiveRequest` `AuditBatch1M3Test.oldNotificationCannotAnswerReusedRequestId` `DynamicIslandTest.stateProjectorRespectsApprovalQuestionProgressAndCompletionPriority` `SolComponentContractTest.systemActionsUseTheSamePhaseAndOperationAcrossSurfaces` `SolComponentContractTest.onlyOneConcurrentRequestWinsAndAnOldFailureCannotUnlockItsSuccessor` `SolComponentContractTest.islandActionCannotMoveToAnotherTurnOrConversation`

## 复制失败无反馈与键盘菜单冲突

2026-12-15 在 Chromium 中禁用剪贴板接口，原配对页点击复制后抛出异常，状态栏仍为空。组件菜单按 Shift+F10 会打开窗口菜单。旧检查只覆盖接口存在和鼠标点击，未覆盖权限拒绝、延迟完成及嵌套焦点。

复制只在写入完成时提示成功，失败时选中仍有效的原文。按钮等待期间阻止重复写入。键盘优先处理当前控件，取消或切换目标后不能误提交。用 `tools/sol-browser.mjs` 验证浏览器行为，用桌面代理的 `TestClipboardCommandMustSucceed` 验证系统命令失败。

- JVM `SolComponentContractTest.portsKeepAccessibleAlternativesAndRespectTheWorkArea` `SolDesignSystemTest.componentRegistryMatchesJsonManifestAndSupportsAgentDiscovery`
- Node `tools/test-sol-system.mjs`
- 设备 `DesignSystemAcceptanceTest.holdDoesNotFollowAChangedTargetOrDisabledAction` `DesignSystemAcceptanceTest.holdKeyboardTapAndCancellationNeverCommit` `DesignSystemAcceptanceTest.commandPaletteMovesByKeyboardAndEscDoesNotSubmit`

## 插件运行方式、来源与授权未贯穿更新流程

2026-12-15 在临时环境指定受限进程时，旧版仍返回主线程。切换插件代次后提交旧草稿也返回成功。工作区内指向区外文件的硬链接可读取原内容。独立线程传入非文本日志可能使宿主异常退出。旧测试只核对正常命令和线程启动，未验证系统限制、工作区文件身份、旧请求和异步错误。

拒绝未知执行方式。受限进程在动态加载阶段禁用异步系统调用环，随后启用全线程过滤并验证读文件被拒绝，最后才接收插件源码。Node 24 早期创建的环曾导致退出异常。工作区拒绝硬链接和特殊文件，替换前检查真实路径。签名来源和本地文件经过预检并绑定安装内容。服务需双方许可。工作台在重载后重新同步，新增权限再次核对。Bot 会话向已绑定的驱动派发，拒绝失效的源码和授权，事件不含会话内容。

- JVM `SelfEvolvingPluginModelTest.signedPluginReviewsRequireMatchingPublisherAndVersion` `SelfEvolvingPluginModelTest.pluginReviewUsesCurrentEnvironmentAndRejectsDuplicateSubmission` `PluginWorkbenchTest.applyRequiresTheReviewedGenerationAndCompleteDraft` `PluginWorkbenchTest.newServicePeersAndDependenciesRequireAuthorization` `PluginWorkbenchTest.monitoringRejectsAnotherGenerationAndDoesNotInventSamples` `BotCoordinatorTest.pluginBotRequiresCurrentBindingAndReadOnlyText` `BotCoordinatorTest.revokedPluginDuringSessionCreationNeverReceivesPrompt`
- Node `tools/test-plugin-market.mjs` `tools/test-plugin-sandbox.mjs` `tools/test-plugin-platform.mjs` `tools/test-plugin-grants.mjs`
- 设备 `DesignSystemAcceptanceTest.pluginImportDropsStaleReviewAndKeepsSignedDraft` `DesignSystemAcceptanceTest.pluginMarketReviewsHistoryAndConfirmsAutomaticUpdates` `BotRoomAcceptanceTest.pluginDriverSelectionRequiresRebindingAfterUpdate`

## 自构建验收未指定 Android 用户

2026-12-15 运行旧的安装和恢复用例，提取的脚本片段因缺少 `user_id` 提前退出。完整看门狗会从宿主身份取得用户编号。两处独立测试补充非零用户并核对查询安装路径、创建安装任务与回退命令的目标用户。

- Node `tools/test-audit-batch3-m1.mjs` `tools/test-audit-batch4-m1.mjs`

## 宿主插件更新丢失旧版，停用后仍可用旧入口

2026-12-15 在临时目录导入缺失入口或激活抛错的版本，旧版覆盖原文件或返回成功。拒绝可选权限后，声明式命令和面板仍各注册一项。读取工作区相邻目录成功，导出遗漏 150 KB 文件。带点号的插件 ID 和 RPC 名组合后还可能调用另一个插件。冷启动时，损坏的状态或恢复记录会使核心服务无法初始化，清单 ID 错误的目录可以冒用内置插件。旧测试集中在正常启动，未覆盖异常冷启动、更新中断、关闭授权、连接更替和页面复用。

启动时核对清单与目录，恢复记录损坏时保留原件。权限状态不可读时只加载核心插件。先预检再确认，串行替换单个插件，更新前归档，激活失败恢复原目录和授权。导出与快照共用完整性检查。注册失败要传回宿主，释放时清理命令和驱动。工作区校验真实路径。宿主和页面核对当前插件、授权与代次，断线后丢弃旧结果和排队请求。原生组件校验覆盖嵌套标签页、交互动作与数量限制。

- JVM `SelfEvolvingPluginModelTest.importUsesOnlyReviewedFilesAndChosenSupportedPermissions` `SelfEvolvingPluginModelTest.pluginControlsReflectConfiguredGrantsEntryAndActualStatus` `SelfEvolvingPluginModelTest.pluginRequestsAreOrderedAndDisconnectedResultsAreDiscarded` `PluginSurfaceStateTest.sameGenerationDisableSafeModeAndDisconnectInvalidateLiveSurfaces` `PluginSurfaceStateTest.formIdentityChangesWithWorkspaceGenerationAndGrantsButNotUnrelatedRefresh` `PluginSurfaceStateTest.staleRequestDoesNotRunOrPublishAfterItsOwnerChanges` `PluginSurfaceStateTest.pluginWebViewBridgeRequiresTheOpenedGenerationWorkspaceAndRpcGrant`
- Node `tools/test-plugin-lifecycle.mjs` `tools/test-plugin-runtime.mjs` `tools/test-plugin-grants.mjs`
- 设备 `DesignSystemAcceptanceTest.pluginImportRequiresReviewAndRetainsDraftOnFailure`

## Bot 无法选用工具审批策略

2026-12-15 在只读私聊完成一轮后尝试切换到直接编辑，旧版报错「更换成员、项目或权限请另建房间」。派发时又固定了 Codex 严格审批。旧测试只验证默认值，没有覆盖用户切换和撤销。另将只读沙箱与禁止询问一起写入会话设置，旧版回读的沙箱字段为空。

在空闲房间选择各成员的执行策略。保存后由调度器按原生能力派发，复用前检查实际权限。变更时暂停定时与提交触发器，旧任务不能通过重试升权。Codex 保存并恢复沙箱范围，避免把仅自动放行误认成完全访问。

- JVM `BotCoordinatorTest.privateChatCanChangeWorkspaceWithoutLosingHistoryOrReusingSandbox` `BotCoordinatorTest.fullAccessPersistsAcrossTurnsAndRevocationStartsARestrictedSession` `BotCoordinatorTest.mixedRoomDispatchesIndependentNativeModesAndRevokesRemovedMembers` `BotCoordinatorTest.policyChangePausesTriggersAndCannotElevateAnExistingRetry` `BotCoordinatorTest.codexRestrictedNoPromptSandboxIsPreservedByConversationOptions` `BotCoordinatorTest.staleEngineStateOrLostSandboxPreventsThreadReuse`
- 设备 `BotRoomAcceptanceTest.roomPolicyRequiresSaveAndSurvivesReopenWithoutSending` `BotRoomAcceptanceTest.assignedCodexTitleSurvivesFirstTurnWithoutSampling`

## 更新界面时中断运行中的会话

2026-12-15 界面与运行服务共用安装包，覆盖安装会结束宿主进程。临时目录中的真实后台通道和模拟引擎在断线期间发出 2200 条进度，原缓冲只保留 2047 条。旧测试仅检查重连成功，未覆盖完成消息再次断线、重复调度手机操作和确认期间新任务启动。

早期会话界面使用独立安装包。模拟 Android 用户 10 时，原安装和备份命令未指定用户，验收失败。查询、安装、恢复和启动都使用目录属主对应的用户。按用户、包名和签名校验，主程序等待连续空闲，交给安装器前核对目标与摘要。后台通道按进程代次和序号确认消息。未确认的完成事件可再次投递，已派发且结果未知的手机操作不得重试。2026-12-25 移除独立会话包和快照服务。旧构建目标须在调用构建或安装前被拒绝，设备验收检查服务和权限均不存在。

- JVM `SelfBuildConfigTest.panelRequiresCompatibleProtocolPackageAndSigner` `SelfBuildConfigTest.panelSnapshotIsBoundedAndDoesNotExposePrivateToolInput` `SelfBuildConfigTest.replayRequiresSuccessfulHandlingAndDoesNotConsumeDuplicatesTwice` `SelfBuildConfigTest.confirmationRaceKeepsVerifiedCandidateUntilNextIdleWindow` `UniversalAgentTurnLifecycleTest.recoveredTurnCanFinishExactlyOnceWithoutReplacingLiveTurn`
- Node `tools/test-keepalive.mjs` `tools/test-self-update-watchdog.mjs` `tools/test-self-build.mjs` `tools/test-native-ctl.mjs`
- 设备 `ArchiveSignatureTest.androidRecognizesSingleSigner` `ArchiveSignatureTest.panelServiceRequiresSignatureAndRejectsHostAsPanel` `LiveRuntimeAcceptanceTest.restartAndRecover`

## Linux 管理的安装状态被磁盘统计阻塞

2026-12-15 在独立验收包中配置两个环境，在第一个环境加入 6000 个小文件。旧实现逐个遍历目录，直到第一个环境统计完才显示第二个环境已安装。未知状态还会显示成已停止和 0 B。旧测试只验证配置与挂载，没有核对状态到达顺序和详情直开。

列表先发布整批安装状态，存储统计最多同时处理两个环境。详情直开只请求目标环境。区分主环境和用户选中的默认环境，保留原名称搜索入口和自定义名称。验证并发、缓存失效、手动刷新、失效回调和挂载排除。设备不允许创建硬链接时，在 JVM 上用真实硬链接验证去重。

- JVM `AgentProfileAndLinuxEnvTest.linuxManagementPreservesAliasesAndCustomEnvironmentNames` `AgentProfileAndLinuxEnvTest.linuxStateSeparatesPendingMissingAndPartialStorage` `AgentProfileAndLinuxEnvTest.linuxStatsCountRealHardLinksOnce` `AgentProfileAndLinuxEnvTest.linuxStatsCoalesceRequestsAndExpireOnlyMatchingStorage` `AgentProfileAndLinuxEnvTest.linuxStatsBoundConcurrencyAndDiscardDeletedResults`
- 设备 `LinuxManagementTest.publishesEveryInstallationBeforeWalkingTheFirstTree` `LinuxManagementTest.managerShowsConfiguredEnvironmentsAndOpensDetails` `LinuxManagementTest.directDetailRefreshesOnlyThisEnvironment` `LinuxManagementTest.storageExcludesMountsAndLinksAndValidatesMarker`

## 官方远控的配对与跨设备会话

2026-12-14 Codex 返回 `env_id`、`display_name` 和分页游标，旧样本仅含 `environment_id`。电脑会显示成临时编号，下一页不可见。仅列出远控主机，按真实编号去重。配对链接和 CLI 配对 JSON 只在确认后交给 ChatGPT，不显示码值。Google 控制台使用浏览器登录，不能把已发现设备当作应用内直连。

旧 Claude 发送体缺少远程会话编号，SDK 远程回合中断未确认时还会被当作本地进程关闭。官方会话使用安装目录内的浏览器 SDK，区分历史和实时事件，远程权限逐次确认。区分凭据失效与组织拒绝授权。

Claude SDK 远程会话也持有查询对象。只有远端会话时，未指定会话的 MCP 设置曾发往电脑。本地模拟服务收到了额外的 `mcp_set_servers`。全局操作只选择本地会话，远程会话不能载入手机的 MCP 配置。

- JVM `DesktopParityAndRemoteTest.codexPairingRecognizesOfficialQrAndRejectsInvalidOrExpiredCodes`
- Node `tools/test-desktop-parity.mjs` `tools/test-claude-turn-lifecycle.mjs`
- 设备 `DesktopConnectTest.officialPairingOnlyHandsCodeToChatGptAfterConfirmation` `DesktopConnectTest.accountControllersAreAvailableWithoutLocalRuntime`

## 桌面已连接却无法打开会话

2026-12-16 新建面板只按手机安装状态筛选，已连接的电脑没有会话入口。失效配置仍会出现在当前目标中。旧版 Claude SSH 首次启动没有传入手机保存的会话编号，重新连接时无法恢复原对话。Antigravity 在手机上检查电脑目录，首次发消息还可能改用本机驱动。

连接页、会话首页和新建面板共用通过校验的目标。连接编号和配置版本随会话保存，切换前后都核对执行端。Codex 恢复时核对常驻进程，Claude SSH 首次启动与恢复共用编号，Antigravity 通过 SSH 执行 ACP，电脑目录由远端校验。账号配对和仅公钥配置保留各自的官方入口。

- JVM `DesktopParityAndRemoteTest.desktopSessionEntryRequiresVerifiedRunnableTarget` `DesktopParityAndRemoteTest.desktopSessionsRestoreOnlyTheirOwnDeviceAndDirectory`
- Node `tools/test-desktop-parity.mjs`
- 设备 `DesktopConnectTest.desktopSessionsEnterFromHomeAndActiveConnectionWithoutLocalAgents`

## 电脑连接误报成功与配对覆盖

2026-12-14 本地回显服务只完成 WebSocket 握手，旧探测就返回成功。扫码还会改写转义路径，丢失重复查询项。普通协议往返测试没有核对初始化响应。Codex 应检查初始化请求编号和客户端信息，Claude 应确认会话身份，SSH 应在指定目录检查远端程序。切换前验证合并后的配置。Codex 忙碌时保留原路由，恢复失败时明确提示。

Codex 0.177.4 的真实本机套接字使用 WebSocket，并以符号链接指向私有目录。旧样本仅覆盖直接传输的换行 JSON。通用规则继续拒绝符号链接，Codex 桥接单独核对源路径摘要、链接属主、目标目录与套接字权限。连接独立推导的目标地址。

副屏实测将 SSH 端口从 2202 改成 3422，切到 WebSocket 再切回时修改丢失。端口输入独立于保存模型，需要按协议保留原始文本和每个引擎上次选择的方式。

同一主机 ID 再次导入会覆盖已配对电脑。新增时拒绝冲突，失败保留草稿。编辑后清除旧 USB 直连与 SSH 隧道。设备用例只在独立副屏操作，网络用例使用本地回显服务、协议样本和临时目录。

- JVM `DesktopParityAndRemoteTest.desktopLinksKeepRoutingAndExtractSecretsWithoutChangingTheRequest` `DesktopParityAndRemoteTest.desktopSwitchRevertsBusyAndFailedRestartsWithoutClaimingRecovery` `DesktopParityAndRemoteTest.desktopDraftSeparatesAccountAuthAndRetainsExplicitEdits` `ComputerUseModelTest.rejectsInvalidPcPairingInsteadOfChangingDestination`
- Node `tools/test-desktop-parity.mjs` `tools/test-pc-usb-autodetect.mjs`
- 设备 `DesktopConnectTest.failedProbeKeepsDraftAndLetsUserSaveWithoutConnecting` `DesktopConnectTest.discoveryReachesSeventhDesktopAndIdentifiesSavedAction` `DesktopConnectTest.pcPairingKeepsOriginalSshDetailsAfterRejectedSave` `DesktopConnectTest.sshDraftKeepsCustomPortAndMethodAcrossTabs`

## 并行 Bot 验收错认成员

2026-12-14 辩论测试向先抵达的调用注入失败，再断言第一位成员失败。并行生成提示词会改变调用顺序，导致实际失败的是另一位成员。按步骤和会话编号定位该成员最近一次调用，保留对成功、失败和后续停止的检查。

- JVM `BotCoordinatorTest.debateRunsBlindPositionsThenCrossExaminationThenChairAndStopsOnFailure` `BotCoordinatorTest.steerTargetsRunningStepAndSkipUnlocksPanelChair` `BotCoordinatorTest.boardUpdatesWhileBusyInjectActiveItemsParseSuggestionsAndGuardRoutines`

## 不同 Bot 显示相同头像

2026-12-14 在 Android 16 独立验收包中排列 20 位同引擎成员。编号 `Aa` 与 `BB` 的头像逐像素相同。线团猫主题只按编号哈希选取五种颜色和三种花纹，其他主题直接复用引擎图标。原有测试检查了消息和名称，未比较头像。

按运行环境为现有成员保留独立编号，缺失或冲突时补齐。新建、复制、连续预览和保存都要检查占用情况。验收时区分编号去重和实际绘制，逐层检查最小缩略图，核对编辑取消和旧版数据库重开。

- JVM `BotCoordinatorTest.avatarPoolBalancesSmallGroupsAndUsesEveryCombinationOnce` `BotCoordinatorTest.missingAndDuplicateAvatarsAreRepairedOnceWithoutChangingProfiles` `BotCoordinatorTest.competingAvatarDraftsKeepDistinctFacesAfterRenameAndRemoval` `BotCoordinatorTest.changingOnlyTheAvatarKeepsSchedulesAndRunningTurnsIntact`
- 设备 `BotRoomAcceptanceTest.portraitsDistinguishTwentyMembersOnOneEngine` `BotRoomAcceptanceTest.everyPortraitLayerChangesTheRoomThumbnail` `BotRoomAcceptanceTest.avatarPreviewCancelsSavesAndGivesCopiesANewFace` `BotRoomAcceptanceTest.legacyProfilesGetUniqueAvatarsOnFirstOpenAndKeepThemOnDisk`

## Bot 编辑器的模型菜单被表单挡住

2026-12-14 在 Android 16 独立验收包中用九个模型复现。菜单注册到了根窗口，绘制顺序早于弹窗遮罩。测试树里能找到选项，实际点第二项后仍是第一项。每层对话框应在卡片外持有自己的全窗菜单，点按、返回和外部关闭先交给最上层。验收需要在应用同款窗口中实际触摸选项，检查字段变化及取消后重新打开的值。

离线时模型卡清空了本地服务商的配置。切换服务商应同步切换列表，同一来源刷新期间保留当前结果。新建 Bot 手输模型后直接保存，原先会落盘旧值。编辑器现在只维护一份可保存的草稿，独立的角色设置仍需点击应用。

- 设备 `BotRoomAcceptanceTest.modelMenuReceivesTouchesAndBackBeforeBotEditor` `BotRoomAcceptanceTest.offlineBotEditorUsesOnlyTheSelectedProvidersConfiguredModels` `BotRoomAcceptanceTest.savingNewBotKeepsTypedModelWithoutAnExtraApplyStep`

## 已命名的 Bot 首轮重复请求标题

2026-12-14 真机接力时，同一成员在首轮同时触发回答和标题请求。编排只更新了界面，Codex 仍将会话视为未命名，首条消息覆盖了任务标题并触发额外模型调用。现在先登记新会话的任务名，再写入引擎。命名回执晚于发送时仍保留标题。

- 设备 `BotRoomAcceptanceTest.assignedCodexTitleSurvivesFirstTurnWithoutSampling`

## Codex 增量工具声明被服务商拒绝

2026-12-14 使用本地 Responses 服务复现。Codex 将工具声明放入 `input` 的 `additional_tools` 项，部分中转返回 400。原网关只处理顶层 `tools`，直接转发时请求失败，转入其他协议时工具丢失。

原生接口先保留请求，仅在明确拒绝此类型时合并增量声明。按请求重建工具清单，保留命名空间、工具调用与结果，处理同名更新和撤回。兼容记录只保存接口能力，按服务商、地址和模型隔离。校验错误不触发格式重试。覆盖流式回复、会话恢复、上下文压缩和跨协议工具回传。

- Node `tools/test-cross-protocol-matrix.mjs`

## 命令摘要误报和长草稿遮挡

2026-12-14 混合日志中的通过字样与另一行的失败字样被拼成一份 pytest 报告。检测应核对完整摘要，区分 unittest、pytest 和 Gradle，跳过项不计入通过数。命令详情采用代码区配色，输出截断不影响复制原文。

长草稿和排队栏超过原渐变高度时，命令卡从输入区间隙透出，居中的回底按钮还会盖住输出。使用输入区实测上沿限制消息绘制和触控，保留列表锚点。为避让命令输出把回底按钮移到右边后，普通聊天和投递时按钮分别偏到右侧和左侧。旧检查只验证按钮可见和可点击。回底按钮应在消息区水平居中，投递时独占操作栏上方一行，长草稿、窄屏和从右到左布局都要检查中心位置。

2026-12-15 用户截图显示运行中输入 `/` 后，回底按钮和排队、引导操作隔开了命令列表与编辑器。旧布局把候选列表放在整个输入区上方，原测试只检查了按钮居中和命令匹配。命令与文件候选放在操作栏和插件栏之后，紧贴编辑器。先测量编辑器和操作区，再用剩余高度显示可滚动的候选。消息区按完整底栏裁剪，滚动范围排除候选列表的临时高度。

- JVM `ChatComposerAndDraftTest.inlineSuggestionsSitBetweenRunningControlsAndTheEditor` `ChatComposerAndDraftTest.inlineSlashPopupMatchesAsciiFullWidthAndRunningSafeCommands`
- 设备 `ActivityStatusAcceptanceTest.slashSuggestionsStayBelowRunningActionsAndTouchTheEditorWithIme`
- JVM `ui.InteractiveVisualComponentsTest.commandReportsRequireRealTestSummaries` `RuntimeKeepAliveTest.scrollControlIsCenteredAboveTheMeasuredComposer`
- 设备 `AdaptiveAppearanceAcceptanceTest.commandReportUsesCodeColorsAndOnlyAppearsAfterCompletion` `AdaptiveAppearanceAcceptanceTest.bothCommandCardsCopyTheFullPayloadEvenWhenThePreviewIsBounded`
- 设备 `AdaptiveAppearanceAcceptanceTest.deliveryHintKeepsItsIconAndBothActionsReadableAtLargeText` `ActivityStatusAcceptanceTest.runningScrollControlUsesDotsAndStillScrollsToTheLatestMessage`

## 旧会话工具调用与手机命令权限

2026-12-13 旧会话仍发送创建时登记的工具名。Codex 和 MCP 只识别新名称，导致健康检查被拒绝。兼容入口只接收已登记工具，新会话不重复注册。错误动作只提示正确用法。分身和异步任务检查同一套本机限制。

Linux 就绪曾被当作 Android Root 证据，手机操控可用也没有说明系统命令是否可用。按实际驱动区分身份，执行前复核授权与急停。隔离样本还复现了 Android 命令退出失败却显示任务完成，异步结果应保留退出码。

- JVM `MobileUseAndParityTest.restoredCodexToolKeepsArgumentsAndApprovalChecks`
- JVM `ActivityStatusTest.hostActionsAreReadableInRestoredAndLiveActivity`
- JVM `MobileUseAndParityTest.hostShellDoesNotInheritLinuxRootOrGeneralUiReadiness`
- JVM `MobileUseAndParityTest.hostShellIdentifiesTheAuthorizedDriverAndRechecksApproval`
- JVM `MobileUseAndParityTest.androidHostExecutorReportsActualExitCodeAndDoesNotRunWhenBlocked`
- JVM `MobileUseAndParityTest.oldAndNewControlsDescribeAndroidWithoutExposingCommandText`
- Node `tools/test-native-ctl.mjs`
- 设备 `ChatAcceptanceTest.restoredCodexControlCallsReachTheSameHubExactlyOnce`

## 子会话导航和执行步骤

2026-12-13 上游将工具默认标题写入说明，展开清单时重复展示。生成计划时只保存实际说明，恢复历史时过滤原有默认标题。父会话导航的固定尾宽会挤压大字号入口，按可用宽度分配标签空间。上下文进度环曾将零用量显示为百分之五，改用共享进度组件。

- JVM `PlanProgressTest.generatedTitlesAreHiddenWithoutDroppingRealPlanNotes`
- 设备 `ChatAcceptanceTest.composerUsageDistinguishesZeroUnknownAndMissingReadings`
- 设备 `ChatAcceptanceTest.antigravityApprovalAndPlan`
- 设备 `DelegationAcceptanceTest.childReturnControlWorksOnNarrowLargeTextLayout`
- 设备 `DelegationAcceptanceTest.parentShowsWaitingChildAndOpensManager`

## 统一功能名称后的升级兼容

2026-12-13 用旧版配置样本复现改名后读取到默认指令。新配置目录原本已存在，不能直接替换整棵目录。按项迁移账号池和控制配置，新文件优先。旧会话、图片和配方仍可读取，导出和新命令使用 galiais。桌面端迁移必须保留配对和急停状态。旧命令仅在内容校验通过后清理，不删除同名私人脚本。升级样本还复现了旧子代理文件重复加载、同前缀的私人扩展被清理。同步时对照前后两版登记表，核对子代理文件内容与 MCP 启动命令或地址，保留未登记的同前缀配置。

- JVM `AgentProfileAndLinuxEnvTest.legacyDataReadsUseCurrentIdentifiersOnExport`
- Node `tools/test-agent-control.mjs`

## 分身复制范围和 Linux 环境归属

2026-12-13 在临时目录复现来源分身缺失仍创建成功、同步覆盖同名私人服务。旧解析器还接受错配的引擎编号，允许挂载覆盖系统目录，配方内保留启动命令。旧用例只核对正常复制与基本脱敏。失效详情页通过默认值回退会使管理操作指向主环境。

分身按实例编号核对来源和基础引擎。各复制选项单独验证，禁用扩展只移除上次写入且未被用户修改的内容。安装在新目录中进行，校验系统目录与 Shell 后才登记。管理操作必须找到指定环境，失效编辑不能新建记录。配方只迁移可共享的设置。

同日复现旧启动请求会重建已删除的分身目录，修改分身指令后重启提示不更新，无关引擎的目录链接也会阻断会话复制。启动时必须找到原分身，重启检测读取同一份启动设置。子环境启动失败应逆序关闭本次新开的服务。启动器确认后仍需限制来宾握手长度与等待时间，避免阻塞其他环境操作。隔离启动脚本测试复现子环境挂载全部分身目录，已限制为主运行环境。

- JVM `AgentProfileAndLinuxEnvTest.guestHandshakeRejectsPartialOrUnboundedReplies` `AgentProfileAndLinuxEnvTest.failedBootStopsOnlyServicesLaunchedByThisAttempt` `AgentProfileAndLinuxEnvTest.staleEnvironmentNeverResolvesToPrimaryAndCleanupIsExact` `AgentProfileAndLinuxEnvTest.incompleteAndExternalRootFilesCannotBePublished` `AgentProfileAndLinuxEnvTest.persistedIdsNeverChangeOwnerOrBecomePrimary` `AgentProfileAndLinuxEnvTest.mountsRejectAliasesAndRuntimeOverlays` `AgentProfileAndLinuxEnvTest.recipesNeverReplayHostAccessOrCommands` `AgentProfileAndLinuxEnvTest.profileDefaultsRespectExplicitRoutingAndIsolatedHome` `AgentProfileAndLinuxEnvTest.packageActionsAndBackupConditionsFailClosed`
- 设备 `CloneEnvironmentAcceptanceTest.suiteAllowsPiAndRequiresAtLeastOneMember` `CloneEnvironmentAcceptanceTest.failedImportDoesNotPublishOrChangeDefault` `CloneEnvironmentAcceptanceTest.staleEditsCannotRecreateDeletedEntries`
- Node `tools/test-agent-cloning-and-linux-envs.mjs` `tools/test-agent-control.mjs`

## 分身配置和重启误用默认实例

2026-12-13 用两个临时 Codex 分身复现。配置编辑器按基础引擎选文件，分身读到了默认配置。后台可以启动分身，却拒绝单独停止它。专用编辑器还会沿目录链接读到另一分身。原有测试只验证分身专用配置接口，未从通用编辑器和重启入口检查真实进程。使用 Codex 0.177.4 还复现了新会话在首次发送前重启后无法读取。Claude Code 2.1.346 的插件和技能重载均返回成功，新增的 MCP 却没有接入。

2026-12-15 在 Android 宿主快速将技能内容从 `example` 改为 `updated`，两次写入的文件大小和时间戳一致，应用漏掉了更新。编辑器支持范围内的可读配置和技能按内容核对，保留原有分身隔离、链接检查和读取上限。测试固定修改时间，分别覆盖只改时间和等长改写。

同日在临时目录复现 Codex 同步本地网关后反复提示配置和 MCP 更新。配置指纹未变，首次检查却按整份 TOML 的修改时间判定。切换项目和断线重连会重新触发首次检查。Codex 后台在启动和自动恢复前记录全局启动配置、MCP 与技能的摘要，按进程代次和项目分别核对。旧进程缺少摘要时，带网关配置的文件从首次观察开始比较。忽略只对相同内容有效，工具重载通过核对才更新工具记录。覆盖原样重写、端口和字段顺序变化、首次打开聊天前修改、删除、分身隔离和同一后台进程内的恢复。使用 Codex 0.177.4 在临时目录实际执行 `config/batchWrite`，还发现首次启动时自动安装的 7 个系统技能会触发重载提示。仅跳过当前实例全局技能目录中带官方安装标记的 `.system`，项目同名目录和无标记目录仍需检查。

同日真机取消排队后记录到 8 条电源状态通知，重启探测与中断均为零。验收曾把同名的单向通知也计为重启探测。按请求编号和电源字段区分两者，并检查原任务仍在运行。

配置定位、重启和排队都用完整实例编号。先确认任务和审批结束，保留空会话原有标题，再重启目标并核对新进程。断线后仍须向后台核实任务和待审批请求。工具重载需回读全部 MCP 分页和技能，不能清除尚未应用的启动配置。Claude 通过 SDK 更新当前会话的 MCP，保留内置委派并核对连接状态。检查另外一个分身、默认实例和终端仍可用。

- JVM `AgentReloadTest.channelIdentityAndBusyScope` `AgentReloadTest.waitsForOnlyTheTargetAndCoalescesRequests` `AgentReloadTest.rechecksAfterLockAndDefersIfDaemonBusy` `AgentReloadTest.cancelledWorkDoesNotReturnAndFailedReloadCanRetry` `AgentReloadTest.runningRestartCannotBeCancelledOrDuplicated` `AgentReloadTest.toolsNeverClearAnUnappliedStartupChange` `AgentReloadTest.readbackRejectsMissingOrBrokenServices` `AgentReloadTest.ignoredChangesFollowTheBackendAndRespectProjectBoundaries` `AgentReloadTest.verifiedToolReloadSurvivesReconnectAndDetectsReverts`
- 设备 `AgentReloadAcceptanceTest.restartCanBeDismissedOrCancelledWhileBusy` `AgentReloadAcceptanceTest.reloadVerifiesEveryPageAndTheSelectedWorkspace` `AgentReloadAcceptanceTest.claudeReloadChecksTheSelectedSessionAndRejectsFailedServers` `AgentReloadAcceptanceTest.ignoredGlobalChangeStaysDismissedUntilTheNextEdit`
- Node `tools/test-agent-control.mjs` `tools/test-claude-turn-lifecycle.mjs` `tools/test-agent-config.mjs`

## 会话切换服务商时弹窗被遮挡

2026-12-13 在 Android 16 的独立验收包复现。聊天页的模型抽屉使用独立窗口。多模型和手动填写模型的弹窗挂到了底下的聊天窗口，点击服务商后看不到选项。单模型切换失败时，错误提示也在抽屉后面。原测试只覆盖当前服务商的模型与推理档位，没有检查弹窗所属窗口。

从输入框依次进入「更多模型与服务商」和目标服务商。模型选择框必须在抽屉窗口中，取消不改路由，失败保留原选择并能重试。核对会话历史、草稿、下一轮模型和本地网关的实际转发目标。

- 设备 `ProviderSwitchTest.modelPromptIsInsideTheSheetAndCancellationDoesNotSwitch` `ProviderSwitchTest.singleModelFailureIsVisibleAndCanBeRetried` `ProviderSwitchTest.codexSwitchUsesChosenModelInTheSameConversation` `ProviderSwitchTest.activeTurnBlocksSwitchUntilIdleThenManualModelIsApplied` `ProviderSwitchTest.switchingBackToOfficialMigratesOnlyAfterConfirmation`
- Node `tools/test-provider-parameters.mjs`

## 项目回归测试误派发

2026-12-13 在临时 Git 仓库复现。上下限颠倒的配置仍能通过 JSON 语法检查。接入项目测试后，缺依赖等普通异常也曾被当成可自动修复的回归。只看通过率还无法发现用例被替换、旧失败消失但发生新失败的情况。

项目测试单独授权。核对测试版本、用例身份、运行计数和退出状态。异常中断、跳过、缺项或计数矛盾都不能派发。继续返工前比较失败序号，要求新集合是旧集合的真子集。系统未授权运行测试时保持原有文件检查。

- JVM `MaintenancePolicyTest.projectChecksPinTheTestAndEveryReproducedCase` `SuperAgentCoordinatorTest.regressionRepairRejectsAWeakerOrSubstitutedCheck`
- 设备 `MaintenanceEditorTest.testsAreOptInAndRequireAnIndependentFile` `SuperAgentDeliveryTest.pinnedTestsDetectBrokenConfigurationAndRefuseReplacement`
- Node `tools/test-super-agent-maintenance.mjs`

## 文档巡检范围与移动歧义

2026-12-13 在本仓库复现跨目录引用和标题标点导致的误报。用临时仓库复现隐藏子目录里的二进制文档导致检查中止。两个原文件内容相同、同时删除后仅新增一个同内容文件时，单看新版本会误判为唯一移动。

批量读取正文前过滤隐藏路径与发布说明。范围外引用单列，越出仓库的路径继续阻止生成补丁。按内容核对移动时，旧版和新版都必须只匹配一个路径。用真实 Git 仓库验证跨文件补丁可应用，歧义时仅报告问题。

- Node `tools/test-super-agent-maintenance.mjs`

## 维护工单在派发前中断

2026-12-13 核查到保存修复输入与创建工单分两步执行。中间退出可能留下已记账但无工单的输入。原恢复测试只检查未完成任务会阻塞。新增测试在旧版上将已持久化且从未启动的维护工单恢复成了阻塞状态。

巡检结果、授权、工单编号和初始队列行同事务提交。启动前必须先持久化执行状态。只有未经尝试的初始维护工单可以在计划恢复后重新入队，已启动、取消、丢失授权和普通工单继续阻塞。数据库测试覆盖缺工单回滚、重复提交和重开。

- JVM `SuperAgentCoordinatorTest.onlyCommittedUnstartedRepairsMayReenterTheQueue` `SuperAgentCoordinatorTest.repairRecoveryWaitsForAdmissionAndStartsExactlyOneAttempt`
- 设备 `MaintenanceStoreTest.committedRepairSurvivesRestartAndMissingIntentRollsBack`

## 维护检查漏报改动和测试缺项

2026-12-13 在独立仓库复现。只暂存的文件和改名显示为零项。移除设备用例的测试注解后引用检查仍然通过。一份仅含 54 个历史用例、声明有跳过的报告也能通过。旧检查仅查同名函数和部分报告，未核对完整测试清单。旧版只检查 Node 脚本是否存在，未核对实际执行。

改动范围取暂存区、工作区、未跟踪文件和指定提交范围的并集。按测试注解建立清单，逐项核对结果。设备验收核对批次、两份 APK 和每个用例的开始与结束状态。上游连接失败时不能将本地固定版本报告为最新。

- Python `RepositoryTest.test_staged_only` `RepositoryTest.test_staged_rename_and_unicode` `RepositoryTest.test_shared_theme` `RepositoryTest.test_registry_does_not_accept_a_helper_or_comment` `RepositoryTest.test_incomplete_suite_cannot_pass` `RepositoryTest.test_skipped_counter_cannot_pass` `RepositoryTest.test_node_needs_completion_and_each_registered_call` `DeviceReportTest.test_stale_packages_mode_and_wrong_target` `DeviceReportTest.test_ignored_failed_truncated_and_duplicate_events`
- Node `tools/test-cli-watch.mjs` `tools/test-catalog-frames.mjs`

## 外部文件夹挂载后闪退

2026-12-12 复现。系统选择器返回授权后，文件页在创建工具浮层时向本地路径解析器传入 `saf://`，触发 `IllegalStateException`。此前仅验证了授权与绑定，漏过文件页重组。旧实现上有效授权和失效目录均在 `FilesProOverlayHost` 失败。

目录浏览应走文档提供程序。本地工具按需检查两侧目录，遇到授权目录给出提示，禁止回退到默认工作区。卸载后所有标签页、双向历史和上次位置都要清除相关引用，保留相似前缀。真机须从文件页进入选择器，再检查子目录、切换、原文件写入和撤权。

- JVM `engine.fs.ExternalTreeRegressionTest.fileBrowserDoesNotBypassTheStorageRouter` `engine.fs.ExternalTreeRegressionTest.documentTreesNeverReachPhysicalResolution` `engine.fs.ExternalTreeRegressionTest.localToolsPreserveOrderAndNeverRedirectMissingDestinations` `engine.fs.ExternalTreeRegressionTest.unmountPurgesOnlyItsTreeAndBindingsFromBothDirections` `DirectWorkspacesTest.staysInGrantAndRejectsUnsafeMountNames`
- 设备 `FilesScreenTest.lostTreeIsRecoverableFromTheFilesScreen` `DirectWorkspaceDeviceTest.isolatedExternalDirectory` `ExternalTreePickerTest.persistBindAndRevoke`

## 直接工作区重入、撤权和副本隔离

2026-12-13 对照 #3 复查。旧测试只检查了首次绑定和读写。文件标签把「子目录 a」显示为挂载编号，重新进入仍给出首次连接提示。设置外部目录为默认项目后，副本目标落到了原目录下的 mounts 中。真机卸载后未列入项目的子目录仍受信任。模拟系统授权丢失时，重启检查跳过了绑定，仍保留关联和信任。

显示名与执行路径分开。已关联的父目录可直接提供子目录，重入不能触发重启。同步副本必须位于独立的 Linux 目录，写回前必须有明确的副本记录。撤权要清理关联、默认项目、折叠和全部下级信任，保留相似前缀和独立副本。系统收回权限时保留可重新授权的目录入口。

2026-12-13 锁屏复测时，自动化服务在超时后断开，测试恢复服务标志时的空指针掩盖了原始错误并留下测试目录。系统选择器验收先确认设备已亮屏解锁，断开时仍清理虚拟显示和临时目录。锁屏中止不计为通过。

- JVM `DirectWorkspacesTest.externalNamesKeepNavigationTargetsAndDistinguishNestedProjects` `DirectWorkspacesTest.reusesTheNearestConnectedAncestorWithinTheGrant` `DirectWorkspacesTest.syncingACopyNeverWritesInsideTheOriginalOrAnotherExternalProject` `DirectWorkspacesTest.projectPickerRoutesOnlyMountedTreesToPhoneStorage`
- 设备 `DirectWorkspaceDeviceTest.removingExpiredTreeClearsNestedTrustWithoutTouchingNeighbors` `DirectWorkspaceDeviceTest.runtimeRefreshDropsRevokedBindingsButKeepsTheCopy` `ExternalTreePickerTest.persistBindAndRevoke`

## 安装选择和重复进度

新装时允许选择四个 Agent，未确认前不下载。工作区独立可用。下载、解压和校验共用一个进度来源，管理页和详情页分别只显示一条进度。Pi 保留自己的安装状态。总量未知时不显示百分比。测试同时覆盖冷启动、取消和重复进入。

- JVM `AgentFeedbackTest.onlyOneProgressOwnerPerAgent` `AgentFeedbackTest.byteCountsAndProgressAreOnlyForActiveTransfers` `AgentFeedbackTest.notificationDismissalAndCancellationDoNotRetainOldActions`
- 设备 `AgentChooserTest.freshInstallOffersAllAgents` `OnDemandRuntimeTest.isolatedRuntime` `AgentFeedbackDeviceTest.agentsHaveOneProgressIndicatorAndDismissibleNotices`

## 工具图片与活动状态

图片折叠时不加载原图，展开显示缩略图，点击后按像素预算打开大图，加载失败可重试。已有活跃命令时应显示动作，不能被旧摘要、已完成事件或笼统的等待提示覆盖。只展示官方可见事件和摘要。

- JVM `ToolImagesTest.imageToolsAndFileReads` `ToolImagesTest.fullScreenshotsKeepTheirResolutionWithinPixelBudget` `ActivityStatusTest.aFinishedTrailingItemAndOldFocusDoNotHideAnActiveCommand`
- 设备 `ToolImagePreviewTest.expandAndPreviewOnDevice` `ActivityStatusAcceptanceTest.codexWireSummaryCommandAndExitStatus` `ActivityStatusAcceptanceTest.claudeWireTaskProgressAndFile`

## 折叠区与换行按钮贴边

2026-12-13 在 Android 16 真机的独立显示上复现。Super Agent 的外层抽屉有间距，折叠区内部的项目按钮与工作区卡片却相隔 0 dp。外部目录、批量重命名和聊天操作换行后也相隔 0 dp。插件容器内的按钮、预览失败提示与重试按钮同样贴边。288 dp 宽度下手动派发的最后一个模板被截断。

让直接排列子项的容器设置间距。卡片按需启用内部行距，保留分组列表的分隔线。用实际边界验证单项目、多项目换行、动态隐藏、紧凑和舒展布局，同时点击末行按钮检查结果。

- 设备 `SectionSpacingTest.projectChipsClearTheWorkspaceCardEvenWhenWrapped` `SectionSpacingTest.dispatchTemplatesStayReadableAndSelectable` `SectionSpacingTest.wrappedExternalDirectoryActionsHaveRowSpacing` `SectionSpacingTest.batchRenameOptionsClearTheNextLine` `SectionSpacingTest.narrowQueueDockSeparatesActions` `SectionSpacingTest.pluginContainerSeparatesButtons` `SectionSpacingTest.previewRetryClearsTheFailureMessage` `SectionSpacingTest.cardSpacingOnlySeparatesVisibleChildren`

## 应用角色模型后推理强度丢失

2026-12-13 在 Android 16 真机复现。总控规划选择 Antigravity 的 Gemini 4 Neon，选中「极高」再点「应用」，重新读取设置时 `xhigh` 变成 `null`。手动应用和列表选择各自清空了强度。只验证选择后的高亮会漏掉第二次写入。

两种入口共用模型更新逻辑。重复应用同一模型保留强度。新模型支持该档位或能力未知时也保留，明确不支持时回到自动并告知原因。官方服务商与跟随默认分开解析。检查落盘值、其他角色和各角色实际传给编排宿主的档位。

- JVM `RoleRouteModelTest.reapplyingSameModelNeverResetsEffort` `RoleRouteModelTest.compatibleAliasesUnknownModelsAndDefaultPreserveExplicitEffort` `RoleRouteModelTest.onlyKnownIncompatibilityClearsEffortWhenChangingModels` `SuperAgentCoordinatorTest.allThreeEnginesCompleteUsingTheirOwnRoutingAndFreshResults` `SuperAgentCoordinatorTest.orchestratorPlanDependencyOrderAndAutoReviewReviseLoopWorkEndToEnd`
- 设备 `RoleRouteAndDeletionTest.applyingTheOrchestratorModelPreservesExplicitEffort` `RoleRouteAndDeletionTest.explicitOfficialCatalogKeepsCompatibleEffortWhenDefaultIsThirdParty`

## 删除确认时整页闪烁

2026-12-13 在 Android 16 真机复现。确认删除时业务层立即移除了弹窗，遮罩亮度在白底上从 107 直接跳到 255，三次采样为 107 → 255 → 255。原先只有部分取消路径播放退场动画。同一帧连续激活还会提交两次。

确认操作立即执行，窗口在业务层关闭弹窗时一同淡出卡片和遮罩。退场期间移除交互和副作用。真机用受控时钟分别采样遮罩和卡片，再通过会话、服务商和文件页面验证删除目标、失败恢复及相邻条目。另验收减少动态效果、抽屉返回和重复激活。

- 设备 `RoleRouteAndDeletionTest.confirmingDeletionFadesTheScrimInsteadOfFlashingThePage` `RoleRouteAndDeletionTest.dismissalOnlyFollowsActualRemovalAndAllowsRetry` `RoleRouteAndDeletionTest.repeatedActivationBeforeTheNextFrameDeletesOnlyOnce` `RoleRouteAndDeletionTest.sheetBackDismissesOnlyTheTopConfirmation` `RoleRouteAndDeletionTest.reducedMotionClosesWithoutLeavingAScrim` `RoleRouteAndDeletionTest.conversationDeletionSendsOnceAndRestoresOnFailure` `RoleRouteAndDeletionTest.deletingAProviderLeavesOtherSettingsIntact` `RoleRouteAndDeletionTest.deletingAFileKeepsItsSiblingAndCurrentDirectory`

## 从会话列表和指定轮次新建会话

2026-12-13 在独立测试包中复现。列表复制未打开的 Codex 会话时先恢复了原线程，且复制任务会随原列表项移出屏幕而取消。回复下方缺少按轮新建入口。Agent Hub 按用户消息标识截断会遗漏当轮回答。Antigravity 原生会话只同步索引时还会复制出空记录。旧版还会把复制来源当作父会话。

复制任务跟随页面，只打开独立的新标识。按轮复制在下一条真实提问前截止，失效节点不能改为复制整段。原生记录按完整标识查找，不能用短前缀猜测。保留委派、原生子代理与 Git 分支。Claude SDK 会重新分配消息标识，按轮次和附件内容核对后再复制本地附件索引。

- JVM `DelegationConfigurationTest.independentConversationTitlesRemoveOnlyGeneratedMarkersWithinTheEngineLimit` `DelegationConfigurationTest.savedForkOptionsRestoreAsIndependentWhileDelegationRemainsLinked` `DelegationConfigurationTest.copyNeverUsesOriginalIdOrTurnsAnAgentIntoAnIndependentConversation` `AuditBatch2M2AndroidTest.targetedForkChecksEarlierPagesAndRejectsMissingNode` `AuditBatch2M2AndroidTest.forkedAttachmentsSurviveRemovingSourceWithoutCopyingLaterMessages`
- 设备 `ConversationForkTest.listCopiesUnopenedConversationWithoutResumingIt` `ConversationForkTest.replyActionUsesSelectedTurnEvenWhenPromptsRepeat` `ConversationForkTest.completedTurnStillCopiesWhileNextTurnIsInProgress` `ConversationForkTest.claudeUsesCompleteTurnAndIndependentProviderSettings` `ConversationForkTest.hubUsesCompleteTurnAndIndependentProviderSettings` `ConversationForkTest.invalidCopyDoesNotOpenOrModifySourceAndCanRetry`
- Node `tools/test-claude-turn-lifecycle.mjs` `tools/test-audit-batch2-m2-android.mjs` `tools/test-native-ctl.mjs`

## 滚动到边缘时出现黑条

2026-12-13 确认公共主题仍启用系统过度滚动效果。由主题统一关闭边缘拉伸和发光，聊天记录的下拉加载保留自己的手势处理。验收时用浅色列表分别在顶部和底部保持拖动，采样边缘像素，并检查正常滚动。

- 设备 `ConversationForkTest.scrollingPastBothEndsKeepsScrollingWithoutSystemEdgeEffects`

## 状态栏下方重复显示背景图

2026-12-13 在 Android 16 真机的独立显示上复现。主导航已铺满整屏，SSH、文件、设置和插件页又按扣除系统栏后的高度裁剪同一张图。状态栏下方重复显示图片顶部，切换标签时背景也会错位。之前只验收了图片导入和缩放。

主导航统一绘制背景和纹理，标签只排列内容。独立页面和主题预览保留自己的画布。导入顶端带色带的图片，分别模拟悬浮底栏和固定底栏的留白，切换各标签后与整屏背景逐像素比对顶部两段采样。

- 设备 `BackdropImportAcceptanceTest.floatingTabsKeepOneBackdropBelowTheStatusBar` `BackdropImportAcceptanceTest.dockedTabsKeepOneBackdropBelowTheStatusBar`

## 返回手势遮住背景图

2026-12-13 在 Android 16 真机上复现。原测试只比对静止标签的顶部。拖动返回时，`PageLayers` 给前后两页铺上纯色，左右各拖到一半，文件列表空白处整行 1080 个像素都变色。嵌套设置页各自绘制背景，拖动到 20% 时有 436 个像素错位。模式选择页和气泡工作台也只绘制了纯色。

主标签和局部页面栈分别由最外层绘制背景。返回时按实际位移裁剪上一页，抵消视差，避免内容透到当前页。独立入口使用整窗主题背景。用内置图和导入色带图检查两个方向、回拉、取消、完成和减弱动效，同时核对文件行位移。

- JVM `UiTransitionAndTabStabilityTest.backRevealClipsOnlyTheExposedStripAfterParallax`
- 设备 `FilesScreenTest.returningFromFolderKeepsBackdropAcrossTheListAndRevealedParent` `BackdropImportAcceptanceTest.returningHomeRevealsOnlyTheExposedStripOverTheImportedBackdrop` `BackdropImportAcceptanceTest.rtlLocalStackRevealsOnlyTheExposedStripOverTheImportedBackdrop` `BackdropImportAcceptanceTest.standalonePagesUseTheFullWindowBackdrop`

## 聊天上下边缘持续模糊

2026-12-13 复查发现，长会话松手后仍有黑边。聊天列表只要能往回滚，就在实心顶栏下方绘制 10 dp 磨砂或渐变。白底列表的端点拖动测试没有经过聊天页，漏掉了这层遮罩。当时只移除了顶部遮罩，保留了底部效果。

2026-12-14 消息区已按输入区上沿裁剪，仍在最后 18 dp 叠加磨砂，关闭特效时还会绘制渐变。旧测试要求末行像素发生变化，反而保留了这条横带。停止录制消息列表，阴影仅在输入区内绘制。浅色、深色大字号和生成中切换阴影，检查消息上下沿稳定，并把同一段文字滚到下沿排查常驻渐变。Android 13 及以上另查输入框阴影生效。

- JVM `RuntimeKeepAliveTest.scrollingChatNeverRecordsOrOverlaysTheTimelineForComposerEffects` `FlagshipUxBenchmarkTest.composerShadowUsesOnlyGeometryWithNoMessageTexture`

- 设备 `ChatTopEdgeTest.lightChatKeepsFirstLineClear` `ChatTopEdgeTest.darkChatKeepsFirstLineClear` `ChatTopEdgeTest.streamingChatKeepsFirstLineClear`

## 标签切换和预测性返回

2026-12-14 真机复现。两页透明度之和为一，逐层覆盖仍会二次衰减下层。黑底红蓝页在 96 毫秒时两个通道之和只有 196。两页各占一半时跳往第三页，首帧又变成了纯红。现在仅在切换期间隔离背景，按权重合成页面。连续切换最多保留两个淡出页，反向时用同一帧的参照画面核对颜色。目录和局部返回不额外持有历史页面。

Bot 中心切换时清空了共用搜索词，旧页在退出前先恢复完整列表。房间和 Bot 分开保存搜索与滚动状态，搜索栏与离线提示各绘制一次。快速切换三页后回到原页，应保留原筛选结果。切回房间后，常驻任务页仍暴露同名入口。只有当前页应提供可操作的语义节点。

- JVM `UiTransitionAndTabStabilityTest.thirdTabKeepsBothVisibleFramesAndCanReturnToEitherOne`
- 设备 `PageMotionTest.tabFramesBlendWithoutExposingTheBackdrop` `BotRoomAcceptanceTest.centerKeepsEachSearchWhenTabsChangeQuickly` `BotRoomAcceptanceTest.panelHighlightsChairAndOpensTheirSession`

2026-12-13 在独立验收包复现。文件页按存储域索引决定是否播放动画，同一标签内进入目录时先清空列表，新行横坐标三次采样均为 42 px。转场应在目标数据可绘制后开始。等待读取时保留原列表并屏蔽输入，过期请求不得回写。手势完成后直接接续预览。

长目录验收还复现了应用专属目录为空时误报缺少所有文件访问权限。公共目录可能被分区存储过滤。应用自己的外部文件或缓存目录成功返回空列表时，应直接显示空态。验证时不授予额外存储权限。

单测只看最终页会漏掉动画硬切。普通模式需检查中间帧和快速反向。返回预览跟随实际边缘，取消不改目录历史，提交后只前进一次。减少动态效果单独验证。

- JVM `UiTransitionAndTabStabilityTest.tabBodiesBothMoveAndPassThroughVisibleIntermediateFrames` `UiTransitionAndTabStabilityTest.gestureDirectionIsPhysicalButToolbarAndTabPositionsFollowLayoutDirection` `UiTransitionAndTabStabilityTest.fileBackPreviewUsesTheSameHistoryOrParentAsTheCommittedReturn`
- 设备 `MotionAcceptanceTest.bothTabHostsRenderIntermediateFramesAndReducedMotionSettlesDirectly` `MotionAcceptanceTest.directoryPreviewLeavesHistoryAloneAndRespectsSearchAndHiddenTabs`
- 设备 `FilesScreenTest.openingAndReturningFromFolderMovesListInOppositeDirections` `FilesScreenTest.delayedDirectoryStaysVisibleButInertAndOnlyLatestResultMovesIn` `FilesScreenTest.gridEmptyStateSearchAndGestureReturnRestoreTheScrolledFolder`
- 设备 `PageMotionTest.localPagesReverseInPlaceAndFollowBackGestureWithoutReplaying` `PageMotionTest.conversationRouteMovesOnlyTheFrontPageAndReleasesItAfterPop`

## 安装器提示缺少签名

2026-12-12 核验 GitHub 的 v1.0.6 ARM64 包。文件 SHA-256 与发布记录一致，V2 验证通过，按 API 23 检查时缺少 META-INF/MANIFEST.MF。以应用最低版本为下限会漏掉 JAR 签名缺失。一加 Ace 2 的安装失败仍需在同机用完整文件复测。

打包和发布均要求同一证书的 V1、V2、V3 签名。官方仓库额外匹配已发布证书的 SHA-256。检查 APK 的对齐和摘要，禁止用调试包覆盖正式安装。

- 构建 `:app:verifyReleaseRuntimePackage` `:app:verifyDebugRuntimePackage`
- 验证 `apksigner verify --min-sdk-version 23 --verbose --print-certs`
- 设备 `ArchiveSignatureTest.androidRecognizesSingleSigner`

## 工单存盘失败和下游误派发

2026-12-12 复现。旧协调器发起异步保存后立即创建工作树，存盘失败仍会启动模型。取消父工单只停止了当前会话，排队的子孙仍可能启动。进一步注入合并回执写入失败和运行环境切换，还观察到下游提前执行及旧回调带回已切换环境的工单。

派发前等待保存确认，取消前阻断全部后代。保留环境归属和操作代次。合并回执未持久化时只核对交付结果。真实数据库测试同时验证多次触发只认领一次，普通委派和工单的预留不能超出共享预算。

- JVM `SuperAgentCoordinatorTest.unsavedExecutionMustNotCreateWorktreeOrStartModel` `SuperAgentCoordinatorTest.cancelledParentStopsQueuedDescendants` `SuperAgentCoordinatorTest.lostReceiptWriteKeepsDeliveryPendingUntilInspected` `SuperAgentCoordinatorTest.environmentReplacementNeverImportsRunningWorkFromOldCallbacks` `MaintenancePolicyTest.sameIssueAggregatesAndOnlyVerifiedSuccessResetsTheBaseline`
- 设备 `MaintenanceStoreTest.concurrentClaimsRecoveryAndBudgetAreAtomic` `SuperAgentDeliveryTest.verifiedIntegrationAndStaleConfirmation`
- Node `tools/test-super-agent-maintenance.mjs`

## 审查后内容变化与工单旧写入

2026-12-12 在临时仓库复现。旧版展示 v1 后会将未审的 v2 一并合入。两个工单分别修改下限和上限时各自检查成功，合并后约束失效。旧实现仅测试 Git 冲突和正常保存顺序。直接发送旧记录还能把已合并工单退回执行中。

合并按冻结的集成版本交付，验收绑定到候选、目标、测试文件和合并选项。合并前保存请求，响应丢失时查回执。模型结论和空报告不能代替验证。保存工单要检查预期修订号。部分暂存或清理不确定时保留现场，禁止批量清除。

- JVM `SuperAgentCoordinatorTest.changesInvalidateVerificationAndModelApprovalCannotDeliver` `SuperAgentCoordinatorTest.savedIntentRecoversLostMergeResponseWithoutSecondDelivery` `SuperAgentCoordinatorTest.plannerValidatesAllEdgesAndWaitsForEveryParent`
- 设备 `SuperAgentDeliveryTest.verifiedIntegrationAndStaleConfirmation`
- Node `tools/test-super-agent-worktrees.mjs`

## 空测试文件取得工单验收凭据

2026-12-13 在 GitHub Actions 和本地 Node 24.22.3 复现。未注册用例的文件也收到一条带行号的通过事件。旧检查用源码位置识别真实用例，内置 Node 22.14.0 的占位事件没有行号，单版本验证漏掉了误判。

在测试运行器初始化时加载指定模块，关闭自动文件发现。核对实际用例事件与汇总计数。空文件、空套件、跳过、待办和加载失败都不能取得验收凭据。另用真实嵌套用例检查通过计数。

- Node `tools/test-super-agent-worktrees.mjs`

## 产物工作台超出 DEX 寄存器上限

2026-12-12 独立 Debug 验收包在工作台布局方法使用 256 个寄存器，Release 经 R8 优化后没有暴露该问题。仅提取标题行仍超限。将顶栏、画布和底栏分别编译为独立 Compose 内容后，保留原来的 255 上限，继续检查未压缩的 Debug 包和优化后的 Release 包。

- 构建 `:app:verifyDebugRuntimePackage` `:app:verifyReleaseRuntimePackage`

## 清理、取消与维护工单的授权边界

2026-12-13 复现。人工验收后清除父工单会解除子工单的实测要求。取消父工单后，正在验收或已验收的后代仍能合并。保存合并意图期间取消也未阻止发送。旧测试只检查排队和执行阶段，遗漏验收、清理和持久化交错。清理期间切换环境还可能删掉新环境的同名工单。隔离目录消失后再次清理会强删重建的同名分支。

取消要覆盖整个依赖图，迟到结果只能补充现场信息。已发出的合并保留核对凭据。清理仅解除已满足的普通依赖。清理前后核对环境、工作树和分支提交。维护工单验收及交付都要匹配授权提交，损坏的报告不能降级为人工通过。旧版已取消的工单恢复时作废审批，缺少计数的失败报告不能显示负数。

- JVM `SuperAgentCoordinatorTest.removingManuallyAcceptedParentCannotBypassRequiredTests` `SuperAgentCoordinatorTest.parentCancellationInvalidatesAlreadyVerifiedDescendant` `SuperAgentCoordinatorTest.lateVerificationCannotUndoAncestorCancellation` `SuperAgentCoordinatorTest.cancellingWhileSavingTheIntentStopsDeliveryBeforeTheRpc` `SuperAgentCoordinatorTest.removingAnOldWorktreeCannotDeleteItsNamesakeAfterEnvironmentChange` `SuperAgentCoordinatorTest.deletingAnActiveParentCannotLeaveAReviewOrphaned` `SuperAgentCoordinatorTest.maintenanceVerificationCannotAuthorizeAnotherHead` `MaintenancePolicyTest.malformedStoredEvidenceCannotBecomeAManualPass` `MaintenancePolicyTest.failedOrMalformedReportsNeverBecomeSuccessfulTestEvidence` `MaintenancePolicyTest.failedVerificationWithoutCountersCannotDisplayNegativeTotals` `MaintenancePolicyTest.restoredCancellationCannotDisplayAnApprovalFromAnOlderBuild`
- Node `tools/test-super-agent-maintenance.mjs` `tools/test-super-agent-worktrees.mjs`
- 设备 `SuperAgentDeliveryTest.verifiedIntegrationAndStaleConfirmation`

## 条件派发与延迟巡检

2026-12-13 复现。没有前置任务的失败分支直接启动，深层分支跳过不彻底。失败记录延迟落盘时，等待中的分支需要其他操作才会唤醒。之前用同步保存和短依赖链测试，没有覆盖这些时序。周期检查则把完成时刻或重试时间用作下轮基准，导致计划漂移，漏检窗口提前清空。

规划、直接提交与恢复重试共用条件限制。落盘确认后重新检查队列。按原始计划合并错过的周期，重试和事件采用独立唤醒时间。真机使用充电条件和真实 JobScheduler，检查巡检来源、回执数量、下一轮安排与撤销。

- JVM `SuperAgentCoordinatorTest.failureBranchWaitsForCommitThenRunsWithoutAnotherSignal` `SuperAgentCoordinatorTest.skippedConditionStopsArbitrarilyDeepBranches` `SuperAgentCoordinatorTest.conditionalRootIsNotAnUnconditionalWorker` `SuperAgentCoordinatorTest.directSubmissionRejectsEmptyOrBlankDependencies` `SuperAgentCoordinatorTest.restoredConditionalRootCannotStartOnRetry` `MaintenancePolicyTest.delayedAndMissedTriggersKeepTheOriginalClock` `MaintenancePolicyTest.aRetryMustNotMoveTheNextCalendarRunOrDiscardTheMissedWindow`
- 设备 `SuperAgentDeliveryTest.verifiedIntegrationAndStaleConfirmation`

## 重试推迟常规巡检

2026-12-14 用模拟时钟复现。距常规巡检还有两分钟时检查失败，原逻辑优先读取十五分钟后的重试时间。之前的回归只核对周期基准，遗漏了实际唤醒时刻。失败重试和条件延后都应保留更早的巡检。自动巡检按计划时区处理跨午夜和夏令时，报告与系统调度采用同一计算。

夏令时回拨前若当天的巡检时段已结束，直接查找次日时段会漏掉回拨后再次出现的时段。调度在时区偏移变化时重新判断当前时段。

自定义上限与不限状态分别保存。不限修复不改变项目预算、未知费用拦截、目标授权和无进展停止条件。留空兼容已有项目预算，轮次为零仍暂停派发。

- JVM `MaintenancePolicyTest.scheduledCheckIsNotDelayedByALateFailureOrDeferral` `MaintenancePolicyTest.savedRetryAndReuseSettingsControlTheNextRun` `MaintenancePolicyTest.automaticWindowCoversMidnightMissedChecksRetriesAndDst` `MaintenancePolicyTest.clockRollbackCanReopenAWindowThatAlreadyClosed`
- JVM `MaintenancePolicyTest.optionalRepairLimitsNeverOverrideRevocationOrOutstandingCosts` `MaintenancePolicyTest.foreverAndDisabledLimitsSurviveEditingWithoutChangingOtherPolicies` `MaintenancePolicyTest.invalidLimitsOnlyBlockTheirOwnActiveFields` `MaintenancePolicyTest.optionalLookbackAndAlertsAreLocalToTheirKinds` `MaintenancePolicyTest.unlimitedReuseAndZeroRetriesNeverHideAFailedCheck`
- 设备 `MaintenanceEditorTest.advancedLimitsRestoreDraftValuesAndPreviewTheActualPolicy` `MaintenanceEditorTest.unlimitedAlertAndIssueHistoryStayIndependent` `MaintenanceStoreTest.unlimitedPlanStillHonorsSharedBudgetAndRevocation`

## 维护计划自定义数值被拒绝或改写

2026-12-13 复现。编辑页只提供固定选项，模型校验也会拒绝 25 小时、每天 8 轮和单次 137 分钟。调度按整天换算长周期，导致 25 小时少算 1 小时。旧计划只保存到期时刻，重新编辑一律预填 30 天。旧测试只覆盖预设周期，未核对用户输入、落库和系统任务是否一致。

检查间隔保存数值和单位，整天按本地日历计算，其他间隔按实际时长计算。有效期同时保存天数和到期时刻。旧数据沿用小时单位，按剩余天数回填。修复和项目轮次分别按授权预留，金额按百万分之一美元精确读写。用量告警和修复限额不得串用。

- JVM `MaintenancePolicyTest.customHoursAndRepairLimitsAreNotRestrictedToPresets` `MaintenancePolicyTest.customRepairAndProjectRoundsKeepTheirExactLimits` `MaintenancePolicyTest.minuteIntervalsRestoreAndBoundRetriesWithoutMovingTheSchedule` `MaintenancePolicyTest.oldHoursAndExpiryAndCustomWeeksRemainValidAcrossDst` `MaintenancePolicyTest.badDurationsCannotBecomeGrantsAndDollarValuesRoundTripExactly`
- 设备 `MaintenanceEditorTest.customValuesSurvivePreviewAndOnlyValidNumbersCanRun` `MaintenanceEditorTest.usagePlanReopensWithItsUnitExpiryAndExactThreshold` `MaintenanceEditorTest.projectBudgetReopensAndDistinguishesZeroFromNoLimit` `MaintenanceEditorTest.largeTextKeepsRepairInputsAndActionsReachable` `MaintenanceStoreTest.customPlanReopensAndSchedulesTheExactMinuteAndRoundLimit`

## 真机验收首帧与测试结果

2026-12-13 在系统调度回调之后复现。虚拟显示调用 `setContent` 后首帧尚未挂载，查找「维护报告」直接抛出 `No compose hierarchies found`。另一次控制连接提前断开，测试结果已写入，但运行器在断开 UiAutomation 时出错。

等待按钮期间允许界面暂未挂载，仍须在原时限内找到并点击目标，失败也要撤销测试计划。长任务应保持设备端的测试进程直至正常结束，核对断言、最终状态和退出日志。仅凭 Shell 退出码或前次报告不能判定通过。

- 设备 `SuperAgentDeliveryTest.verifiedIntegrationAndStaleConfirmation`

## Codex 目标丢失状态和暂停后续跑

2026-12-13 在独立验收包复现。`/goal` 带目标时被当作普通消息发送，超过预算后聊天页仍只显示目标文字。旧测试只检查了目标名称。Codex 0.177.3 接本地模拟服务时，单独中断当前轮后目标仍为活跃状态。进程重启后目标仍显示活跃，线程却尚未加载。恢复线程会立即开始下一轮，旧路径没有应用自定义计划指令。

命令和聊天菜单共用目标面板，启动前确认预算，同步模型和计划设置，保留线程权限。以服务端返回状态和用量为准，重新进入会话只读取目标，迟到的读取结果不能覆盖新通知。中断任务先暂停目标再停止当前轮。继续使用目标协议，不额外发送聊天消息。清除前确认，失败保留现场。

- JVM `CodexGoalTest.parsesNativeStatesAndKeepsUsage` `CodexGoalTest.pausedAndClearedGoalsRejectLateReadsAndOlderEvents` `CodexGoalTest.statusOnlyRequestsPreserveObjectiveAndBudget` `CodexGoalTest.slashMatchesOnlyAnExactCodexCommandAndPreservesLines`
- 设备 `CodexGoalTest.budgetLimitIsVisibleOnComposer` `CodexGoalTest.slashDraftDoesNotSendChatMessage` `CodexGoalTest.nativeStartPauseAndResumeNeverSendSyntheticTurns` `CodexGoalTest.reloadFailureAndLateReadPreserveNewerGoal` `CodexGoalTest.interruptPausesSchedulingBeforeStoppingCurrentTurn` `CodexGoalTest.clearRequiresConfirmationAndKeepsStateOnFailure` `CodexGoalTest.rejectedSettingsKeepDraftAndDoNotStart` `CodexGoalTest.coldGoalWaitsForSettingsBeforeResuming` `CodexGoalTest.plusMenuOpensGoalWithoutConsumingUnrelatedDraft`

2026-12-13 复核 Codex 0.177.3。旧版把控制命令当作目标，网关还会把 Codex 已转换的推理强度改回 `persistent`。只在完整参数匹配时执行 `pause`、`resume`、`edit` 和 `clear`。清除回包为否时保留目标。持续推理由模型能力决定，启动和恢复使用线程设置。活跃目标的当前轮和后续轮分别更新。网关保留 Codex 解析后的请求值。

- JVM `CodexGoalTest.onlyExactControlArgumentsAreReserved` `CodexGoalTest.persistentIsNamedAndNeverOfferedAsGenericEffort` `DelegationConfigurationTest.persistentIsPreservedForCodexOnlyBeforeModelValidation`
- 设备 `CodexGoalTest.slashPauseResumeAndEditKeepTheExistingObjective` `CodexGoalTest.slashClearWaitsForConfirmationAndRejectsFalse` `CodexGoalTest.persistentSurvivesResumeAndAppliesToNativeGoalSettings` `CodexGoalTest.unsupportedModelDoesNotOfferPersistentOrResumeExhaustedGoal` `CodexGoalTest.customRouteAndOrdinaryChatUsePersistentWithoutAGoal`
Codex 0.177.3 默认关闭 `step_model_switching`，会拒绝当前轮更新。启动参数开启该功能，保留用户配置的显式关闭。已开始的推理步骤不会被重发。普通聊天和原生目标都要验证切换，退出持续推理时向新模型传递其声明的默认档位。

- Node `tools/test-provider-parameters.mjs` `tools/test-agent-control.mjs`

## 异步回答重复显示

2026-12-13 用已答问题、旧轮回复、回传消息和新轮回复复现。旧时间线同时绘制问答卡和回传气泡。直接删除消息会把两轮合并，丢失第一轮的独立回复和用时。

保留原消息和轮次，只隐藏与问答卡完整匹配的回传气泡。带回答标识的消息可以跨轮匹配，卡片晚于消息恢复时也要核对。旧记录只匹配紧邻的下一条消息。附件、执行计划、提交结果未知和后续手写消息保持可见。题干按行内 Markdown 渲染，提交原文保持不变。

- JVM `AsyncUserQuestionsTest.answerEchoHidesOnlyItsBubbleAndKeepsBothFinalsAcrossCacheUpdates`
- 设备 `AsyncQuestionAcceptanceTest.inlineCodeRendersWithoutChangingTheSubmittedText` `AsyncQuestionAcceptanceTest.idleMultipleQuestionsSendOneTurnWithCustomAnswer` `AsyncQuestionAcceptanceTest.runningQuestionIsInteractiveRetryableAndRestored` `AsyncQuestionAcceptanceTest.restoredBatchExpandsWithoutExposingSecretAnswers`

## Codex 检查更新遇到 GitHub 限流

2026-12-13 用已安装 0.177.3 的隔离环境复现。GitHub 匿名 API 配额耗尽时返回 403，管理页直接显示 curl 错误。旧测试模拟了更新器的返回值，未经过版本查询和归档校验。

查询接口不可用时读取 OpenAI 的 GitHub 正式发布页。主程序和代码模式组件必须匹配同一版本与架构，分别核对下载地址和同一行的 SHA-256。信息缺失、冲突或重复时停止更新，保留已安装版本。测试覆盖并发检查、403、429、清单异常和服务恢复。另在 ARM64 隔离目录下载并安装 0.177.4，重开更新器复查版本。

- Node `tools/test-cli-watch.mjs`

## Mobile Use 急停按钮遮挡操作目标

2026-12-13 按两种旧窗口的布局参数复算。360 × 800 dp 可用区域内，右上角的点击位置 x 336、y 56 落在按钮内。旧窗口跟随动作文案变宽，无障碍与普通悬浮窗各自实现，均未检查手势坐标。

两种窗口共用固定尺寸和贴边位置。注入主屏手势前检查实际窗口是否已让开，双指分别检查。手动拖动才保存位置，系统取消触摸不能触发急停。副屏通过审批后恢复操作指示，不使用副屏坐标移动主屏按钮。

- JVM `MobileUseAndParityTest.stopButtonClearsToolbarAndRespectsSafeEdgesAfterRotation` `MobileUseAndParityTest.stopButtonAvoidsTapsDragsAndBothFingersWithoutLosingUserDock`
- 设备 `MobileUseImeTest.floatingStopAvoidsGesturesAndKeepsEditorFocus`

## Mobile Use 副屏反复拉起主屏输入法

2026-12-13 在 Android 16 真机复现。独立焦点未隔离输入法，系统对副屏返回策略 1，会把键盘请求转到主屏。旧测试在两个屏幕上都禁止自动弹出键盘。无障碍写入未聚焦输入框时还会多点一次。Root 单次命令退出时会回收同组的副屏服务，导致连接超时。

副屏服务先验证独立焦点，设置并回读仅限副屏的隐藏策略，成功后才返回屏幕编号。失败立即释放副屏。Root 副屏服务单独建组，连接关闭时退出。无障碍直接写入，明确提交时才按需聚焦。测试保留输入框默认的键盘行为，核对主屏输入法窗口、重复输入、提交、密码框保护和副屏重建。

同日运行服务商切换验收时复发。系统记录显示验收副屏连续请求三次键盘。旧测试只覆盖 Mobile Use 服务，独立验收包自行创建的副屏仍使用策略 1。普通验收和系统选择器副屏都要在启动页面前检查系统授予的标志，复用副屏服务设置并回读策略 2。验证失败立即释放，禁止修改主屏策略。测试在创建、输入和释放期间持续检查主屏键盘窗口。

- 设备 `MobileUseImeTest.acceptanceDisplaysIsolateEditorsFromTheMainScreen` `ProviderSwitchTest.activeTurnBlocksSwitchUntilIdleThenManualModelIsApplied`
- 设备 `MobileUseImeTest.isolatedDisplayNeverRoutesEditorRequestsToMainScreen` `MobileUseImeTest.accessibilityWritesWithoutSyntheticClicksOrFocusChanges`

## 主屏输入时副屏操作或验收收起键盘

2026-12-15 用户反馈主屏已展开的键盘在副屏操作或验收中被收起。旧用例只验证键盘原本关闭的情况。单测复现了两个漏判。输入法服务已报告隐藏时，窗口仍可能可见。无障碍点击和仅写入也可能触发编辑器切换。另有验收用例直接请求隐藏输入法。

副屏检查主屏窗口和输入法服务，结合无障碍可见信号。状态不明时不执行，等待后连续确认收起才继续。每次注入重新核对目标窗口。验收在打开主屏和副屏窗口前使用相同检查。独立副屏只观察键盘状态。新增主屏验收在自己的编辑框内验证键盘、焦点和草稿，关闭该键盘后再打开副屏。

- JVM `MobileUseAndParityTest.mainImeStillVisibleDuringInputMethodTransitions` `MobileUseAndParityTest.secondaryActionsCanOpenEditorsEvenWithoutInjectingTouch` `MobileUseAndParityTest.imeVisibilityIsScopedToTheMainWindowAndCannotBeInferredFromFailures`
- JVM `MobileUseAndParityTest.waitingForImeRejectsFlickerTimeoutAndCancellation` `MobileUseAndParityTest.resumedInputChecksFocusFromTheSameDisplaySnapshot` `MobileUseAndParityTest.secondaryDisplayYieldsWhileMainDisplayImeIsVisibleAndAllowsNonDisruptiveOps`
- 设备 `ChatAcceptanceTest.secondaryLaunchWaitsWithoutDismissingTheActiveKeyboard` `AsyncQuestionAcceptanceTest.idleMultipleQuestionsSendOneTurnWithCustomAnswer` `MobileUseImeTest.acceptanceDisplaysIsolateEditorsFromTheMainScreen`

## 空闲 Bot 响应无关任务释放

只有未来定时规则的 Bot 曾在每个外部任务结束时重扫历史并重建闹钟。仅在执行名额或写入目录被占用时等待下一次释放，在申请前记录版本，避免漏掉刚刚释放的名额。定时规则仍独立唤醒。

- JVM `BotCoordinatorTest.unrelatedReleasesLeaveFutureRoutineAsleep` `BotCoordinatorTest.sharedAdmissionWaitsForOtherWorkersAndReleasesOnStop` `BotCoordinatorTest.schedulesCoalesceMissedIntervalsAndPauseIndependentlyOfActiveTurns`

## 电脑操控主机列表提前加载其他页

主机列表曾重复获取安全策略并查询审计、构建状态，首次切到构建页又发出两次查询。主机列表保留急停、安全策略和 USB 发现。审计和构建页仅在选中时自动读取，主动操作后的更新单独保留。

- 设备 `IdleToolsTest.hostListDefersAuditAndBuildUntilSelected`

## 空闲集群看板反复查询详情和历史

看板曾在空闲和退到后台后每 2.5 秒查询，摘要读取失败时还会清空状态。前台首次打开、恢复连接和手动刷新仍读取一次。运行中会话和有活动或等待成员的集群继续更新，退到后台暂停摘要、详情和回放。临时失败保留上次快照。

- 设备 `IdleToolsTest.idleBoardStopsUntilRefreshAndActiveBoardPausesInBackground` `IdleToolsTest.runningSessionFindsANewSwarmAndReconnectsWithoutPollingOffline` `IdleToolsTest.swarmHeaderWaitsForResumeAndRetainsSnapshotOnReadFailure`

## 调试工具箱的空入口和隐藏读取

机内 Linux 没有服务列表，悬浮工具也没有可刷新的内容。进程页按目标能力生成选项和切换顺序。选日志源时回调和页面曾各发一次请求，慢响应下可稳定复现。将刷新和自动读取绑定到同一目标、页面和前台生命周期，只有运行检查与性能页持续采样。

- 设备 `IdleToolsTest.vmDropsServiceTabWhenSwitchingFromAndroid` `IdleToolsTest.floatingToolsHaveNoEmptyRefreshAction` `IdleToolsTest.hiddenPanelsDoNotReadVmUntilShown` `IdleToolsTest.logSourceSwitchReadsOnceAndOnlyVisibleMetricsPoll`

## 默认 Agent 版本与下载校验

手机升级后，运行时仍按旧版下载，界面也会继续显示旧版说明。同步三个 CLI、Codex 辅助程序和 Claude SDK 的版本及校验信息，版本说明从清单读取。

- JVM `AgentProtocolAdaptationTest.bundledVersionsReflectLatestSyncedManifest`
- Node `tools/test-agent-protocol-adaptations.mjs`

## Codex 紧凑功能列表

Codex 0.180 的紧凑响应把四元组和完整记录放在 states 数组，data 可以为空。客户端同时处理两种记录并屏蔽上游删除的设置，旧协议仍读取 data。

- JVM `AgentProtocolAdaptationTest.codexCompactFeatureRowsKeepLabelsAndRejectRemovedFlags`

## Codex 回复目录、调用进度和任务来源

旧回复的相对链接曾跟随当前目录，导致同名文件误开。消息完成和快照恢复都要保留原始本地目录，远端和不明确的来源不解析成本机路径。MCP 进度仅属于当前轮的对应调用，委派与自动化消息保留工具结果和来源，不新增用户消息。

- JVM `AgentProtocolAdaptationTest.codexFileLinksNeverGuessAnOriginForRemoteOrAmbiguousPaths`
- 设备 `AgentUpgradeTest.fileLinksKeepTheirOriginalDirectoryAfterCompletionAndSnapshot` `AgentUpgradeTest.mcpProgressFollowsOneCallAndIgnoresLateEvents` `AgentUpgradeTest.deliveriesStayDistinctFromUserMessagesAndToolResults`

## Antigravity 插件启用前审查

插件列表曾丢弃钩子信息，启用时直接执行切换。仅在用户启用时读取已安装插件的命令，配置变动后重新审查。无法核验路径或完整读取时交给原生 /plugin。请求审查和自动审批使用独立文案，保留已保存的权限值。

- JVM `AgentProtocolAdaptationTest.antigravityReviewAndAutoHaveDifferentLabels`
- Node `tools/test-agent-protocol-adaptations.mjs`

## 脚本写入只返回命令回执

Python 与 Shell 不一定上报原生编辑事件。Codex 的命令有时只出现在轮末列表，普通目录没有 Git 基线，连续等长改写还可能保留相同的时间戳。仅在本地、单一会话可归属的目录比较受限文本快照，成功的命令按步骤展示，结束时按原始基线统计净增删。原生编辑和脚本写到同一文件时统一路径，避免重复计数。

- Node `tools/test-turn-file-revert.mjs`
- JVM `ToolDetailsTest.finalOnlyPythonCommandKeepsItsWorkspaceAndDoesNotBorrowOtherTurns` `ToolDetailsTest.scriptAndNativeDiffUseOneCanonicalFileForTotals`
- 设备 `ChatTopEdgeTest.codexPythonLiveStatsAndNetSummary` `ChatTopEdgeTest.claudePythonLiveStatsAndNetSummary` `ChatTopEdgeTest.codexFinalOnlyCommandShowsNetSummary`

## 重名电脑、端口复用和连接归属

同名主机并发新增曾丢失记录，USB 端口换机也可能覆盖凭据。电脑首次生成持久配对编号，手机新增记录独立分配 UUID。编辑精确匹配原 ID，USB 自动复用检查令牌和身份冲突，SSH 重部署核对部署配置。新建表单忽略远端给出的主机名式 ID。旧表单请求返回前若用户已改端口或凭据，丢弃结果。

- Node `tools/test-pc-usb-autodetect.mjs` `tools/test-audit-batch3-m6-pc.mjs`
- JVM `ComputerUseModelTest.usbDiscoveryDoesNotReuseRemoteIdAsLocalRecord`

## 电脑遥控只操作当前连接的画面

全局取帧锁让切换目标时的首帧丢失，解码失败还可能留下可点按的旧图。按前台连接串行拉取，切换和失败时清图。点按与拖拽使用同一帧的几何和观测版本，核对主机配置后再发出。HTTP 成功中的业务拒绝要提示并记录失败，禁止重放。专用后台桌面不支持观察时禁止改取前台。

- JVM `ComputerUseModelTest.multiScreenMouseUsesPhysicalBoundsAndObservation` `ComputerUseModelTest.desktopInputRejectsBusinessErrorsAndWrongTargets`
- 设备 `IdleToolsTest.remotePreviewRejectsLateFramesAndPausesOutsideForeground`
- Node `tools/test-pc-usb-autodetect.mjs`

## 手机副屏编号可复用

系统释放后可再次分配相同的显示编号。预览、手势与关闭操作绑定会话 UUID，持续取帧前后复核驱动、应用和策略，无法确认前台时清图。触控需主动开启，离开前台停止预览。保留原截图协议，静止画面不重复编码。

- JVM `MobileUseAndParityTest.previewRejectsReusedDisplayIdsMainScreenAndUnavailableDrivers` `MobileUseAndParityTest.previewRequiresKnownUnblockedForegroundWithoutConfirmation` `MobileUseAndParityTest.previewChecksBothSidesOfCaptureAndClearsRejectedBytes`
- JVM `MobileUseAndParityTest.previewSessionIsReportedAndConnectCannotReplaceAnExistingDisplayOrSwitchToMain` `MobileUseAndParityTest.previewFrameProtocolSkipsUnchangedImagesAndRejectsMalformedLengths` `MobileUseAndParityTest.previewStopsOnPauseDuringCaptureOrDecodeAndClearsPixels` `MobileUseAndParityTest.previewGesturesBindBothCoordinatesAndSessionToTheDisplayedPixels`
- 设备 `MobileDisplayPreviewTest.isolatedPreviewRefreshesAndReopensWithDistinctSessionIds` `IdleToolsTest.mobilePreviewInputIsOptInAndMapsOnlyVisibleImage`

## Codex 列表刷新后，子线程末尾的通知重建空会话

2026-12-26 在独立包重放三组子线程状态、轮次和增量，旧版出现三条标题为「新会话」、目录为空的记录。Codex 默认列表只包含交互线程，子线程可能从未列出或已被刷新移除。只有 ID 的通知进入通用更新函数时会补建无父级的摘要，先前依赖父级的首页过滤无法识别它们。

按实例在 Codex 通知入口检查线程是否已建立，单独处理审批、关闭、归档、删除和显式等待。流式缓冲提交和审批回执不能复活缺失的线程。从父线程的成功派生和子代理启动事件补全归属，处理两种到达顺序，保留用户分支、普通空会话和待审批入口。禁止用标题、目录或数量批量清理记录。

- JVM `ConversationListFilterTest.onlyNativeSpawnAndStartIdentifyDirectCodexChildren`
- 设备 `SessionStartupTest.codexSparseWorkerEventsNeverCreateStandaloneSessions` `SessionStartupTest.codexSpawnOwnershipOutlivesRefreshAndApproval` `SessionStartupTest.codexWorkerTailAfterListRefreshKeepsOnlyTheRoot`

## 手动输入电脑配对令牌误保存整段 JSON

2026-12-26 在独立验收包的局域网表单中粘贴中继配对 JSON，保存回调收到整段原文作为令牌。另一个粘贴入口只接受 JSON，解析器还会把非文本 token 转成字符串。

手填框只提取令牌，保留选定电脑、权限和连接配置。单独导入时才解析完整配置，只有令牌时进入可编辑的新建表单。默认令牌是 64 位十六进制文本，区分大小写，32 位可能是配对 ID，保留自定义值。解析失败不回显原文，手动输入后迟到的 USB 回包不可改写输入。编辑时清空新输入不下发 token。

- JVM `ComputerUseModelTest.pairingJsonRejectsNonTextSecretsAndNeverEchoesBadInput` `ComputerUseModelTest.pcTokenFieldOnlyReadsTokenWhileImportKeepsFullHost`
- 设备 `DesktopConnectTest.manualPcTokenExtractsOnlySecretAndKeepsDestination` `DesktopConnectTest.editingPcTokenRecoversFromBadPasteAndKeepsSavedSecretWhenCleared` `DesktopConnectTest.pcPasteSheetSupportsBothTokenAndJsonAfterBadInput` `DesktopConnectTest.pcPairingKeepsOriginalSshDetailsAfterRejectedSave`

## 电脑扫码配对不再传递长期凭据

2026-12-26 在原生代理中比较配对页的二维码与手动 JSON 生成的图像，旧版两者相同。拍到屏幕就能取得长期令牌，中继配置还可能包含中继密钥。手机「电脑操控」也没有直接扫码入口。

新版原生代理只展示两分钟内一次有效的票据，换码、急停、轮换令牌时作废。手机核对目标后只向固定私有 IPv4 和证书指纹对应的 HTTPS 端点，或本机 USB 回环发起兑换。服务端原子核销。运行时验证签名响应、配对 ID 和急停状态后才保存，拒绝模型工具配对和二维码携带的额外权限。默认回环监听保持不变，临时 Wi-Fi 通道只从已授权的本机控制台开启。

- JVM `ComputerUseModelTest.pcQrAllowsOnlyLocalTargetsAndNeverImportsPermissions`
- 设备 `DesktopConnectTest.computerQrDecodesAndRequiresOneConfirmation` `DesktopConnectTest.computerQrFailureRequiresRescanAndNeverReplays`
- Node `tools/test-pc-usb-autodetect.mjs`
- Go 在 `pc-agent-native` 运行 `go test ./...`，覆盖 `TestPairingQRNeverEmbedsPermanentCredentials`、`TestQrPairBoundSingleUse` 和 `TestQrPairUSBRequiresLocalClient`。
