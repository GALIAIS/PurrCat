// PurrCat 插件与宿主自进化运维 MCP 服务器 v2.0（零第三方依赖；基于统一 galiais-ctl-client.mjs）。
// 支持作为轻量兼容 stdio MCP 运行，亦导出 createPluginControlMcpHandler() 供 Claude SDK 进程内零子进程挂载。
import path from "node:path";
import {fileURLToPath} from "node:url";
import {legacyName} from "./agent-migration.mjs";
import {callHostControl} from "./galiais-ctl-client.mjs";

export const PLUGIN_MCP_TOOLS = [
  {
    name: "galiais_plugin_list",
    description: "列出核心、内置、本地和社区插件，返回运行代际、状态、授权、命令、面板、输入栏槽位、覆盖标记和快照数。",
    inputSchema: {type: "object", properties: {}, additionalProperties: false},
  },
  {
    name: "galiais_plugin_read",
    description: "读取指定本地/社区/覆写插件的 galiais-plugin.json 清单与全部源码文件；核心内核插件禁止覆写。",
    inputSchema: {
      type: "object",
      properties: {pluginId: {type: "string", description: "目标插件 ID，例如 local.hello.kit"}},
      required: ["pluginId"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_scaffold",
    description: "创建本地插件模板并立即激活。",
    inputSchema: {
      type: "object",
      properties: {
        id: {type: "string", description: "插件 ID 由小写字母、数字、点、短横线和下划线组成，例如 local.git.summary"},
        name: {type: "string", description: "插件展示名称"},
        description: {type: "string", description: "插件功能简介"},
        template: {type: "string", enum: ["basic", "sdui", "hook", "translator", "flow", "bot"]},
        executionTier: {type: "string", enum: ["trusted-in-process", "worker-isolated", "process-isolated"]},
      },
      required: ["id", "name"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_validate",
    description: "只读预检插件清单和源码。校验核心插件保护、Manifest、路径和静态安全规则，并用 node --check 检查语法。",
    inputSchema: {
      type: "object",
      properties: {
        pluginId: {type: "string", description: "目标插件 ID"},
        manifest: {type: "object", description: "完整 galiais-plugin.json 对象"},
        files: {type: "object", description: "相对路径到文本源码的映射，如 {\"index.mjs\": \"export async function activate(ctx){...}\"}"},
      },
      required: ["pluginId", "manifest", "files"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_apply",
    description: "预检插件语法和安全规则，保存旧版快照后原子写入并重载插件。激活失败时自动回滚并返回错误堆栈。",
    inputSchema: {
      type: "object",
      properties: {
        pluginId: {type: "string", description: "目标插件 ID，允许更新本地、社区和非 core 内置插件"},
        manifest: {type: "object", description: "完整 galiais-plugin.json 对象"},
        files: {type: "object", description: "相对路径到源码文本的映射，须包含 entrypoint 指定的入口文件"},
        expectedGenerationId: {type: "string", description: "读取源码时返回的 generationId，版本变化时拒绝覆盖"},
        note: {type: "string", description: "写入快照元数据的变更说明"},
        dryRun: {type: "boolean", description: "为 true 时仅执行预检不落盘"},
      },
      required: ["pluginId", "manifest", "files"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_reload",
    description: "传入 pluginId 重载指定插件，省略时重载全部插件，无需重启应用。",
    inputSchema: {
      type: "object",
      properties: {pluginId: {type: "string", description: "可选；指定时仅增量重载该插件"}},
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_test",
    description: "测试已激活插件的 command 命令、panel 面板或 rpc 接口，返回耗时、输出和最近日志。",
    inputSchema: {
      type: "object",
      properties: {
        pluginId: {type: "string", description: "目标插件 ID"},
        kind: {type: "string", enum: ["command", "panel", "rpc"], description: "测试目标类型"},
        target: {type: "string", description: "命令名、面板 ID 或 RPC 方法名"},
        args: {type: "string", description: "command 模式的文本参数"},
        params: {type: "object", description: "rpc 模式的参数对象"},
        cwd: {type: "string", description: "可选工作区目录"},
      },
      required: ["pluginId", "kind"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_metrics",
    description: "查看插件激活时间、调用耗时、错误、服务端点和可调试的 RPC 方法。",
    inputSchema: {
      type: "object",
      properties: {pluginId: {type: "string", description: "目标插件 ID"}},
      required: ["pluginId"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_logs",
    description: "获取指定插件最近运行日志、当前状态、激活错误与授权能力明细。",
    inputSchema: {
      type: "object",
      properties: {pluginId: {type: "string", description: "目标插件 ID"}},
      required: ["pluginId"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_snapshots",
    description: "按时间从新到旧列出指定插件的源码快照，供回滚时选择。",
    inputSchema: {
      type: "object",
      properties: {pluginId: {type: "string", description: "目标插件 ID"}},
      required: ["pluginId"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_rollback",
    description: "回滚到指定快照，默认使用最近一次快照。已覆盖的内置插件可恢复到 APK 原版。",
    inputSchema: {
      type: "object",
      properties: {
        pluginId: {type: "string", description: "目标插件 ID"},
        snapshotId: {type: "string", description: "指定历史快照 ID，留空恢复最新快照"},
        expectedGenerationId: {type: "string", description: "插件运行代次"},
        restoreBuiltin: {type: "boolean", description: "为 true 时移除内置插件的磁盘覆写并恢复原版"},
      },
      required: ["pluginId"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_install_deps",
    description: "为本地插件安装 npm 依赖。插件须声明 deps.npm。使用已配置的镜像和代理，强制启用 --ignore-scripts 禁止安装脚本。",
    inputSchema: {
      type: "object",
      properties: {
        pluginId: {type: "string", description: "目标插件 ID"},
        packages: {type: "array", items: {type: "string"}, description: "待安装的 npm 包列表，如 [\"zod@3\", \"marked\"]"},
        dryRun: {type: "boolean", description: "为 true 时仅校验包名与权限，不执行安装"},
      },
      required: ["pluginId", "packages"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_test_sdui",
    description: "渲染并校验通过 ctx.ui.registerSurface 注册的 Compose SDUI 页面，返回节点数、AST 校验结果和完整结构。",
    inputSchema: {
      type: "object",
      properties: {
        pluginId: {type: "string", description: "目标插件 ID"},
        surfaceId: {type: "string", description: "可选；目标 SDUI 页面 ID，留空则自动测试首个页面"},
        cwd: {type: "string", description: "可选工作区目录"},
        params: {type: "object", description: "可选页面渲染参数"},
      },
      required: ["pluginId"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_studio_override",
    description: "管理 ~/.galiais/studio-overrides/ 中允许替换的离线渲染器。支持列出、读取、语法校验、备份后替换、回滚和恢复 APK 原版。安全模式下禁用替换。",
    inputSchema: {
      type: "object",
      properties: {
        action: {type: "string", enum: ["list", "read", "apply", "rollback", "reset"], description: "操作类型"},
        fileName: {type: "string", enum: ["artifact-viewer.html", "artifact-renderer.js", "artifact-latex.js", "artifact-mermaid.js"], description: "目标渲染器文件名"},
        content: {type: "string", description: "action=apply 时的完整文件内容"},
        snapshotId: {type: "string", description: "action=rollback 时可选指定历史快照 ID"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_plugin_test_driver",
    description: "使用 kind=driver 测试 Agent 驱动，使用 kind=translator 测试协议转换器。返回流式输出或转换后的协议数据。",
    inputSchema: {
      type: "object",
      properties: {
        kind: {type: "string", enum: ["driver", "translator"], description: "测试目标类型"},
        id: {type: "string", description: "驱动 ID 或协议转换器 ID"},
        prompt: {type: "string", description: "kind=driver 时的测试提示词"},
        request: {type: "object", description: "kind=translator 时的模拟入站请求对象"},
        response: {type: "object", description: "kind=translator 时可选的模拟上游响应对象"},
        cwd: {type: "string", description: "可选工作区目录"},
      },
      required: ["kind", "id"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_self_build",
    description: "在「设置 → 本机构建 APK」中启用并授权后，可构建 ARM64 APK。status 检查工具链和心跳，build 仅编译，apply 安装指定 APK。build_and_apply 运行单测、编译并校验签名，按设置在回复结束后自动安装、弹窗确认或保留 APK 供手动安装。",
    inputSchema: {
      type: "object",
      properties: {
        action: {type: "string", enum: ["status", "build", "build_and_apply", "apply"], description: "操作类型，build_and_apply 按配置构建并安装"},
        repoDir: {type: "string", description: "可选；覆盖配置中的 PurrCat 源码仓库目录"},
        variant: {type: "string", enum: ["debug", "release"], description: "覆盖构建变体，可选 debug 或 release"},
        apkPath: {type: "string", description: "action=apply 时的候选 APK 路径"},
        confirmInstall: {type: "boolean", description: "非 auto 模式下，action=apply 需传 true。build_and_apply 遵循已设置的安装确认策略"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_file_read",
    description: "按行分页读取文件。识别 UTF-8、BOM、GB18030、GBK、UTF-16 和 CRLF、LF 换行。检查文件前 8 KB，拒绝二进制、ELF 和 SQLite 文件。大文件按需流式读取，返回的 sha256 可用于 galiais_file_edit 并发校验。",
    inputSchema: {
      type: "object",
      properties: {
        path: {type: "string", description: "用户目录内的绝对路径或相对 cwd 的路径"},
        cwd: {type: "string", description: "可选工作目录，解析相对路径时使用"},
        startLine: {type: "integer", description: "起始行号从 1 开始，默认 1"},
        endLine: {type: "integer", description: "结束行号从 1 开始，包含该行"},
        limit: {type: "integer", description: "最多返回的行数，默认上限为 4000 行或 256 KB"},
        encoding: {type: "string", description: "强制使用 utf-8、utf-8-bom、gb18030、utf-16le 或 utf-16be 编码"},
      },
      required: ["path"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_file_edit",
    description: "用 edits[] 或 oldText 和 newText 原子替换文本，也可用 startLine 到 endLine 流式编辑大文件。expectedSha256 用于防止覆盖并发修改。保留原编码、BOM、换行、POSIX 权限和符号链接。写入前保存检查点，返回 Myers 差异。",
    inputSchema: {
      type: "object",
      properties: {
        path: {type: "string", description: "目标文件路径"},
        cwd: {type: "string", description: "可选工作目录"},
        oldText: {type: "string", description: "单段替换时的原精确文本片段"},
        newText: {type: "string", description: "单段替换或行区间替换的新文本"},
        replaceAll: {type: "boolean", description: "是否替换全部匹配项，默认 false，要求唯一匹配"},
        edits: {
          type: "array",
          description: "原子多段替换列表，任一匹配失败整体不落盘",
          items: {
            type: "object",
            properties: {
              oldText: {type: "string"},
              newText: {type: "string"},
              replaceAll: {type: "boolean"},
            },
            required: ["oldText", "newText"],
            additionalProperties: false,
          },
        },
        startLine: {type: "integer", description: "起始行号从 1 开始，与 endLine 和 newText 配合进行流式替换"},
        endLine: {type: "integer", description: "结束行号从 1 开始，包含该行"},
        expectedSha256: {type: "string", description: "galiais_file_read 返回的 sha256，校验不一致时中止写入"},
        sessionId: {type: "string", description: "可选会话 ID，用于归档写前检查点"},
      },
      required: ["path"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_file_create",
    description: "默认用 O_EXCL 独占创建文件，保留已有文件并自动创建父目录。.sh 或含 Shebang 的脚本默认权限为 0755。可指定编码和换行，写入前保留检查点以便撤回。",
    inputSchema: {
      type: "object",
      properties: {
        path: {type: "string", description: "新文件路径，支持多级相对路径，例如 src/utils/cache.kt"},
        cwd: {type: "string", description: "可选工作目录"},
        content: {type: "string", description: "初始文本，默认为空"},
        conflictPolicy: {type: "string", enum: ["fail_if_exists", "auto_rename", "overwrite_with_backup"], description: "重名策略，默认 fail_if_exists，禁止覆盖"},
        encoding: {type: "string", description: "指定编码，可选 utf-8、utf-8-bom、gb18030 或 utf-16le"},
        lineEnding: {type: "string", enum: ["LF", "CRLF"], description: "换行符默认为 LF"},
        mode: {type: "string", description: "八进制权限，如 644 或 755。脚本默认 755"},
        sessionId: {type: "string", description: "可选会话 ID"},
      },
      required: ["path"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_file_search",
    description: "PurrCat 超大文件零 OOM 流式单文件检索：支持子串或正则、自动识别 GBK/UTF-16 与二进制拦截，返回命中行号与预览片段。",
    inputSchema: {
      type: "object",
      properties: {
        path: {type: "string", description: "目标文件路径"},
        cwd: {type: "string", description: "可选工作目录"},
        query: {type: "string", description: "检索关键词或正则表达式"},
        useRegex: {type: "boolean", description: "是否按正则匹配，默认 false"},
        caseSensitive: {type: "boolean", description: "是否区分大小写，默认 false"},
        maxHits: {type: "integer", description: "最大命中数，默认 80，上限 200"},
      },
      required: ["path", "query"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_file_revert",
    description: "将文件恢复到最近一次修改前的状态。回滚前备份当前内容，新建文件会被删除。",
    inputSchema: {
      type: "object",
      properties: {
        path: {type: "string", description: "目标文件路径"},
        cwd: {type: "string", description: "可选工作目录"},
        checkpointId: {type: "string", description: "可选指定检查点 ID，留空默认回滚最近一次修改"},
        sessionId: {type: "string", description: "可选会话 ID"},
      },
      required: ["path"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_status",
    description: "查询手机驱动、常驻 Binder 极速引擎、通知监听、屏幕与急停状态以及 capabilities 能力矩阵。hostShell 显示 Android 命令权限、UID、审批要求和不可用原因。linuxRuntime 只描述 Linux 控制服务。",
    inputSchema: {type: "object", properties: {}, additionalProperties: false},
  },
  {
    name: "galiais_mobile_observe",
    description: "一站式感知当前手机界面状态：单次原子返回前台包名、锁屏/亮屏状态、屏幕尺寸、增量 UI 节点树（含 hintText/stateDescription）、可选标注截屏与活跃通知数，大幅减少多轮查询开销。",
    inputSchema: {
      type: "object",
      properties: {
        displayId: {type: "integer", description: "副屏操作须传入 app.launch 返回的 displayId"},
        includeUiTree: {type: "boolean", description: "是否返回 UI 节点树，默认 true"},
        includeScreenshot: {type: "boolean", description: "是否同时附带截屏，默认 false"},
        annotate: {type: "boolean", description: "附带截屏时是否叠加 #0/#1 编号标注"},
        includeImage: {type: "boolean", description: "附带截屏时是否在 MCP 中内嵌图片，默认 true"},
        diff: {type: "boolean", description: "UI 树是否启用紧凑增量 diff，默认 true"},
        forceFull: {type: "boolean", description: "强制返回全量 UI 树"},
        maxNodes: {type: "integer", description: "最大 UI 节点数，10–240，默认 120"},
        allWindows: {type: "boolean", description: "是否遍历全部交互窗口"},
        includeOtp: {type: "boolean", description: "已开启通知读取时是否附带近期验证码"},
        maxWidth: {type: "integer", description: "截屏最大宽度，360–1440"},
        quality: {type: "integer", description: "JPEG 质量，40–95"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_batch",
    description: "在手机端按顺序原子连续执行多步操作（最多 15 步，如启动应用 → 等待点击 → 输入文本 → 感知结果），大幅降低往返延迟。每一步均完整遵守安全护栏、能力域开关与高危确认。",
    inputSchema: {
      type: "object",
      properties: {
        steps: {
          type: "array",
          description: "顺序步骤数组，每项含 action（如 app/intent/tap/type/swipe/key/observe）与 params 对象；禁止嵌套 batch",
          items: {
            type: "object",
            properties: {
              action: {type: "string", description: "子步骤动作名，如 app、intent、tap、type、swipe、key、ui_tree、observe、device"},
              params: {type: "object", description: "传给该动作的参数，可选 afterDelayMs 覆盖本步后延迟"},
            },
            required: ["action"],
          },
        },
        delayMs: {type: "integer", description: "步骤间默认等待毫秒数，0–5000，默认 180"},
        stopOnError: {type: "boolean", description: "某一步失败时是否立即中止后续步骤，默认 true"},
        displayId: {type: "integer", description: "可选统一透传给未指定 displayId 的子步骤的副屏 ID"},
      },
      required: ["steps"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_screenshot",
    description: "截取手机屏幕。Root 和 Shizuku 使用 screencap，无障碍截屏需要 Android 11 或更高版本。annotate=true 返回可用于 nodeIndex 的编号。支持 crop 裁剪、Root 亮屏和 recordSec 录屏。默认返回图片并保存到 ~/.galiais/mobile-shots/。",
    inputSchema: {
      type: "object",
      properties: {
        displayId: {type: "integer", description: "副屏操作须传入 app.launch 返回的 displayId"},
        maxWidth: {type: "integer", description: "最大宽度为 360 至 1440 像素，默认按设置取值，初始值为 720"},
        quality: {type: "integer", description: "JPEG 质量为 40 至 95，默认 78"},
        includeImage: {type: "boolean", description: "是否在 MCP 结果中内嵌图片，默认 true"},
        annotate: {type: "boolean", description: "设为 true 可标注 #0、#1 等编号，并返回 marks 索引"},
        crop: {type: "array", items: {type: "integer"}, description: "按原图像素裁剪，格式为 [x, y, width, height]"},
        wakeScreen: {type: "boolean", description: "Root/Shizuku 下先点亮屏幕再截屏"},
        recordSec: {type: "integer", description: "录屏 1 至 30 秒，仅支持 Root 或 Shizuku。MP4 保存到容器"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_ui_tree",
    description: "读取前台或全部交互窗口的界面节点，支持 waitFor 和 waitGone。缓存的节点索引可用于 galiais_mobile_tap 的 nodeIndex 参数。",
    inputSchema: {
      type: "object",
      properties: {
        displayId: {type: "integer", description: "副屏操作须传入 app.launch 返回的 displayId"},
        maxNodes: {type: "integer", description: "可选最大节点数，10–240，默认 140"},
        query: {type: "string", description: "可选过滤关键词，仅返回文本/描述/resourceId 匹配的节点"},
        allWindows: {type: "boolean", description: "设为 true 可遍历全部交互窗口，包括软键盘、弹窗、画中画和分屏。需要无障碍服务"},
        waitFor: {type: "string", description: "等待指定文本或 resourceId 出现在界面中"},
        waitGone: {type: "string", description: "等待指定文本或 resourceId 从界面消失"},
        timeoutMs: {type: "integer", description: "waitFor 和 waitGone 的等待时间为 500 至 30000 毫秒，默认 10000"},
        diff: {type: "boolean", description: "启用紧凑增量 UI 树 diff，减少重复 token，默认 false"},
        forceFull: {type: "boolean", description: "与 diff 配合使用时强制返回全量 UI 树"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_tap",
    description: "单击、双击或长按。使用像素坐标 x 和 y、界面树或截图编号 nodeIndex、text、contentDesc 或 resourceId 定位。useNodeAction 可触发无障碍节点操作。",
    inputSchema: {
      type: "object",
      properties: {
        displayId: {type: "integer", description: "副屏操作须传入 app.launch 返回的 displayId"},
        x: {type: "integer", description: "点击位置的 X 坐标，单位为像素"},
        y: {type: "integer", description: "点击位置的 Y 坐标，单位为像素"},
        nodeIndex: {type: "integer", description: "使用最近一次 ui_tree 或带编号截图返回的节点索引。截屏时设置 annotate=true"},
        text: {type: "string", description: "按控件显示文本、无障碍描述或输入框提示 hint 自动定位点击"},
        hint: {type: "string", description: "按输入框 hintText（占位提示文字）定位点击"},
        contentDesc: {type: "string", description: "按无障碍描述自动定位点击"},
        resourceId: {type: "string", description: "按 View resourceId 自动定位点击"},
        className: {type: "string", description: "按控件类名筛选，如 Button 或 EditText"},
        matchIndex: {type: "integer", description: "多匹配项时的索引，默认 0"},
        waitMs: {type: "integer", description: "未立即找到元素时最长轮询等待毫秒数（0–15000）"},
        scrollIfNotFound: {type: "boolean", description: "未找到元素时是否自动滚动查找并点击，默认 false"},
        scrollDirection: {type: "string", enum: ["up", "down", "left", "right"], description: "自动滚动方向，默认 up"},
        maxScrolls: {type: "integer", description: "scrollIfNotFound 最大滚动次数，1–15，默认 5"},
        longPress: {type: "boolean", description: "是否为长按，默认 false"},
        doubleTap: {type: "boolean", description: "是否为双击，默认 false"},
        useNodeAction: {type: "boolean", description: "使用语义 ACTION_CLICK/ACTION_LONG_CLICK（无障碍或常驻 Binder 均支持）"},
        durationMs: {type: "integer", description: "按住时长以毫秒计。点击默认 80，长按默认 650"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_swipe",
    description: "滑动或翻页。drag=true 可长按拖动，scale 和 pinch 用于双指缩放，scrollUntilText 用于滚动查找文本。",
    inputSchema: {
      type: "object",
      properties: {
        displayId: {type: "integer", description: "副屏操作须传入 app.launch 返回的 displayId"},
        direction: {type: "string", enum: ["up", "down", "left", "right"], description: "手指滑动方向，例如 up 表示向上滑动以浏览下方内容"},
        distanceRatio: {type: "number", description: "滑动距离占屏幕的比例为 0.15 至 0.85，默认 0.48"},
        x1: {type: "integer", description: "起点 X"},
        y1: {type: "integer", description: "起点 Y"},
        x2: {type: "integer", description: "终点 X"},
        y2: {type: "integer", description: "终点 Y"},
        durationMs: {type: "integer", description: "滑动时长默认为 320 毫秒"},
        drag: {type: "boolean", description: "设为 true 可长按并拖动"},
        pinch: {type: "boolean", description: "设为 true 可双指缩放（Root/Shizuku 常驻 Binder 或无障碍服务均支持）"},
        scale: {type: "number", description: "缩放倍率大于 1 时放大，小于 1 时缩小，例如 1.8 或 0.5"},
        cx: {type: "integer", description: "双指缩放中心 X"},
        cy: {type: "integer", description: "双指缩放中心 Y"},
        scrollUntilText: {type: "string", description: "自动按 direction 循环滚动直到出现该文本"},
        maxScrolls: {type: "integer", description: "scrollUntilText 最大滚动次数，默认 8，上限 20"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_type",
    description: "在输入框中输入中文、英文、表情或标点。支持先按坐标/nodeIndex/targetText/hint/resourceId 自动点击聚焦目标输入框，再清空、输入并回车提交。",
    inputSchema: {
      type: "object",
      properties: {
        displayId: {type: "integer", description: "副屏操作须传入 app.launch 返回的 displayId"},
        text: {type: "string", description: "输入文本，支持中文和表情"},
        x: {type: "integer", description: "可选先点击聚焦的输入框 X 坐标"},
        y: {type: "integer", description: "可选先点击聚焦的输入框 Y 坐标"},
        nodeIndex: {type: "integer", description: "可选先聚焦的目标节点编号"},
        targetText: {type: "string", description: "可选按文本定位目标输入框"},
        hint: {type: "string", description: "可选按占位提示 hintText 定位目标输入框"},
        contentDesc: {type: "string", description: "可选按无障碍描述定位目标输入框"},
        resourceId: {type: "string", description: "可选按 resourceId 定位目标输入框"},
        waitMs: {type: "integer", description: "定位目标输入框的最长等待毫秒数"},
        clearFirst: {type: "boolean", description: "输入前是否清空当前输入框内容，默认 false"},
        submit: {type: "boolean", description: "输入完成后是否触发回车/搜索提交，默认 false"},
      },
      required: ["text"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_key",
    description: "发送系统导航、媒体或硬件按键事件，支持 back、home、recents、notifications、quick_settings、enter、delete、volume_up、volume_down、power、wakeup、sleep、media_play_pause、screenshot 等。",
    inputSchema: {
      type: "object",
      properties: {
        displayId: {type: "integer", description: "副屏操作须传入 app.launch 返回的 displayId"},
        key: {type: "string", description: "按键名称或 Android KeyCode 数字"},
      },
      required: ["key"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_app",
    description: "list 列出应用，foreground 查前台，launch 后台直启应用（Root/Shizuku 走 am start 免手动打开，可选 url/wakeScreen），info 查版本和权限，permissions 查已授/未授权限，default_apps 查默认浏览器/短信/拨号，running 查近期任务，open_settings 打开详情，extract_apk 提取 APK。高危应用管理需用户开启开关：install/uninstall/stop/clear_data/freeze/unfreeze/grant/revoke/appops。",
    inputSchema: {
      type: "object",
      properties: {
        displayId: {type: "integer", description: "副屏操作须传入 app.launch 返回的 displayId"},
        operation: {
          type: "string",
          enum: ["list", "launch", "close_display", "foreground", "info", "permissions", "components", "default_apps", "running", "usage_stats", "memory", "open_settings", "extract_apk", "install", "uninstall", "stop", "clear_cache", "clear_data", "freeze", "unfreeze", "grant", "revoke", "appops", "battery_whitelist", "standby_bucket"],
          description: "操作类型，默认 list",
        },
        packageName: {type: "string", description: "目标应用包名"},
        name: {type: "string", description: "launch 模式可选按应用名称模糊匹配启动"},
        url: {type: "string", description: "launch 模式可选直接携带要打开的 URL（如在浏览器直开网页）"},
        wakeScreen: {type: "boolean", description: "Root/Shizuku 下启动前是否点亮并唤醒非安全锁屏，默认 true"},
        exportedOnly: {type: "boolean", description: "components 模式是否仅列出导出组件，默认 true"},
        bucket: {type: "string", enum: ["active", "working_set", "frequent", "rare", "restricted"], description: "standby_bucket 目标分桶"},
        query: {type: "string", description: "list 模式的名称或包名过滤关键词"},
        limit: {type: "integer", description: "list 模式最大返回条数，默认 60"},
        apkPath: {type: "string", description: "install 的 APK 路径，可使用容器路径或 /sdcard 路径"},
        destPath: {type: "string", description: "extract_apk 模式容器保存路径"},
        permission: {type: "string", description: "grant 或 revoke 的 Android 权限名，如 android.permission.CAMERA"},
        opName: {type: "string", description: "appops 操作名称，如 SYSTEM_ALERT_WINDOW / READ_CLIPBOARD_IN_BACKGROUND"},
        mode: {type: "string", enum: ["get", "allow", "ignore", "deny", "default", "foreground", "list", "add", "remove"], description: "appops 或 battery_whitelist 操作模式"},
        silent: {type: "boolean", description: "Root/Shizuku 下 install/uninstall 是否静默执行，默认 true"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_clipboard",
    description: "在 Root chroot 或免 Root PRoot 中读取、写入或清空手机剪贴板（Root/Shizuku 支持后台剪贴板权限）。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {type: "string", enum: ["read", "write", "clear"], description: "read 读取 / write 写入 / clear 清空"},
        text: {type: "string", description: "operation=write 时要写入剪贴板的文本"},
      },
      required: ["operation"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_device",
    description: "整机硬件与系统控制：telemetry 遥测，network_info 网络与蓝牙详情，battery_stats 电池详情，get_location 获取定位（需开启定位开关），volume 调音量，ringer_mode 响铃/震动/静音，torch 手电筒，vibrate 振动，media 媒体播放，brightness/auto_rotate/rotation/screen_timeout 显示设置，wifi/data/bluetooth/airplane/nfc/dark_mode/dnd/location/power_save/stay_awake/wake/sleep/dismiss_keyguard/wm_size/wm_density 系统级开关。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {
          type: "string",
          enum: ["telemetry", "network_info", "battery_stats", "sensors_thermal", "get_location", "wifi_list", "wifi_connect", "hotspot", "bluetooth_devices", "ime", "tts", "volume", "ringer_mode", "torch", "vibrate", "media", "brightness", "auto_rotate", "rotation", "screen_timeout", "wifi", "data", "bluetooth", "airplane", "nfc", "dark_mode", "dnd", "location", "power_save", "stay_awake", "wake", "sleep", "dismiss_keyguard", "wm_size", "wm_density"],
          description: "操作类型，默认 telemetry",
        },
        enabled: {type: "boolean", description: "开关状态，用于 torch/wifi/data/bluetooth/airplane/nfc/dark_mode/dnd/auto_rotate/location/power_save/stay_awake/hotspot"},
        mode: {type: "string", enum: ["normal", "vibrate", "silent", "list", "set"], description: "ringer_mode 响铃模式或 ime 的 list/set"},
        ssid: {type: "string", description: "wifi_connect / hotspot 的 Wi-Fi SSID"},
        security: {type: "string", enum: ["open", "wpa2", "wpa3"], description: "wifi_connect 加密方式"},
        password: {type: "string", description: "wifi_connect / hotspot 密码"},
        saved: {type: "boolean", description: "wifi_list 为 true 时列出已保存网络"},
        imeId: {type: "string", description: "ime mode=set 时的目标输入法 ID"},
        text: {type: "string", description: "tts 语音播报文本"},
        lang: {type: "string", description: "tts 语言，如 zh/en/ja"},
        rate: {type: "number", description: "tts 语速，0.5–2.5"},
        stop: {type: "boolean", description: "tts 为 true 时停止播报"},
        degrees: {type: "integer", description: "rotation 目标角度：0/90/180/270"},
        stream: {type: "string", enum: ["music", "ring", "alarm", "notification", "call"], description: "volume 通道"},
        level: {type: "integer", description: "volume 绝对挡位"},
        percent: {type: "integer", description: "volume 或 brightness 百分比，范围为 0 至 100"},
        delta: {type: "integer", description: "volume 相对增减"},
        mute: {type: "boolean", description: "volume 静音开关"},
        showUi: {type: "boolean", description: "调音量时是否显示系统音量条"},
        durationMs: {type: "integer", description: "vibrate 振动时长为 30 至 2000 毫秒"},
        command: {type: "string", enum: ["play_pause", "play", "pause", "next", "previous", "stop"], description: "media 控制指令"},
        value: {type: "string", description: "brightness 为 1 至 255，wm_size 为 WxH 或 reset，wm_density 为数字或 reset"},
        auto: {type: "boolean", description: "brightness 自动亮度开关"},
        seconds: {type: "integer", description: "screen_timeout 息屏时间为 15 至 3600 秒"},
        openPanelFallback: {type: "boolean", description: "免 Root 无法静默开关时是否弹出系统设置面板，默认 true"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_intent",
    description: "跨应用直达与免手动打开浏览器：browser 自动识别默认浏览器并直开网页（Root/Shizuku 走 am start 后台直启，副屏模式亦可直接打开），open_url 打开深层链接，open_settings 打开设置，dial/sms_draft/email_draft/set_alarm/set_timer/share_file，以及 start_activity/start_service/broadcast。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {
          type: "string",
          enum: ["open_url", "browser", "open_settings", "dial", "sms_draft", "email_draft", "set_alarm", "set_timer", "share_file", "start_activity", "start_service", "broadcast"],
          description: "操作类型",
        },
        url: {type: "string", description: "open_url / browser 的网页链接或 Deep Link"},
        preferBrowser: {type: "boolean", description: "open_url 是否优先直接指定浏览器包名避免弹窗选择器"},
        wakeScreen: {type: "boolean", description: "Root/Shizuku 下直达前是否唤醒非安全锁屏"},
        displayId: {type: "integer", description: "可选指定副屏 displayId"},
        foreground: {type: "boolean", description: "start_service 是否启动前台服务"},
        page: {type: "string", description: "open_settings 目标页可选 main/wifi/bluetooth/apps/app_details/battery/location/accessibility/notifications/overlay/write_settings/display/sound/storage/developer/panel_internet/panel_volume/panel_nfc"},
        packageName: {type: "string", description: "可选指定接收应用的包名"},
        phone: {type: "string", description: "dial / sms_draft 的手机号"},
        to: {type: "string", description: "email_draft 的收件邮箱"},
        subject: {type: "string", description: "email_draft 主题"},
        body: {type: "string", description: "sms_draft / email_draft 正文"},
        hour: {type: "integer", description: "set_alarm 小时，0–23"},
        minute: {type: "integer", description: "set_alarm 分钟，0–59"},
        seconds: {type: "integer", description: "set_timer 秒数"},
        message: {type: "string", description: "闹钟或倒计时备注"},
        skipUi: {type: "boolean", description: "设闹钟/倒计时是否跳过确认界面，默认 true"},
        path: {type: "string", description: "share_file 的容器或 /sdcard 文件路径"},
        mimeType: {type: "string", description: "可选 MIME 类型"},
        open: {type: "boolean", description: "share_file 为 true 时使用 ACTION_VIEW 打开而非分享"},
        title: {type: "string", description: "分享选择器标题"},
        action: {type: "string", description: "start_activity / start_service / broadcast 的 Intent Action"},
        component: {type: "string", description: "start_activity / start_service 组件名，格式为 pkg/cls"},
        data: {type: "string", description: "start_activity 的 Data URI"},
        extras: {type: "object", description: "Intent 附加键值 extras"},
      },
      required: ["operation"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_notification",
    description: "在 chroot 或 PRoot 中使用 list 读取通知，otp 提取近期验证码，reply 直接回复，action 点击按钮，dismiss 清除通知，post 发送本地提醒通知。auto_grant 自动授权通知监听，需要 Root 或 Shizuku。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {type: "string", enum: ["status", "list", "otp", "wait", "reply", "action", "dismiss", "post", "auto_grant"], description: "操作类型，默认 list"},
        query: {type: "string", description: "list / wait 过滤关键词"},
        packageName: {type: "string", description: "list / wait 按包名过滤"},
        limit: {type: "integer", description: "list 最大条数，默认 40"},
        maxAgeSec: {type: "integer", description: "otp 查找最近多少秒内的验证码，默认 600"},
        timeoutSec: {type: "integer", description: "wait 最长等待秒数，3–120，默认 30"},
        lookbackSec: {type: "integer", description: "wait 回溯窗口秒数，默认 2"},
        key: {type: "string", description: "list 返回的通知 key"},
        title: {type: "string", description: "post 本地提醒标题"},
        text: {type: "string", description: "reply 回复文本或 post 本地提醒正文"},
        id: {type: "integer", description: "post 可选通知 ID"},
        actionIndex: {type: "integer", description: "action 按钮索引，默认 0"},
        clearAll: {type: "boolean", description: "dismiss 为 true 时清空全部可清除通知"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_sms",
    description: "受用户独立开关与安全护栏保护的短信能力：list/search/threads 读取短信，otp 提取近期短信验证码，send 发送短信（高危外发，受独立开关、号码白名单、每分钟频控与强制确认弹窗保护），draft 打开短信草稿。chroot 优先原生或 Root content 查询，PRoot 走系统运行时权限。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {type: "string", enum: ["status", "list", "search", "read", "threads", "otp", "wait_otp", "mark_read", "send", "draft"], description: "操作类型，默认 list"},
        box: {type: "string", enum: ["all", "inbox", "sent", "draft"], description: "短信箱筛选，默认 all"},
        query: {type: "string", description: "按内容或号码过滤关键词"},
        address: {type: "string", description: "按收发号码过滤"},
        id: {type: "string", description: "mark_read 短信 ID"},
        threadId: {type: "string", description: "mark_read 会话 ID"},
        limit: {type: "integer", description: "最大条数，默认 30"},
        maxAgeSec: {type: "integer", description: "otp 查找时间窗（秒），默认 600"},
        timeoutSec: {type: "integer", description: "wait_otp 最长等待秒数，5–120，默认 45"},
        lookbackSec: {type: "integer", description: "wait_otp 回溯窗口秒数，默认 5"},
        phone: {type: "string", description: "send / draft 收件人电话号码"},
        body: {type: "string", description: "send / draft 短信正文（不超过 1000 字）"},
        simSlot: {type: "integer", description: "双卡设备可选卡槽索引（0 或 1）"},
        draftFallback: {type: "boolean", description: "无 SEND_SMS 权限时是否降级打开短信草稿"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_contacts",
    description: "受用户「读取与管理通讯录」开关保护：list/search/lookup 查询联系人姓名与号码，add 新建联系人（需确认）。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {type: "string", enum: ["status", "list", "search", "lookup", "add", "delete"], description: "操作类型，默认 list"},
        query: {type: "string", description: "按姓名或号码搜索关键词"},
        phone: {type: "string", description: "lookup 号码反查或 add 的手机号"},
        name: {type: "string", description: "add 新建联系人姓名"},
        contactId: {type: "string", description: "delete 目标联系人 ID"},
        limit: {type: "integer", description: "最大返回条数，默认 50"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_phone",
    description: "受用户「通话记录与拨号控制」开关保护：state 查询通话与运营商状态，call_log 读取通话记录，dial 预填拨号盘，call 直接拨打电话（高危外呼，受白名单、频控与确认弹窗保护），answer/end_call 接听或挂断。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {type: "string", enum: ["status", "state", "sim_info", "call_log", "dial", "call", "answer", "end_call"], description: "操作类型，默认 state"},
        phone: {type: "string", description: "dial / call 目标号码"},
        query: {type: "string", description: "call_log 过滤关键词"},
        limit: {type: "integer", description: "call_log 最大条数，默认 30"},
        dialFallback: {type: "boolean", description: "PRoot 未授权 CALL_PHONE 时是否降级打开拨号盘，默认 true"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_data",
    description: "全手机结构化数据访问：calendar_list/calendar_events/calendar_add 读写日历日程，media_list/media_search/downloads 查询手机照片、截图、视频、音频与下载文件，content_query/insert/update/delete 受安全护栏保护的通用 Android ContentProvider 访问（Root/Shizuku + 允许系统命令）。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {
          type: "string",
          enum: ["status", "calendar_list", "calendar_events", "calendar_add", "calendar_delete", "alarms", "media_list", "media_search", "downloads", "content_query", "content_insert", "content_update", "content_delete"],
          description: "操作类型",
        },
        eventId: {type: "string", description: "calendar_delete 目标日程事件 ID"},
        kind: {type: "string", enum: ["images", "photos", "screenshots", "videos", "audio", "downloads", "all"], description: "media_list 媒体类型"},
        query: {type: "string", description: "日程或媒体文件名过滤关键词"},
        limit: {type: "integer", description: "最大返回条数"},
        fromMs: {type: "integer", description: "calendar_events 起始时间戳（毫秒）"},
        toMs: {type: "integer", description: "calendar_events 结束时间戳（毫秒）"},
        calendarId: {type: "integer", description: "calendar_add 目标日历 ID"},
        title: {type: "string", description: "calendar_add 日程标题"},
        description: {type: "string", description: "calendar_add 日程备注"},
        location: {type: "string", description: "calendar_add 日程地点"},
        startMs: {type: "integer", description: "calendar_add 开始时间戳（毫秒）"},
        endMs: {type: "integer", description: "calendar_add 结束时间戳（毫秒）"},
        uri: {type: "string", description: "content_* 目标 content:// URI（硬拒绝凭据与锁屏 URI）"},
        projection: {type: "string", description: "content_query 冒号分隔字段名，如 _id:name"},
        where: {type: "string", description: "content_* WHERE 条件"},
        sort: {type: "string", description: "content_query 排序表达式"},
        values: {type: "object", description: "content_insert/update 字段键值对象"},
      },
      required: ["operation"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_files",
    description: "在手机与 Linux 容器间传输与检索文件。list 列目录，stat 查看属性，search 按文件名搜索，mkdir 建目录，pull 下载到容器，push 推送到手机并刷新媒体库，delete 删除文件，media_scan 扫描媒体库。免 Root 模式可访问 /sdcard 共享存储。Root 模式仍受路径安全策略限制。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {type: "string", enum: ["list", "stat", "search", "mkdir", "pull", "push", "delete", "media_scan"], description: "操作类型，默认 list"},
        hostPath: {type: "string", description: "仅 list/search 可省略。delete 递归删除指定绝对路径及全部子项，禁止系统和共享存储根目录。"},
        guestPath: {type: "string", description: "Linux 容器侧绝对路径，如 /home/agent/workspace/a.pdf"},
        query: {type: "string", description: "search 文件名关键词"},
        maxDepth: {type: "integer", description: "search 最大目录深度，1–8，默认 4"},
        limit: {type: "integer", description: "list/search 最大条目数，默认 100"},
      },
      if: {required: ["operation"], properties: {operation: {enum: ["delete", "push", "pull", "media_scan", "stat", "mkdir"]}}},
      then: {required: ["hostPath"], properties: {hostPath: {type: "string", pattern: "^/"}}},
      additionalProperties: false,
    },
  },
  {
    name: "galiais_mobile_host",
    description: "执行 Android 系统命令（主屏与独立副屏均可用）。先查 mobileStatus 的 hostShell。Root 驱动可直接执行 Root 命令，Shizuku 以授权 UID 执行。Linux 权限独立。用户须开启「执行系统命令」。支持 shell、logcat、settings_get、settings_put、getprop、setprop、dumpsys、ps 和 service_list。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {type: "string", enum: ["shell", "logcat", "settings_get", "settings_put", "getprop", "setprop", "dumpsys", "ps", "service_list"], description: "操作类型，默认 shell"},
        command: {type: "string", description: "operation=shell 时的 Android 宿主命令"},
        timeoutSec: {type: "integer", description: "超时秒数，1–90，默认 20"},
        lines: {type: "integer", description: "logcat 行数，10–600，默认 120"},
        tag: {type: "string", description: "logcat 过滤 tag"},
        level: {type: "string", enum: ["V", "D", "I", "W", "E"], description: "logcat 最低级别，默认 D"},
        packageName: {type: "string", description: "logcat 按包名过滤"},
        clear: {type: "boolean", description: "logcat 为 true 时清空日志缓冲区"},
        namespace: {type: "string", enum: ["system", "secure", "global"], description: "settings_get/put 命名空间"},
        key: {type: "string", description: "settings 或 prop 键名"},
        value: {type: "string", description: "settings_put 或 setprop 写入值"},
        service: {type: "string", description: "dumpsys 目标服务名，如 battery/window/meminfo/package"},
        args: {type: "string", description: "dumpsys 附加参数"},
        query: {type: "string", description: "ps 进程名过滤关键词"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_hosts",
    description: "查看已配对电脑、用 discover_lan 发现主机、用 build_status 查看构建状态、用 ping 测速、启停 SSH 隧道、开启急停和查看审计日志。增删或修改主机、修改权限、SSH 部署和解除急停须由用户在应用内操作。",
    inputSchema: {
      type: "object",
      properties: {
        action: {type: "string", enum: ["list", "ping", "emergency_stop", "audit", "ssh_tunnel_start", "ssh_tunnel_stop", "discover_lan", "build_status"], description: "操作类型，emergency_stop 只允许传 enabled=true 开启急停"},
        hostId: {type: "string", description: "目标主机 ID，留空使用默认主机"},
        enabled: {type: "boolean", description: "emergency_stop 仅允许传 true 开启急停；解除急停请用户在 App 界面操作"},
        limit: {type: "integer", description: "audit 返回条数上限"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_screenshot",
    description: "截取电脑全屏、指定显示器、指定窗口或局部区域画面，自动压缩缩放并以原生多模态图像返回，同时返回真实屏幕分辨率与缩放坐标映射信息。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标主机 ID，留空使用默认主机"},
        monitor: {type: "integer", description: "显示器索引，0 为主屏，-1 为全部显示器拼接"},
        windowTitle: {type: "string", description: "按标题关键词截取窗口"},
        region: {
          type: "object",
          description: "以物理像素指定裁剪区域",
          properties: {x: {type: "integer"}, y: {type: "integer"}, width: {type: "integer"}, height: {type: "integer"}},
        },
        maxWidth: {type: "integer", description: "最大输出宽度默认为 1280 像素"},
        quality: {type: "integer", description: "JPEG 质量为 30 至 95，默认 72"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_ui_tree",
    description: "通过 Windows UIA、macOS AX 或 Linux AT-SPI2 读取控件树，返回按钮、输入框和菜单的文本与坐标。可按名称点击控件。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标电脑主机 ID"},
        windowTitle: {type: "string", description: "目标窗口标题关键词，留空取当前前台激活窗口"},
        query: {type: "string", description: "按控件名称或 AutomationId 过滤"},
        maxDepth: {type: "integer", description: "遍历深度上限，默认 5"},
        maxNodes: {type: "integer", description: "最大返回节点数，默认 120"},
        clickName: {type: "string", description: "点击首个名称匹配的控件，需要 operate 权限"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_window",
    description: "列出可见窗口的标题、进程、PID 和坐标。可置顶、最小化、最大化、还原、移动、缩放或关闭窗口。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标电脑主机 ID"},
        action: {type: "string", enum: ["list", "active", "focus", "minimize", "maximize", "restore", "move", "close"], description: "窗口操作"},
        hwnd: {type: "string", description: "目标窗口句柄或 ID"},
        title: {type: "string", description: "按窗口标题子串匹配"},
        pid: {type: "integer", description: "按进程 PID 匹配"},
        x: {type: "integer"}, y: {type: "integer"}, width: {type: "integer"}, height: {type: "integer"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_mouse",
    description: "移动鼠标、单击、双击、右击、中击、拖动或滚动。默认使用物理坐标，normalized=true 时将 0 至 1000 的坐标映射到屏幕分辨率。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标电脑主机 ID"},
        action: {type: "string", enum: ["move", "click", "double_click", "right_click", "middle_click", "down", "up", "drag", "scroll"], description: "鼠标动作"},
        x: {type: "number", description: "目标 X 坐标"},
        y: {type: "number", description: "目标 Y 坐标"},
        toX: {type: "number", description: "drag 终点 X"},
        toY: {type: "number", description: "drag 终点 Y"},
        normalized: {type: "boolean", description: "为 true 时按 0..1000 相对坐标自动换算至目标显示器分辨率"},
        monitor: {type: "integer", description: "目标显示器索引，默认 0 为主屏，与 normalized 配合使用"},
        deltaY: {type: "integer", description: "scroll 垂直滚动量，正数向上，负数向下，如 -360"},
        deltaX: {type: "integer", description: "scroll 水平滚动量"},
        button: {type: "string", enum: ["left", "right", "middle"]},
        durationMs: {type: "integer", description: "drag 持续毫秒数"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_keyboard",
    description: "输入 Unicode 文本，发送单键或组合键，如 Ctrl+Shift+Esc、Win+R、Alt+Tab 和 Cmd+Space。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标电脑主机 ID"},
        action: {type: "string", enum: ["type", "key", "hotkey"], description: "键盘动作：type 输入文本 / key 单键 / hotkey 组合键"},
        text: {type: "string", description: "type 要输入的文本，支持中文和符号"},
        key: {type: "string", description: "key 单键名称，如 Enter/Tab/Escape/Backspace/Delete/Space/Up/Down/Left/Right/F1..F12 等"},
        keys: {type: "array", items: {type: "string"}, description: "hotkey 组合键数组，如 [\"Ctrl\", \"Shift\", \"Esc\"] 或 [\"Win\", \"r\"]"},
        pressEnter: {type: "boolean", description: "type 完成后是否自动按回车"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_shell",
    description: "在电脑上运行 PowerShell、cmd、bash 或 zsh 命令。可指定工作目录和超时。高风险或破坏性命令需要 admin 权限和用户在应用内审批。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标电脑主机 ID"},
        command: {type: "string", description: "要执行的命令"},
        shell: {type: "string", enum: ["auto", "powershell", "cmd", "bash", "zsh", "sh"], description: "Shell 类型，默认 auto"},
        cwd: {type: "string", description: "工作目录"},
        timeoutSec: {type: "integer", description: "超时秒数，1~180，默认 30"},
        elevated: {type: "boolean", description: "是否请求提权执行，高危，需用户审批"},
      },
      required: ["command"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_process",
    description: "列出高负载进程、按关键词查找进程、启动程序、打开文件或网址。kill 结束进程属于高风险操作，需用户审批。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标电脑主机 ID"},
        action: {type: "string", enum: ["list", "launch", "kill"], description: "操作类型"},
        query: {type: "string", description: "list 过滤关键词"},
        limit: {type: "integer", description: "返回条数上限，默认 40"},
        target: {type: "string", description: "launch 目标程序路径、命令或 URL"},
        args: {type: "array", items: {type: "string"}, description: "launch 参数列表"},
        pid: {type: "integer", description: "kill 目标 PID"},
        name: {type: "string", description: "kill 目标进程名"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_system",
    description: "查询硬件、内存、磁盘、显示器和网络信息，调整音量或静音。锁屏、休眠、重启和关机等电源操作需 admin 权限和用户在应用内审批。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标电脑主机 ID"},
        action: {type: "string", enum: ["info", "monitors", "volume", "mute", "lock", "sleep", "restart", "shutdown"], description: "系统动作"},
        level: {type: "integer", description: "volume 目标音量 0~100"},
        muted: {type: "boolean", description: "mute 开关"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_files",
    description: "列出目录、读写文本、按名称或内容搜索。删除属于高风险操作，需用户审批。pull 下载到手机工作区，push 推送到电脑。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标电脑主机 ID"},
        action: {type: "string", enum: ["list", "stat", "read", "write", "search", "delete", "pull", "push"], description: "文件动作"},
        path: {type: "string", description: "电脑端文件或目录路径"},
        localPath: {type: "string", description: "pull/push 时的手机端路径，位于 /home/agent 内，禁止 ~/.galiais 与 ~/.ssh"},
        content: {type: "string", description: "write 写入的 UTF-8 文本"},
        query: {type: "string", description: "search 匹配关键词"},
        maxBytes: {type: "integer", description: "read 最大字节数，默认 131072"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_clipboard",
    description: "读取或写入远程电脑剪贴板，便于手机与电脑间快速同步文本与代码片段。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标电脑主机 ID"},
        action: {type: "string", enum: ["get", "set"], description: "get 读取 / set 写入"},
        text: {type: "string", description: "set 要写入的文本"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_browser",
    description: "通过 CDP 操控 Chrome 或 Edge。支持管理标签页、导航并等待页面加载、用 snapshot 和 ref 定位元素、执行 click、type、press 和 scroll、用 wait_for 等待条件、发现和调用 WebMCP 工具及网页截屏。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "目标电脑主机 ID"},
        action: {type: "string", enum: ["tabs", "open", "close", "navigate", "wait_for", "snapshot", "read", "eval", "click", "type", "press", "scroll", "screenshot", "launch", "webmcp_list", "webmcp_call"], description: "CDP 操作"},
        cdpPort: {type: "integer", description: "CDP 调试端口，默认 9222"},
        targetId: {type: "string", description: "使用 launch、open 或 tabs 返回的标签页 ID。后台页面操作必须指定此值。"},
        url: {type: "string", description: "open/navigate/launch 目标网址"},
        waitUntil: {type: "string", enum: ["domcontentloaded", "load", "none"], description: "navigate 等待页面就绪策略，默认 domcontentloaded"},
        timeoutMs: {type: "integer", description: "navigate/wait_for 最大等待毫秒数"},
        visible: {type: "boolean", description: "wait_for 是否要求元素可见"},
        maxElements: {type: "integer", description: "snapshot 最多提取交互元素数量，默认 80"},
        ref: {type: "string", description: "click 或 type 使用的元素编号，由 snapshot 返回，例如 e1 或 e2"},
        selector: {type: "string", description: "click/type/wait_for 的 CSS 选择器"},
        x: {type: "number", description: "click 可选直接点击 X 坐标"},
        y: {type: "number", description: "click 可选直接点击 Y 坐标"},
        text: {type: "string", description: "type 填入的文本或 wait_for 等待出现的页面文本"},
        clear: {type: "boolean", description: "type 输入前是否清空原内容，默认 true"},
        submit: {type: "boolean", description: "type 输入后是否自动按回车提交"},
        key: {type: "string", description: "press 按键名，如 Enter、Escape、Tab、ArrowDown"},
        direction: {type: "string", enum: ["up", "down", "top", "bottom"], description: "scroll 滚动方向"},
        deltaX: {type: "number", description: "scroll 水平像素偏移"},
        deltaY: {type: "number", description: "scroll 垂直像素偏移"},
        expression: {type: "string", description: "eval 要执行的 JavaScript 表达式"},
        browser: {type: "string", enum: ["auto", "chrome", "edge"], description: "launch 启动浏览器类型"},
        transport: {type: "string", enum: ["port", "pipe"], description: "launch 传输方式，Linux 和 macOS 支持无需 TCP 端口的 pipe"},
        tool: {type: "string", description: "webmcp_call 要调用的页面 WebMCP 工具名"},
        arguments: {type: "object", description: "webmcp_call 传给工具的参数对象"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_pc_wake",
    description: "通过局域网发送 WoL 唤醒包，唤醒支持远程开机的电脑。",
    inputSchema: {
      type: "object",
      properties: {
        hostId: {type: "string", description: "已配置 MAC 地址的主机 ID"},
        mac: {type: "string", description: "目标电脑网卡 MAC 地址，如 AA:BB:CC:DD:EE:FF"},
        broadcast: {type: "string", description: "广播地址，默认 255.255.255.255"},
        port: {type: "integer", description: "UDP 端口，默认 9"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_toolchains",
    description: "管理 Go、Zig、Rust、C/C++、Python 和 uv、Node、pnpm、Bun、OpenJDK、Android SDK、Gradle、Kotlin、Maven、.NET、Dart 和 WASI SDK。可查询历史版本、校验 SHA-256 或 SHA-512、切换或卸载版本、停止任务、更换镜像和清理缓存。",
    inputSchema: {
      type: "object",
      properties: {
        action: {type: "string", enum: ["list", "versions", "install", "use", "uninstall", "cancel", "mirror_preset", "caches", "clean_caches"], description: "操作类型"},
        id: {type: "string", enum: ["go", "zig", "rust", "cpp-apt", "python", "node", "pnpm", "bun", "java", "android-sdk", "gradle", "kotlin", "maven", "dotnet", "dart", "wasi-sdk"], description: "目标编译器或 SDK ID"},
        version: {type: "string", description: "安装、切换或卸载的版本号，如 1.23.6 或 android-36。留空使用推荐稳定版"},
        setDefault: {type: "boolean", description: "安装完成后是否设为默认激活版本，默认 true"},
        refresh: {type: "boolean", description: "versions 时是否强制跳过缓存刷新官方索引"},
        extraTargets: {type: "array", items: {type: "string"}, description: "Rust 交叉编译目标或 Android SDK 组件，如 platform-tools、build-tools、arm64-aapt2 或 ndk;版本号"},
        aptComponents: {type: "array", items: {type: "string"}, description: "可选：cpp-apt 细选安装的 Ubuntu 软件包列表"},
        preset: {type: "string", enum: ["cn", "official"], description: "mirror_preset 可选 cn 国内镜像或 official 官方源"},
        ids: {type: "array", items: {type: "string"}, description: "clean_caches 要清理的缓存项 ID 列表"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_deps",
    description: "扫描 Node、Go、Rust、Python、Gradle、Maven、Dart、.NET、CMake 和 Zig 项目清单与版本约束。支持安装、添加、移除和检查依赖更新，以及搜索、更新、安装和卸载 Ubuntu APT 软件包。",
    inputSchema: {
      type: "object",
      properties: {
        action: {type: "string", enum: ["scan", "install", "add", "remove", "outdated", "tidy", "apt_list", "apt_search", "apt_update", "apt_install", "apt_remove"], description: "操作类型"},
        cwd: {type: "string", description: "目标项目目录"},
        ecosystem: {type: "string", enum: ["node", "go", "rust", "python", "maven", "dart", "dotnet"], description: "项目语言生态"},
        packages: {type: "array", items: {type: "string"}, description: "要安装/添加/卸载的包名列表"},
        dev: {type: "boolean", description: "添加到开发依赖 devDependencies"},
        query: {type: "string", description: "APT 搜索或过滤关键词"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "galiais_compile",
    description: "在手机上编译或测试工程和单个文件。支持 Go、Zig、Rust 交叉编译及 C/C++、Java、Kotlin、Dart、.NET、Gradle、Maven、Node 和 WASI 构建。",
    inputSchema: {
      type: "object",
      properties: {
        cwd: {type: "string", description: "项目或源文件目录"},
        ecosystem: {type: "string", enum: ["auto", "go", "rust", "node", "gradle", "maven", "dotnet", "dart", "cpp", "zig"], description: "构建类型默认为 auto，自动识别项目"},
        file: {type: "string", description: "单文件编译目标，如 main.c / main.cpp / main.go / main.rs / Main.java / Main.kt / main.dart"},
        targetOs: {type: "string", enum: ["linux", "windows", "darwin"], description: "交叉编译目标操作系统"},
        targetArch: {type: "string", enum: ["amd64", "arm64"], description: "交叉编译目标架构"},
        outputPath: {type: "string", description: "自定义产物输出路径"},
        command: {type: "string", description: "自定义编译命令"},
        args: {type: "array", items: {type: "string"}, description: "自定义编译参数"},
      },
      additionalProperties: false,
    },
  },
  {
    name: "galiais_irq_poll",
    description: "对外部监控对象执行一次确定性 IRQ 探针评估（QUIET / WAKE / TERMINAL / FALLBACK），避免空烧模型 Token。",
    inputSchema: {type: "object", properties: {subjectKind: {type: "string"}, subjectId: {type: "string"}, jobId: {type: "string"}, tick: {type: "object"}}, required: ["subjectKind", "subjectId", "tick"], additionalProperties: true},
  },
  {
    name: "galiais_ledger_read",
    description: "读取当前会话的事件溯源工作账本（goal/phase/next/tried/artifacts/events）。",
    inputSchema: {type: "object", properties: {slotKey: {type: "string"}, budgetChars: {type: "number"}}, required: ["slotKey"], additionalProperties: true},
  },
  {
    name: "galiais_ledger_record",
    description: "向当前会话的事件溯源工作账本追加一条原子状态更新并返回 durable 落盘回执。",
    inputSchema: {type: "object", properties: {slotKey: {type: "string"}, unitId: {type: "string"}, update: {type: "object"}}, required: ["slotKey", "update"], additionalProperties: true},
  },
  {
    name: "galiais_learn_add",
    description: "记录一条持久化经验/教训（自动经过反注入、易变事实与来源门控校验）。",
    inputSchema: {type: "object", properties: {rule: {type: "string"}, negative: {type: "string"}, category: {type: "string"}, applies: {type: "string"}, repoScope: {type: "string"}}, required: ["rule"], additionalProperties: true},
  },
  {
    name: "galiais_memory_recall",
    description: "使用 CJK 双字切分 + BM25 + 遗忘曲线召回长期语义/情景记忆。",
    inputSchema: {type: "object", properties: {query: {type: "string"}, projectDir: {type: "string"}, limit: {type: "number"}}, required: ["query"], additionalProperties: true},
  },
  {
    name: "galiais_security_verify_audit",
    description: "流式校验 HMAC-SHA256 哈希链安全审计日志（SEL）完整性并检测篡改。",
    inputSchema: {type: "object", properties: {}, additionalProperties: false},
  },
  {
    name: "galiais_host_health",
    description: "检查 PurrCat 统一宿主控制总线状态、当前活跃插件数量、正在执行的委派任务数与当前工具通道模式。",
    inputSchema: {type: "object", properties: {}, additionalProperties: false},
  },
  {
    name: "galiais_ctl",
    description: "调用 PurrCat 宿主操作，如 list、sessionList、sessionRead、selfBuild、mobileScreenshot、pcHosts、toolchains、compile 或 delegateStart。用 mobileStatus 查看 hostShell，再用 mobileHost 执行 Android 系统命令。Root 与 Shizuku 权限独立于 Linux。",
    inputSchema: {
      type: "object",
      properties: {
        action: {type: "string", description: "宿主控制总线动作名，例如 list、sessionList、sessionRead、selfBuild、mobileStatus、mobileHost、pcHosts、toolchains、compile、hostHealth"},
        params: {type: "object", description: "操作参数对象"},
        inlineImage: {type: "boolean", description: "默认内嵌 Base64 截图。传 false 仅返回文件路径 imagePath"},
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
];

export const TOOL_ACTION_MAP = Object.freeze({
  galiais_host_health: "hostHealth",
  galiais_plugin_list: "list",
  galiais_plugin_read: "read",
  galiais_plugin_scaffold: "scaffold",
  galiais_plugin_validate: "validate",
  galiais_plugin_apply: "apply",
  galiais_plugin_reload: "reload",
  galiais_plugin_test: "test",
  galiais_plugin_logs: "logs",
  galiais_plugin_metrics: "metrics",
  galiais_plugin_snapshots: "snapshots",
  galiais_plugin_rollback: "rollback",
  galiais_plugin_install_deps: "installDeps",
  galiais_plugin_test_sdui: "testSdui",
  galiais_studio_override: "studioOverride",
  galiais_plugin_test_driver: "testDriver",
  galiais_self_build: "selfBuild",
  galiais_file_read: "fileRead",
  galiais_file_edit: "fileEdit",
  galiais_file_create: "fileCreate",
  galiais_file_search: "fileSearch",
  galiais_file_revert: "fileRevert",
  galiais_mobile_status: "mobileStatus",
  galiais_mobile_observe: "mobileObserve",
  galiais_mobile_batch: "mobileBatch",
  galiais_mobile_screenshot: "mobileScreenshot",
  galiais_mobile_ui_tree: "mobileUiTree",
  galiais_mobile_tap: "mobileTap",
  galiais_mobile_swipe: "mobileSwipe",
  galiais_mobile_type: "mobileType",
  galiais_mobile_key: "mobileKey",
  galiais_mobile_app: "mobileApp",
  galiais_mobile_clipboard: "mobileClipboard",
  galiais_mobile_device: "mobileDevice",
  galiais_mobile_intent: "mobileIntent",
  galiais_mobile_notification: "mobileNotification",
  galiais_mobile_sms: "mobileSms",
  galiais_mobile_contacts: "mobileContacts",
  galiais_mobile_phone: "mobilePhone",
  galiais_mobile_data: "mobileData",
  galiais_mobile_files: "mobileFiles",
  galiais_mobile_host: "mobileHost",
  galiais_pc_hosts: "pcHosts",
  galiais_pc_screenshot: "pcScreenshot",
  galiais_pc_ui_tree: "pcUiTree",
  galiais_pc_window: "pcWindow",
  galiais_pc_mouse: "pcMouse",
  galiais_pc_keyboard: "pcKeyboard",
  galiais_pc_shell: "pcShell",
  galiais_pc_process: "pcProcess",
  galiais_pc_system: "pcSystem",
  galiais_pc_files: "pcFiles",
  galiais_pc_clipboard: "pcClipboard",
  galiais_pc_browser: "pcBrowser",
  galiais_pc_wake: "pcWake",
  galiais_toolchains: "toolchains",
  galiais_deps: "deps",
  galiais_compile: "compile",
  galiais_irq_poll: "irqPoll",
  galiais_ledger_read: "ledgerRead",
  galiais_ledger_record: "ledgerRecord",
  galiais_learn_add: "learnAdd",
  galiais_memory_recall: "memoryRecall",
  galiais_security_verify_audit: "securityVerifyAudit",
});

/**
 * 构建可复用的 PurrCat 控制总线 MCP JSON-RPC 处理器（支持 stdio 与进程内 SDK 双形态）。
 * @param {object} [opts] { compact?: boolean, env?: object, serverVersion?: string }
 */
export function createPluginControlMcpHandler(opts = {}) {
  const compact = opts.compact === true;
  const env = opts.env || process.env;
  const serverVersion = opts.serverVersion || "2.0.0";
  const exposedTools = compact
    ? PLUGIN_MCP_TOOLS.filter(t => t.name === "galiais_ctl" || t.name === "galiais_host_health")
    : PLUGIN_MCP_TOOLS;
  const inFlightControllers = new Map();

  return async function handleMessage(message) {
    if (!message || typeof message !== "object") return null;
    const {id, method, params} = message;
    if (method === "notifications/cancelled") {
      const reqId = params?.requestId;
      const ctrl = reqId !== undefined ? inFlightControllers.get(String(reqId)) : null;
      if (ctrl) ctrl.abort();
      return null;
    }
    if (id === undefined) return null;
    const ctrl = new AbortController();
    inFlightControllers.set(String(id), ctrl);
    try {
      if (method === "initialize") {
        return {
          jsonrpc: "2.0",
          id,
          result: {
            protocolVersion: params?.protocolVersion ?? "2025-06-18",
            capabilities: {tools: {}},
            serverInfo: {name: "galiais-plugin-ctl", title: "PurrCat", version: serverVersion},
          },
        };
      }
      if (method === "ping") return {jsonrpc: "2.0", id, result: {}};
      if (method === "tools/list") return {jsonrpc: "2.0", id, result: {tools: exposedTools}};
      if (method === "tools/call") {
        const rawName = typeof params?.name === "string" ? params.name : "";
        const name = rawName.startsWith(legacyName + "_") ? "galiais" + rawName.slice(legacyName.length) : rawName;
        const args = params?.arguments ?? {};
        if (typeof args !== "object" || Array.isArray(args)) {
          throw Object.assign(new Error("工具参数必须是对象"), {code: -32602});
        }
        let action;
        let actionParams;
        let inlineImage = true;
        if (name === "galiais_ctl") {
          action = typeof args.action === "string" ? args.action.trim() : "";
          if (!action) throw Object.assign(new Error("galiais_ctl 需要 action，如 mobileStatus。运行 galiais actions 查看全部动作。"), {code: -32602});
          if (args.params !== undefined && (!args.params || typeof args.params !== "object" || Array.isArray(args.params))) {
            throw Object.assign(new Error("galiais_ctl 的 params 必须是对象"), {code: -32602});
          }
          actionParams = args.params ?? {};
          if (args.inlineImage === false) inlineImage = false;
        } else {
          if (!Object.hasOwn(TOOL_ACTION_MAP, name)) {
            throw Object.assign(new Error(`未知工具「${rawName}」。请用 galiais_ctl，运行 galiais actions 查看动作。`), {code: -32602});
          }
          action = TOOL_ACTION_MAP[name];
          actionParams = args;
        }
        const reply = await callHostControl(action, actionParams, {
          env,
          signal: ctrl.signal,
          saveScreenshotsToFile: true,
          stripInlineImage: !inlineImage,
        });
        const isErr = reply?.ok !== true || (action === "mobileHost" && reply.data?.ok === false);
        const content = [];
        let payload = reply?.ok ? reply.data : {error: reply?.error || "操作失败", details: reply?.data};
        if (!isErr && payload && typeof payload === "object" && typeof payload._mcpImageBase64 === "string" && payload._mcpImageBase64.length > 0) {
          const {_mcpImageBase64, _mcpMimeType, ...rest} = payload;
          if (inlineImage) {
            content.push({type: "image", data: _mcpImageBase64, mimeType: _mcpMimeType || "image/jpeg"});
          }
          payload = rest;
        }
        content.push({type: "text", text: JSON.stringify(payload, null, 2)});
        return {jsonrpc: "2.0", id, result: {content, isError: isErr}};
      }
      throw Object.assign(new Error(`Method not found: ${method}`), {code: -32601});
    } catch (error) {
      return {jsonrpc: "2.0", id, error: {code: error.code ?? -32603, message: error.message}};
    } finally {
      inFlightControllers.delete(String(id));
    }
  };
}

const isDirectMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isDirectMain) {
  if (["--self-build-apply", "--self-build-rollback"].includes(process.argv[2])) {
    const reply = process.argv[2] === "--self-build-rollback"
      ? await callHostControl("selfBuildRequestRollback", {})
      : await callHostControl("selfBuild", {action: "apply", apkPath: process.argv[3] || "", confirmInstall: true});
    process.stdout.write(JSON.stringify(reply.ok ? reply.data : {ok: false, error: reply.error}) + "\n");
    process.exit(reply.ok ? 0 : 1);
  }

  const handler = createPluginControlMcpHandler({
    compact: process.env.GALIAIS_MCP_COMPACT === "1",
    env: process.env,
  });
  process.stdout.on("error", err => { if (err?.code === "EPIPE" || err?.code === "ERR_STREAM_DESTROYED") process.exit(0); });
  const send = packet => { if (packet && !process.stdout.destroyed) process.stdout.write(JSON.stringify(packet) + "\n"); };
  let input = "";
  let inFlight = 0;
  let stdinEnded = false;
  const maybeExit = () => { if (stdinEnded && inFlight === 0) process.exit(0); };

  process.stdin.setEncoding("utf8");
  process.stdin.on("data", chunk => {
    input += chunk;
    if (input.length > 8 * 1024 * 1024) process.exit(1);
    let end;
    while ((end = input.indexOf("\n")) >= 0) {
      const line = input.slice(0, end).trim();
      input = input.slice(end + 1);
      if (!line) continue;
      let msg;
      try { msg = JSON.parse(line); } catch { continue; }
      inFlight += 1;
      void handler(msg).then(send).finally(() => {
        inFlight -= 1;
        maybeExit();
      });
    }
  });
  process.stdin.once("end", () => {
    stdinEnded = true;
    maybeExit();
  });
  for (const sig of ["SIGTERM", "SIGINT"]) {
    process.once(sig, () => process.exit(0));
  }
}
