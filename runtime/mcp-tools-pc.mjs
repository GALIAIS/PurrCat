// PurrCat 电脑操控 MCP 工具定义（桌面截屏/键鼠/终端/文件/CDP）。
export const MCP_PC_TOOLS = [
  {
    "name": "galiais_pc_hosts",
    "description": "查看已配对电脑、用 discover_lan 发现主机、用 build_status 查看构建状态、用 ping 测速、启停 SSH 隧道、开启急停和查看审计日志。增删或修改主机、修改权限、SSH 部署和解除急停须由用户在应用内操作。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "action": {
          "type": "string",
          "enum": [
            "list",
            "ping",
            "emergency_stop",
            "audit",
            "ssh_tunnel_start",
            "ssh_tunnel_stop",
            "discover_lan",
            "build_status"
          ],
          "description": "操作类型，emergency_stop 只允许传 enabled=true 开启急停"
        },
        "hostId": {
          "type": "string",
          "description": "目标主机 ID，留空使用默认主机"
        },
        "enabled": {
          "type": "boolean",
          "description": "emergency_stop 仅允许传 true 开启急停；解除急停请用户在 App 界面操作"
        },
        "limit": {
          "type": "integer",
          "description": "audit 返回条数上限"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_screenshot",
    "description": "截取电脑全屏、指定显示器、指定窗口或局部区域画面，自动压缩缩放并以原生多模态图像返回，同时返回真实屏幕分辨率与缩放坐标映射信息。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标主机 ID，留空使用默认主机"
        },
        "monitor": {
          "type": "integer",
          "description": "显示器索引，0 为主屏，-1 为全部显示器拼接"
        },
        "windowTitle": {
          "type": "string",
          "description": "按标题关键词截取窗口"
        },
        "region": {
          "type": "object",
          "description": "以物理像素指定裁剪区域",
          "properties": {
            "x": {
              "type": "integer"
            },
            "y": {
              "type": "integer"
            },
            "width": {
              "type": "integer"
            },
            "height": {
              "type": "integer"
            }
          }
        },
        "maxWidth": {
          "type": "integer",
          "description": "最大输出宽度默认为 1280 像素"
        },
        "quality": {
          "type": "integer",
          "description": "JPEG 质量为 30 至 95，默认 72"
        },
        "includePeek": {
          "type": "boolean",
          "description": "多显示器环境下是否在右下角合成其余副屏缩略图并返回 peekTiles 坐标"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_observe",
    "description": "一站式感知电脑当前桌面状态：单次返回画面截图（可选多屏画中画 Peek）、9 阶段语义裁剪控件树、物理光标坐标、前台窗口标题、显示器列表与 observationRevision（用于防人工移鼠抢占）。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "monitor": {
          "type": "integer",
          "description": "目标显示器索引，默认 0 为主屏"
        },
        "includeScreenshot": {
          "type": "boolean",
          "description": "是否附带桌面截图，默认 true"
        },
        "includePeek": {
          "type": "boolean",
          "description": "多屏环境下是否在截图右下角合成副屏缩略图"
        },
        "includeUiTree": {
          "type": "boolean",
          "description": "是否附带控件树，默认 true"
        },
        "prune": {
          "type": "boolean",
          "description": "是否对控件树执行 9 阶段语义裁剪并返回紧凑大纲"
        },
        "diff": {
          "type": "boolean",
          "description": "是否返回相对上次观测的增量变化"
        },
        "maxWidth": {
          "type": "integer",
          "description": "截图最大宽度，默认 1280"
        },
        "quality": {
          "type": "integer",
          "description": "JPEG 质量，默认 72"
        },
        "maxNodes": {
          "type": "integer",
          "description": "UI 树节点上限，默认 120"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_ui_tree",
    "description": "通过 Windows UIA、macOS AX 或 Linux AT-SPI2 读取控件树，返回按钮、输入框和菜单的文本与坐标。可按名称点击控件。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "windowTitle": {
          "type": "string",
          "description": "目标窗口标题关键词，留空取当前前台激活窗口"
        },
        "query": {
          "type": "string",
          "description": "按控件名称或 AutomationId 过滤"
        },
        "maxDepth": {
          "type": "integer",
          "description": "遍历深度上限，默认 5"
        },
        "maxNodes": {
          "type": "integer",
          "description": "最大返回节点数，默认 120"
        },
        "clickName": {
          "type": "string",
          "description": "点击首个名称匹配的控件，需要 operate 权限"
        },
        "prune": {
          "type": "boolean",
          "description": "启用 9 阶段语义裁剪（去重容器、折叠静态文本、缩短超长 URL、检测隐私窗口）并输出紧凑大纲"
        },
        "diff": {
          "type": "boolean",
          "description": "返回相对上次观测的增量变化（+Added / -Removed）"
        },
        "forceFull": {
          "type": "boolean",
          "description": "与 diff 配合使用时强制输出完整快照"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_window",
    "description": "列出可见窗口的标题、进程、PID 和坐标。可置顶、最小化、最大化、还原、移动、缩放或关闭窗口。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "list",
            "active",
            "focus",
            "minimize",
            "maximize",
            "restore",
            "move",
            "close"
          ],
          "description": "窗口操作"
        },
        "hwnd": {
          "type": "string",
          "description": "目标窗口句柄或 ID"
        },
        "title": {
          "type": "string",
          "description": "按窗口标题子串匹配"
        },
        "pid": {
          "type": "integer",
          "description": "按进程 PID 匹配"
        },
        "x": {
          "type": "integer"
        },
        "y": {
          "type": "integer"
        },
        "width": {
          "type": "integer"
        },
        "height": {
          "type": "integer"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_mouse",
    "description": "精细控制电脑鼠标：支持瞬移/缓动平滑移动、单击/双击/三击/自定义连击、右击、中击、按下/抬起、平滑拖拽、多点路径拖拽、2D 水平+垂直滚轮、查询光标位置，以及防人工移鼠抢占 NACK 检查。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "move",
            "move_smooth",
            "click",
            "double_click",
            "triple_click",
            "right_click",
            "middle_click",
            "down",
            "up",
            "drag",
            "drag_path",
            "scroll",
            "cursor_pos"
          ],
          "description": "鼠标动作"
        },
        "x": {
          "type": "number",
          "description": "目标 X 坐标"
        },
        "y": {
          "type": "number",
          "description": "目标 Y 坐标"
        },
        "toX": {
          "type": "number",
          "description": "drag 终点 X"
        },
        "toY": {
          "type": "number",
          "description": "drag 终点 Y"
        },
        "points": {
          "type": "array",
          "description": "drag_path 多点路径数组，每项为 {x,y} 或 [x,y]",
          "items": {
            "type": "object",
            "properties": {
              "x": { "type": "number" },
              "y": { "type": "number" }
            }
          }
        },
        "count": {
          "type": "integer",
          "description": "click 连续点击次数（1 至 5）"
        },
        "normalized": {
          "type": "boolean",
          "description": "为 true 时按 0..1000 相对坐标自动换算至目标显示器分辨率"
        },
        "monitor": {
          "type": "integer",
          "description": "目标显示器索引，默认 0 为主屏，与 normalized 配合使用"
        },
        "deltaY": {
          "type": "integer",
          "description": "scroll 垂直滚动量，正数向上，负数向下，如 -360"
        },
        "deltaX": {
          "type": "integer",
          "description": "scroll 水平滚动量，正数向右，负数向左"
        },
        "button": {
          "type": "string",
          "enum": [
            "left",
            "right",
            "middle"
          ]
        },
        "durationMs": {
          "type": "integer",
          "description": "move_smooth / drag / drag_path 持续毫秒数"
        },
        "checkUserInterruption": {
          "type": "boolean",
          "description": "为 true 时执行前检测用户是否刚物理移鼠或切窗，若已抢占则返回 NACK"
        },
        "expectedObservationRevision": {
          "type": "integer",
          "description": "期望的画面观测版本号，过期或人工打断时返回 NACK"
        },
        "showOverlayCursor": {
          "type": "boolean",
          "description": "操作时是否在原生透明桌面浮层上短暂高亮 AI 光标位置（Windows 免截屏自污染）"
        },
        "cursorLabel": {
          "type": "string",
          "description": "与 showOverlayCursor 配合显示的提示文字"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_keyboard",
    "description": "精细控制电脑键盘：输入 Unicode 文本、单键（支持连按次数与按住时长）、独立 key_down/key_up 按下抬起（配合鼠标组合拖拽/多选），以及全平台虚拟键码组合热键。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "type",
            "key",
            "key_down",
            "key_up",
            "hotkey"
          ],
          "description": "键盘动作：type 输入文本 / key 单键 / key_down 按下不放 / key_up 松开 / hotkey 组合键"
        },
        "text": {
          "type": "string",
          "description": "type 要输入的文本，支持中文和符号"
        },
        "key": {
          "type": "string",
          "description": "key/key_down/key_up 键名，支持字母、数字、标点(-=[]\\;',./`)、修饰键(Shift/Ctrl/Alt/Cmd/Win)与功能键(F1..F12/Enter/Tab/Esc/Backspace/Delete/方向键等)"
        },
        "keys": {
          "type": "array",
          "items": {
            "type": "string"
          },
          "description": "hotkey 组合键数组，如 [\"Ctrl\", \"Shift\", \"Esc\"] 或 [\"Cmd\", \"Space\"]"
        },
        "pressEnter": {
          "type": "boolean",
          "description": "type 完成后是否自动按回车"
        },
        "count": {
          "type": "integer",
          "description": "key 重复按键次数（1 至 20）"
        },
        "holdMs": {
          "type": "integer",
          "description": "key 按住保持毫秒数（0 至 3000）"
        },
        "checkUserInterruption": {
          "type": "boolean",
          "description": "为 true 时执行前检测用户是否刚物理移鼠或切窗，若已抢占则返回 NACK"
        },
        "expectedObservationRevision": {
          "type": "integer",
          "description": "期望的画面观测版本号，过期或人工打断时返回 NACK"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_overlay",
    "description": "控制电脑端原生点击穿透透明浮层（Windows 支持 WDA_EXCLUDEFROMCAPTURE 免截屏自污染）：绘制框选/圆环/箭头/路径标注、显示 AI 虚拟光标或清空浮层。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "operation": {
          "type": "string",
          "enum": [
            "status",
            "annotate",
            "cursor",
            "hide_cursor",
            "clear"
          ],
          "description": "浮层操作"
        },
        "banner": {
          "type": "string",
          "description": "annotate 顶部横幅提示文字"
        },
        "replace": {
          "type": "boolean",
          "description": "annotate 是否替换已有标注，默认 true"
        },
        "ttlMs": {
          "type": "integer",
          "description": "自动消失时间（500 至 120000 毫秒）"
        },
        "normalized": {
          "type": "boolean",
          "description": "为 true 时将 0..1000 坐标换算到目标显示器物理坐标"
        },
        "monitor": {
          "type": "integer",
          "description": "目标显示器索引，默认 0"
        },
        "shapes": {
          "type": "array",
          "description": "标注图形数组（box/circle/line/arrow/polyline/label）",
          "items": {
            "type": "object"
          }
        },
        "x": {
          "type": "number",
          "description": "cursor X 坐标"
        },
        "y": {
          "type": "number",
          "description": "cursor Y 坐标"
        },
        "label": {
          "type": "string",
          "description": "cursor 旁注文字"
        },
        "color": {
          "type": "string",
          "description": "颜色名（cyan/green/amber/red/purple/white）或 #RRGGBB"
        },
        "holdMs": {
          "type": "integer",
          "description": "cursor 持续显示毫秒数"
        }
      },
      "required": [
        "operation"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_shell",
    "description": "在电脑上运行 PowerShell、cmd、bash 或 zsh 命令。可指定工作目录和超时。高风险或破坏性命令需要 admin 权限和用户在应用内审批。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "command": {
          "type": "string",
          "description": "要执行的命令"
        },
        "shell": {
          "type": "string",
          "enum": [
            "auto",
            "powershell",
            "cmd",
            "bash",
            "zsh",
            "sh"
          ],
          "description": "Shell 类型，默认 auto"
        },
        "cwd": {
          "type": "string",
          "description": "工作目录"
        },
        "timeoutSec": {
          "type": "integer",
          "description": "超时秒数，1~180，默认 30"
        },
        "elevated": {
          "type": "boolean",
          "description": "是否请求提权执行，高危，需用户审批"
        }
      },
      "required": [
        "command"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_process",
    "description": "列出高负载进程、按关键词查找进程、启动程序、打开文件或网址。kill 结束进程属于高风险操作，需用户审批。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "list",
            "launch",
            "kill"
          ],
          "description": "操作类型"
        },
        "query": {
          "type": "string",
          "description": "list 过滤关键词"
        },
        "limit": {
          "type": "integer",
          "description": "返回条数上限，默认 40"
        },
        "target": {
          "type": "string",
          "description": "launch 目标程序路径、命令或 URL"
        },
        "args": {
          "type": "array",
          "items": {
            "type": "string"
          },
          "description": "launch 参数列表"
        },
        "pid": {
          "type": "integer",
          "description": "kill 目标 PID"
        },
        "name": {
          "type": "string",
          "description": "kill 目标进程名"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_system",
    "description": "查询硬件、内存、磁盘、显示器和网络信息，调整音量或静音。锁屏、休眠、重启和关机等电源操作需 admin 权限和用户在应用内审批。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "info",
            "monitors",
            "volume",
            "mute",
            "lock",
            "sleep",
            "restart",
            "shutdown"
          ],
          "description": "系统动作"
        },
        "level": {
          "type": "integer",
          "description": "volume 目标音量 0~100"
        },
        "muted": {
          "type": "boolean",
          "description": "mute 开关"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_files",
    "description": "列出目录、读写文本、按名称或内容搜索。删除属于高风险操作，需用户审批。pull 下载到手机工作区，push 推送到电脑。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "list",
            "stat",
            "read",
            "write",
            "search",
            "delete",
            "pull",
            "push"
          ],
          "description": "文件动作"
        },
        "path": {
          "type": "string",
          "description": "电脑端文件或目录路径"
        },
        "localPath": {
          "type": "string",
          "description": "pull/push 时的手机端路径，位于 /home/agent 内，禁止 ~/.galiais 与 ~/.ssh"
        },
        "content": {
          "type": "string",
          "description": "write 写入的 UTF-8 文本"
        },
        "query": {
          "type": "string",
          "description": "search 匹配关键词"
        },
        "maxBytes": {
          "type": "integer",
          "description": "read 最大字节数，默认 131072"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_clipboard",
    "description": "读取或写入远程电脑剪贴板，便于手机与电脑间快速同步文本与代码片段。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "get",
            "set"
          ],
          "description": "get 读取 / set 写入"
        },
        "text": {
          "type": "string",
          "description": "set 要写入的文本"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_browser",
    "description": "通过 CDP 操控 Chrome 或 Edge。支持管理标签页、导航并等待页面加载、用 snapshot 和 ref 定位元素、执行 click、type、press 和 scroll、用 wait_for 等待条件、发现和调用 WebMCP 工具及网页截屏。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "tabs",
            "open",
            "close",
            "navigate",
            "wait_for",
            "snapshot",
            "read",
            "eval",
            "click",
            "type",
            "press",
            "scroll",
            "screenshot",
            "launch",
            "webmcp_list",
            "webmcp_call"
          ],
          "description": "CDP 操作"
        },
        "cdpPort": {
          "type": "integer",
          "description": "CDP 调试端口，默认 9222"
        },
        "targetId": {
          "type": "string",
          "description": "使用 launch、open 或 tabs 返回的标签页 ID。后台页面操作必须指定此值。"
        },
        "url": {
          "type": "string",
          "description": "open/navigate/launch 目标网址"
        },
        "waitUntil": {
          "type": "string",
          "enum": [
            "domcontentloaded",
            "load",
            "none"
          ],
          "description": "navigate 等待页面就绪策略，默认 domcontentloaded"
        },
        "timeoutMs": {
          "type": "integer",
          "description": "navigate/wait_for 最大等待毫秒数"
        },
        "visible": {
          "type": "boolean",
          "description": "wait_for 是否要求元素可见"
        },
        "maxElements": {
          "type": "integer",
          "description": "snapshot 最多提取交互元素数量，默认 80"
        },
        "ref": {
          "type": "string",
          "description": "click 或 type 使用的元素编号，由 snapshot 返回，例如 e1 或 e2"
        },
        "selector": {
          "type": "string",
          "description": "click/type/wait_for 的 CSS 选择器"
        },
        "x": {
          "type": "number",
          "description": "click 可选直接点击 X 坐标"
        },
        "y": {
          "type": "number",
          "description": "click 可选直接点击 Y 坐标"
        },
        "text": {
          "type": "string",
          "description": "type 填入的文本或 wait_for 等待出现的页面文本"
        },
        "clear": {
          "type": "boolean",
          "description": "type 输入前是否清空原内容，默认 true"
        },
        "submit": {
          "type": "boolean",
          "description": "type 输入后是否自动按回车提交"
        },
        "key": {
          "type": "string",
          "description": "press 按键名，如 Enter、Escape、Tab、ArrowDown"
        },
        "direction": {
          "type": "string",
          "enum": [
            "up",
            "down",
            "top",
            "bottom"
          ],
          "description": "scroll 滚动方向"
        },
        "deltaX": {
          "type": "number",
          "description": "scroll 水平像素偏移"
        },
        "deltaY": {
          "type": "number",
          "description": "scroll 垂直像素偏移"
        },
        "expression": {
          "type": "string",
          "description": "eval 要执行的 JavaScript 表达式"
        },
        "browser": {
          "type": "string",
          "enum": [
            "auto",
            "chrome",
            "edge"
          ],
          "description": "launch 启动浏览器类型"
        },
        "transport": {
          "type": "string",
          "enum": [
            "port",
            "pipe"
          ],
          "description": "launch 传输方式，Linux 和 macOS 支持无需 TCP 端口的 pipe"
        },
        "tool": {
          "type": "string",
          "description": "webmcp_call 要调用的页面 WebMCP 工具名"
        },
        "arguments": {
          "type": "object",
          "description": "webmcp_call 传给工具的参数对象"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_multicursor",
    "description": "桌面级真·多光标集群与并行分工操控（默认 16 个光标，无数量上限，自由配置服务商/引擎/模型配额与多编队分组）：为多个并发子 Agent 分配独立彩色具名虚拟指针，支持多服务商配额分配与动态重平衡、编队暂停/恢复/清空、单光标速度与样式定制，按窗口/后台浏览器标签页加独占租约锁，通过 Windows Win32 PostMessage/UIA、macOS AX、Linux X11 与后台 CDP 无焦点并行操控，完全不抢占人类物理鼠标与前台焦点。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID，留空使用默认主机"
        },
        "action": {
          "type": "string",
          "enum": [
            "status",
            "list",
            "swarm_status",
            "configure",
            "allocate",
            "rebalance",
            "assign",
            "group_create",
            "group_update",
            "group_delete",
            "group_pause",
            "group_resume",
            "group_rebalance",
            "group_clear",
            "cursor_update",
            "cursor_pause",
            "cursor_resume",
            "spawn",
            "claim",
            "release",
            "move",
            "click",
            "double_click",
            "right_click",
            "type",
            "key",
            "scroll",
            "click_control",
            "browser",
            "batch",
            "remove",
            "clear"
          ],
          "description": "多光标操作类型：swarm_status/configure/allocate/rebalance/assign 管理无上限光标规模与多服务商配额；group_* 管理编队与策略；cursor_* 细粒度控制单光标；spawn/claim/release/click/type/key/scroll/click_control/browser/batch 执行无焦点多光标并发操作"
        },
        "totalCursors": {
          "type": "integer",
          "minimum": 1,
          "description": "集群目标光标总数（默认 16，无上限，可填 8/16/32/64/128 或任意正整数）"
        },
        "concurrencyLimit": {
          "type": "integer",
          "minimum": 0,
          "description": "batch 并发上限（0 表示不限并发，默认 16）"
        },
        "allocations": {
          "type": "array",
          "description": "多服务商/引擎/模型配额列表，如 [{providerId, providerName, engine, model, count, weight, groupId, role}]",
          "items": {
            "type": "object"
          }
        },
        "strategy": {
          "type": "string",
          "enum": [
            "exact",
            "proportional",
            "even",
            "preserve"
          ],
          "description": "配额分配与重平衡策略：exact 按精确数量、proportional 按权重比例、even 均分、preserve 尽量保留既有绑定"
        },
        "groupId": {
          "type": "string",
          "description": "编队/分组 ID"
        },
        "groupName": {
          "type": "string",
          "description": "编队/分组名称"
        },
        "groupColor": {
          "type": "string",
          "description": "编队颜色（十六进制如 #38BDF8）"
        },
        "groupPolicy": {
          "type": "object",
          "description": "编队策略：{concurrency, leaseMs, speedMultiplier, isolation, targetPool, autoRebalance}"
        },
        "group": {
          "type": "object",
          "description": "group_create/group_update 完整分组对象"
        },
        "agentIds": {
          "type": "array",
          "description": "assign 批量分配时的目标光标 ID 列表，留空作用于全部光标",
          "items": {
            "type": "string"
          }
        },
        "agentId": {
          "type": "string",
          "description": "子 Agent 唯一标识（如 cursor-1、codex-1、claude-ui）"
        },
        "label": {
          "type": "string",
          "description": "光标旁展示的名称徽章"
        },
        "color": {
          "type": "string",
          "description": "光标颜色（如 #38BDF8 / cyan / green），留空按黄金角自动配色"
        },
        "providerId": {
          "type": "string",
          "description": "绑定的服务商 ID（如 openai / anthropic / custom provider id）"
        },
        "providerName": {
          "type": "string",
          "description": "服务商显示名称"
        },
        "engine": {
          "type": "string",
          "description": "负责该光标的引擎标识（如 codex / claude / gemini / agy / custom）"
        },
        "model": {
          "type": "string",
          "description": "负责该光标的模型名称"
        },
        "role": {
          "type": "string",
          "description": "分工角色标签（如 网页采集 / 表格录入 / 代码审查）"
        },
        "priority": {
          "type": "integer",
          "description": "调度优先级（数值越大优先）"
        },
        "paused": {
          "type": "boolean",
          "description": "是否暂停该光标或编队"
        },
        "speed": {
          "type": "number",
          "description": "虚拟光标滑行速度倍率（0.25 ~ 4.0，默认 1.0）"
        },
        "badgeStyle": {
          "type": "string",
          "enum": [
            "pill",
            "compact",
            "dot",
            "hidden"
          ],
          "description": "桌面浮层徽章样式：pill 完整胶囊、compact 紧凑、dot 仅圆点、hidden 隐藏标签"
        },
        "targetPool": {
          "type": "array",
          "description": "该光标允许绑定的窗口标题/标签页白名单池",
          "items": {
            "type": "string"
          }
        },
        "hwnd": {
          "type": "string",
          "description": "目标窗口句柄（Windows HWND 或 Linux X11 Window ID）"
        },
        "windowTitle": {
          "type": "string",
          "description": "目标窗口标题关键词（用于无焦点定位与窗口锁）"
        },
        "tabId": {
          "type": "string",
          "description": "后台浏览器标签页 ID（用于多光标 CDP 分页隔离锁）"
        },
        "x": {
          "type": "number",
          "description": "目标 X 坐标"
        },
        "y": {
          "type": "number",
          "description": "目标 Y 坐标"
        },
        "relative": {
          "type": "boolean",
          "description": "x/y 是否为目标窗口客户区相对坐标，默认 false（屏幕坐标）"
        },
        "button": {
          "type": "string",
          "enum": [
            "left",
            "right"
          ],
          "description": "鼠标按键，默认 left"
        },
        "text": {
          "type": "string",
          "description": "type 动作输入的文本内容"
        },
        "key": {
          "type": "string",
          "description": "key 动作按键名（如 Enter、Tab、Escape、Backspace、ArrowDown）"
        },
        "deltaY": {
          "type": "integer",
          "description": "scroll 垂直滚轮步数（负值向下、正值向上）"
        },
        "controlName": {
          "type": "string",
          "description": "click_control 匹配的 UIA/AX 控件名称"
        },
        "browserAction": {
          "type": "string",
          "description": "action=browser 时的后台 CDP 动作（如 snapshot/click/type/navigate/eval）"
        },
        "selector": {
          "type": "string",
          "description": "action=browser 时的 CSS 选择器"
        },
        "url": {
          "type": "string",
          "description": "action=browser 时的目标 URL"
        },
        "leaseMs": {
          "type": "integer",
          "description": "窗口/标签页租约时长（毫秒），默认 60000"
        },
        "ttlMs": {
          "type": "integer",
          "description": "虚拟光标显示存活时长（毫秒），默认 45000"
        },
        "steps": {
          "type": "array",
          "description": "action=batch 时的并发多 Agent 步骤列表（不同 agentId 真并发执行，同一 agentId 严格 FIFO 保序串行）",
          "items": {
            "type": "object"
          }
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_wake",
    "description": "通过局域网发送 WoL 唤醒包，唤醒支持远程开机的电脑。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "已配置 MAC 地址的主机 ID"
        },
        "mac": {
          "type": "string",
          "description": "目标电脑网卡 MAC 地址，如 AA:BB:CC:DD:EE:FF"
        },
        "broadcast": {
          "type": "string",
          "description": "广播地址，默认 255.255.255.255"
        },
        "port": {
          "type": "integer",
          "description": "UDP 端口，默认 9"
        }
      },
      "additionalProperties": false
    }
  }
];

export const MCP_PC_ACTIONS = Object.freeze({
  "galiais_pc_hosts": "pcHosts",
  "galiais_pc_screenshot": "pcScreenshot",
  "galiais_pc_observe": "pcObserve",
  "galiais_pc_ui_tree": "pcUiTree",
  "galiais_pc_window": "pcWindow",
  "galiais_pc_mouse": "pcMouse",
  "galiais_pc_keyboard": "pcKeyboard",
  "galiais_pc_overlay": "pcOverlay",
  "galiais_pc_multicursor": "pcMultiCursor",
  "galiais_pc_shell": "pcShell",
  "galiais_pc_process": "pcProcess",
  "galiais_pc_system": "pcSystem",
  "galiais_pc_files": "pcFiles",
  "galiais_pc_clipboard": "pcClipboard",
  "galiais_pc_browser": "pcBrowser",
  "galiais_pc_wake": "pcWake"
});
