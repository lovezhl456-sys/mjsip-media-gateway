// 由 scripts.contracts.reference 生成。
export const catalog = {
  "events": {
    "dtmf": "DtmfEvent",
    "error": "ErrorEvent",
    "generation_changed": "GenerationChangedEvent",
    "interrupt": "InterruptEvent",
    "session_started": "SessionStartedEvent",
    "transcript": "TranscriptEvent"
  },
  "actions": [
    "bridge",
    "cancelTransfer",
    "hangup",
    "hold",
    "pausePlayback",
    "play",
    "requestTransfer",
    "resumeCall",
    "resumePlayback",
    "setMute",
    "stop",
    "unbridge"
  ],
  "operations": [
    "disable",
    "draft",
    "publish",
    "report",
    "restore",
    "retry",
    "simulate",
    "validate",
    "version"
  ],
  "commands": {
    "note": "示例编号与时间已经替换。先从同源工作区读取 ticket、通话腿、revision 和 generation，在 target 中把 revision 写为 expectedRevision。使用新 UUID，expiresAt 取当前 Unix 毫秒加 10000。请求头使用 X-Voice-Console: 1、X-Voice-Operation: ticket 和 Content-Type: application/json。相同编号重试须保持整个正文不变。",
    "items": {
      "setMute": {
        "label": "静音与解除",
        "terms": "输入静音 输出静音 静音输入 静音输出 解除静音 取消静音 恢复输入 恢复输出",
        "when": "仅原服务或桥接中可用。先断开 Agent。静音期间不能绑定新 Agent，按键单独处理。",
        "parameters": "direction 选 input 或 output，muted 用 true 或 false。输入指本腿说话，输出指本腿听到的声音。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "setMute",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000,
          "direction": "output",
          "muted": true
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "done",
          "ref": "",
          "error": ""
        }
      },
      "hold": {
        "label": "保持通话",
        "terms": "等待 暂停通话",
        "when": "先解除静音并断开 Agent。已有提示会被撤销。",
        "parameters": "无附加字段。重复保持不会再次换代。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "hold",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "done",
          "ref": "",
          "error": ""
        }
      },
      "resumeCall": {
        "label": "恢复通话",
        "terms": "解除保持 取消保持 回切",
        "when": "仅能解除操作员保持。播放暂停请用继续播放。",
        "parameters": "无附加字段。操作完成后读取新代次。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "resumeCall",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "done",
          "ref": "",
          "error": ""
        }
      },
      "play": {
        "label": "播放提示",
        "terms": "播放音频 播放提示音 排队播放 替换播放 提示音",
        "when": "先解除静音并断开 Agent。只向当前通话腿播放登记的提示。",
        "parameters": "clip 取 workspace.prompts 的 id，direction 固定 output。mode 选 ifIdle、replace 或 enqueue，最多再排三条。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "play",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000,
          "clip": "test",
          "direction": "output",
          "mode": "ifIdle"
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "queued",
          "ref": "00000000-0000-4000-8000-000000000022",
          "error": ""
        }
      },
      "pausePlayback": {
        "label": "暂停播放",
        "terms": "暂停提示音 播放暂停",
        "when": "当前提示正在播放。按已发帧暂停，保留播放游标。",
        "parameters": "playId 取本腿 controls.playId。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "pausePlayback",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000,
          "playId": "00000000-0000-4000-8000-000000000022"
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "done",
          "ref": "00000000-0000-4000-8000-000000000022",
          "error": ""
        }
      },
      "resumePlayback": {
        "label": "继续播放",
        "terms": "恢复播放 续播",
        "when": "该提示已暂停且没有被替换。旧代次的回执不推进游标。",
        "parameters": "playId 取当前暂停的提示编号。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "resumePlayback",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000,
          "playId": "00000000-0000-4000-8000-000000000022"
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "done",
          "ref": "00000000-0000-4000-8000-000000000022",
          "error": ""
        }
      },
      "stop": {
        "label": "停止播放",
        "terms": "停止提示 清空队列",
        "when": "提示仍在播放或暂停。停止后清空等候提示，恢复原语音链。",
        "parameters": "playId 必须与当前提示一致。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "stop",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000,
          "playId": "00000000-0000-4000-8000-000000000022"
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "done",
          "ref": "00000000-0000-4000-8000-000000000022",
          "error": ""
        }
      },
      "requestTransfer": {
        "label": "转接人工",
        "terms": "转接 请求转接 转人工坐席 人工转接",
        "when": "已配置坐席。受理后仍须核对接听和双向首帧。",
        "parameters": "无附加字段。ref 是本次转接编号，不能指定任意号码。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "requestTransfer",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "queued",
          "ref": "00000000-0000-4000-8000-000000000022",
          "error": ""
        }
      },
      "cancelTransfer": {
        "label": "取消转接",
        "terms": "撤销转人工 取消转人工 撤销转接 取消排队",
        "when": "转接已受理且尚未桥接。取消结果需查看轨迹。",
        "parameters": "attemptId 使用当前尝试编号。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "cancelTransfer",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000,
          "attemptId": "00000000-0000-4000-8000-000000000022"
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "cancelling",
          "ref": "00000000-0000-4000-8000-000000000022",
          "error": ""
        }
      },
      "bridge": {
        "label": "桥接两腿",
        "terms": "合并通话 双向通话",
        "when": "同一进程内两个不同的可控腿都已应答，且均未静音。",
        "parameters": "peer 与 target 同结构，分别读取版本。scope 固定 resumeBoth。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "bridge",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000,
          "peer": {
            "callId": "00000000-0000-4000-8000-000000000024",
            "leg": "A",
            "expectedRevision": 1,
            "generation": 2
          },
          "scope": "resumeBoth"
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "done",
          "ref": "00000000-0000-4000-8000-000000000022",
          "error": ""
        }
      },
      "unbridge": {
        "label": "解除桥接",
        "terms": "解桥 结束人工",
        "when": "使用当前桥接编号，按关系类型选择回切去向。",
        "parameters": "bridgeId 必填。手动桥接用 scope=resumeBoth 并提供 peer。坐席桥接用 scope=releaseSeat，无需 peer，返回 cancelling。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "unbridge",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000,
          "bridgeId": "00000000-0000-4000-8000-000000000022",
          "scope": "resumeBoth",
          "peer": {
            "callId": "00000000-0000-4000-8000-000000000024",
            "leg": "A",
            "expectedRevision": 1,
            "generation": 2
          }
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "done",
          "ref": "00000000-0000-4000-8000-000000000022",
          "error": ""
        }
      },
      "hangup": {
        "label": "挂断通话",
        "terms": "挂机 结束通话 双方挂断",
        "when": "当前腿仍可控。等待 BYE 及最终释放后再判断是否结束。",
        "parameters": "scope 选 leg 仅挂本腿，或 all 结束关联双方。",
        "request": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "action": "hangup",
          "target": {
            "callId": "00000000-0000-4000-8000-000000000023",
            "leg": "A",
            "expectedRevision": 2,
            "generation": 3
          },
          "expiresAt": 1893456010000,
          "scope": "leg"
        },
        "success": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "ending",
          "ref": "",
          "error": ""
        }
      }
    },
    "errors": [
      {
        "code": 400,
        "example": "多写未知字段或将布尔值写成字符串",
        "response": {
          "error": "控制参数无效"
        }
      },
      {
        "code": 422,
        "example": "静音缺少 muted 或方向无效",
        "response": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "invalid",
          "ref": "",
          "error": "请核对动作、目标和参数"
        }
      },
      {
        "code": 409,
        "example": "沿用旧代次或旧版本",
        "response": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "rejected",
          "ref": "",
          "error": "通话状态已经变化"
        }
      },
      {
        "code": 500,
        "example": "保持回调失败且已用新代次恢复",
        "response": {
          "commandId": "00000000-0000-4000-8000-000000000021",
          "state": "failed",
          "ref": "",
          "error": "控制失败，已恢复通话，请刷新状态"
        }
      }
    ]
  },
  "routes": [
    {
      "verb": "GET",
      "path": "/healthz",
      "owner": "HealthController",
      "method": "health",
      "params": "",
      "result": "ResponseEntity<Map<String, Object>>",
      "condition": "",
      "summary": "读取网关和各组件就绪状态。UP 返回 200，未就绪返回 503。",
      "group": "就绪状态",
      "access": "本机网关"
    },
    {
      "verb": "GET",
      "path": "/v1/sessions",
      "owner": "SessionController",
      "method": "list",
      "params": "查询 call_id String（可选）",
      "result": "List<SessionSnapshot>",
      "condition": "",
      "summary": "查询会话列表，可按 call_id 精确筛选。没有匹配时返回空数组。",
      "group": "媒体会话",
      "access": "手工 RTP 会话与探针"
    },
    {
      "verb": "POST",
      "path": "/v1/sessions",
      "owner": "SessionController",
      "method": "create",
      "params": "正文 CreateSessionRequest",
      "result": "ResponseEntity<SessionSnapshot>",
      "condition": "",
      "summary": "手工创建 RTP 会话，返回 201 和 Location。同键同参复用，协商冲突返回 409 与 session_parameters_conflict，参数无效返回 400，暂不可用返回 503。",
      "group": "媒体会话",
      "access": "手工 RTP 会话与探针"
    },
    {
      "verb": "DELETE",
      "path": "/v1/sessions/{id}",
      "owner": "SessionController",
      "method": "delete",
      "params": "路径 id String",
      "result": "ResponseEntity<Void>",
      "condition": "",
      "summary": "关闭会话并等待清理。成功返回 204，不存在返回 404，清理超时返回 503 且后台继续释放。",
      "group": "媒体会话",
      "access": "手工 RTP 会话与探针"
    },
    {
      "verb": "GET",
      "path": "/v1/sessions/{id}",
      "owner": "SessionController",
      "method": "get",
      "params": "路径 id String",
      "result": "SessionSnapshot",
      "condition": "",
      "summary": "读取指定会话当前代次、媒体地址和语音状态，找不到时返回 404。",
      "group": "媒体会话",
      "access": "手工 RTP 会话与探针"
    },
    {
      "verb": "POST",
      "path": "/v1/sessions/{id}/interrupt",
      "owner": "SessionController",
      "method": "interrupt",
      "params": "路径 id String · 正文 InterruptRequest（可选）",
      "result": "GenerationChangedEvent",
      "condition": "",
      "summary": "外部打断并清空旧音频。省略代次时自动加一，显式跳代返回 400，不支持外部打断返回 409。成功返回 generation_changed 事件。",
      "group": "媒体会话",
      "access": "手工 RTP 会话与探针"
    },
    {
      "verb": "GET",
      "path": "/v1/sessions/{id}/live-probe",
      "owner": "SessionController",
      "method": "liveProbe",
      "params": "路径 id String",
      "result": "ResponseEntity<List<LiveProbeEvent>>",
      "condition": "",
      "summary": "读取 Live 探针事件。仅接受规则匹配的探针 ID，不存在或不符合约束时返回 404。",
      "group": "媒体会话",
      "access": "手工 RTP 会话与探针"
    },
    {
      "verb": "GET",
      "path": "/v1/sessions/{id}/translation",
      "owner": "SessionController",
      "method": "translation",
      "params": "路径 id String",
      "result": "ResponseEntity<List<TranslationCaption>>",
      "condition": "",
      "summary": "读取翻译探针字幕。仅接受规则匹配的探针 ID，不存在或不符合约束时返回 404。",
      "group": "媒体会话",
      "access": "手工 RTP 会话与探针"
    },
    {
      "verb": "WS",
      "path": "/v1/sessions/*/media",
      "owner": "WebSocketConfiguration",
      "method": "registerWebSocketHandlers",
      "params": "",
      "result": "WebSocket",
      "condition": "",
      "summary": "绑定单个 Agent。星号为会话 ID，使用 JSON 控制消息和带有 28 字节头的二进制 PCM 帧。",
      "group": "媒体会话",
      "access": "每通至多一个 Agent"
    },
    {
      "verb": "WS",
      "path": "/v1/voice-test/ws",
      "owner": "VoiceTestSocket",
      "method": "registerWebSocketHandlers",
      "params": "",
      "result": "WebSocket",
      "condition": "@ConditionalOnProperty(name = \"gateway.voice-test.enabled\", havingValue = \"true\")",
      "summary": "网页语音拨测，使用 voice-test.v1 子协议。在同一连接中传输信令和 G.711 音频。",
      "group": "网页拨测",
      "access": "须启用网页语音测试"
    },
    {
      "verb": "POST",
      "path": "/v1/operations/command",
      "owner": "OperationsController",
      "method": "execute",
      "params": "正文 CallDesk.Command",
      "result": "CallDesk.Result",
      "condition": "",
      "summary": "操作通话腿。仅接受本机同源 JSON 和 X-Voice-Operation 操作票。正文最多 8192 字节。成功返回 200，票失效返回 403，状态冲突返回 409，参数不合法返回 422，意外执行错误返回 500。",
      "group": "通话控制",
      "access": "本机控制台和已启用的追踪"
    },
    {
      "verb": "POST",
      "path": "/v1/operations/policy",
      "owner": "OperationsController",
      "method": "execute",
      "params": "正文 BufferPolicies.Change",
      "result": "已保存的线路策略",
      "condition": "",
      "summary": "更新缓冲与媒体策略。仅接受本机同源 JSON 和 X-Voice-Operation 操作票。正文最多 8192 字节。成功返回 200，票失效返回 403，状态冲突返回 409，参数不合法返回 422，意外执行错误返回 500。",
      "group": "通话控制",
      "access": "本机控制台和已启用的追踪"
    },
    {
      "verb": "POST",
      "path": "/v1/operations/rtc",
      "owner": "OperationsController",
      "method": "execute",
      "params": "正文 RtcProbe.Request",
      "result": "自检会话结果",
      "condition": "",
      "summary": "网页媒体自检，须启用拨测。仅接受本机同源 JSON 和 X-Voice-Operation 操作票。正文最多 8192 字节。成功返回 200，票失效返回 403，状态冲突返回 409，参数不合法返回 422，意外执行错误返回 500。",
      "group": "通话控制",
      "access": "本机控制台和已启用的追踪"
    },
    {
      "verb": "GET",
      "path": "/v1/operations/trace",
      "owner": "OperationsController",
      "method": "trace",
      "params": "查询 id String",
      "result": "ResponseEntity<Object>",
      "condition": "",
      "summary": "按脱敏根 ID 读取本次进程或归档的逐腿信令、桥接步骤和媒体事件。未找到返回 404。",
      "group": "通话控制",
      "access": "本机控制台和已启用的追踪"
    },
    {
      "verb": "GET",
      "path": "/v1/operations/workspace",
      "owner": "OperationsController",
      "method": "workspace",
      "params": "",
      "result": "ResponseEntity<Object>",
      "condition": "",
      "summary": "读取可操作的通话腿、策略和临时操作票。仅限本机控制台，未开放时返回 404。",
      "group": "通话控制",
      "access": "本机控制台和已启用的追踪"
    },
    {
      "verb": "GET",
      "path": "/v1/playbooks/workspace",
      "owner": "PlaybookController",
      "method": "workspace",
      "params": "",
      "result": "ResponseEntity<Object>",
      "condition": "",
      "summary": "读取分机、草稿、已发布版本和操作票。未启用返回 404，存储不可用返回 503。",
      "group": "业务剧本",
      "access": "本机控制台和已启用的剧本库"
    },
    {
      "verb": "POST",
      "path": "/v1/playbooks/{operation}",
      "owner": "PlaybookController",
      "method": "execute",
      "params": "路径 operation String · 正文 JSON 对象",
      "result": "按剧本动作返回结果",
      "condition": "",
      "summary": "校验、演练、发布和回退。用本机同源 JSON 和 X-Voice-Playbook 操作票提交指定剧本动作。正文上限 256 KiB。版本冲突返回 409，参数不合法返回 422。",
      "group": "业务剧本",
      "access": "本机控制台和已启用的剧本库"
    },
    {
      "verb": "GET",
      "path": "/v1/diagnostics/calls",
      "owner": "DiagnosticController",
      "method": "history",
      "params": "查询 limit int（可选） 默认 32 · 查询 offset int（可选） 默认 0",
      "result": "ResponseEntity<Object>",
      "condition": "",
      "summary": "分页读取通话，limit 为 1 到 50，offset 为 0 到 1000000。越界返回 400，读槽满返回 429，存储失败返回 503。",
      "group": "运行诊断",
      "access": "本机控制台和受管诊断"
    },
    {
      "verb": "GET",
      "path": "/v1/diagnostics/calls/{id}",
      "owner": "DiagnosticController",
      "method": "detail",
      "params": "路径 id String",
      "result": "ResponseEntity<Object>",
      "condition": "",
      "summary": "按诊断 ID 读取单通记录，先查在途再查存储。未找到返回 404，繁忙返回 429，存储失败返回 503。",
      "group": "运行诊断",
      "access": "本机控制台和受管诊断"
    },
    {
      "verb": "GET",
      "path": "/v1/diagnostics/live",
      "owner": "DiagnosticController",
      "method": "live",
      "params": "",
      "result": "ResponseEntity<Object>",
      "condition": "",
      "summary": "读取当前接听状态和在途通话摘要。诊断未开放时返回 404。",
      "group": "运行诊断",
      "access": "本机控制台和受管诊断"
    },
    {
      "verb": "GET",
      "path": "/v1/diagnostics/recording/{id}.wav",
      "owner": "DiagnosticController",
      "method": "recording",
      "params": "路径 id String",
      "result": "ResponseEntity<byte[]>",
      "condition": "",
      "summary": "读取检查通话的 WAV 音频。仅对允许回放的检查记录提供，未找到返回 404，读槽满返回 429。",
      "group": "运行诊断",
      "access": "本机控制台和受管诊断"
    },
    {
      "verb": "GET",
      "path": "/v1/diagnostics/runtime",
      "owner": "DiagnosticController",
      "method": "runtime",
      "params": "",
      "result": "ResponseEntity<Object>",
      "condition": "",
      "summary": "供管理页核对运行进程，不枚举在途来电、请求或转写。",
      "group": "运行诊断",
      "access": "本机控制台和受管诊断"
    },
    {
      "verb": "POST",
      "path": "/direct/help/{action}",
      "owner": "BrowserSip",
      "method": "assist",
      "params": "头 Authorization String · 路径 action String · 查询 after String（可选） · 查询 reservation String（可选） · 查询 instance String（可选）",
      "result": "Object",
      "condition": "@ConditionalOnProperty(name = \"gateway.direct.enabled\", havingValue = \"true\")",
      "summary": "用当前通话授权查询状态、加入或离开协助，受保护坐席可处理预约和恢复。可按 after 等待状态变化。",
      "group": "浏览器直连",
      "access": "直连模式和指定来源"
    },
    {
      "verb": "WS",
      "path": "/direct/sip",
      "owner": "BrowserSip",
      "method": "registerWebSocketHandlers",
      "params": "",
      "result": "WebSocket",
      "condition": "@ConditionalOnProperty(name = \"gateway.direct.enabled\", havingValue = \"true\")",
      "summary": "浏览器直连 SIP，协商 sip 子协议。两个地址进入同一处理器，来源须在配置名单中。",
      "group": "浏览器直连",
      "access": "直连模式和指定来源"
    },
    {
      "verb": "GET",
      "path": "/direct/status",
      "owner": "BrowserSip",
      "method": "status",
      "params": "",
      "result": "Map<String, Object>",
      "condition": "@ConditionalOnProperty(name = \"gateway.direct.enabled\", havingValue = \"true\")",
      "summary": "读取直连服务能力与坐席状态。仅在启用直连时注册。",
      "group": "浏览器直连",
      "access": "直连模式和指定来源"
    },
    {
      "verb": "WS",
      "path": "/mjsip-call-test/sip",
      "owner": "BrowserSip",
      "method": "registerWebSocketHandlers",
      "params": "",
      "result": "WebSocket",
      "condition": "@ConditionalOnProperty(name = \"gateway.direct.enabled\", havingValue = \"true\")",
      "summary": "浏览器直连 SIP，协商 sip 子协议。两个地址进入同一处理器，来源须在配置名单中。",
      "group": "浏览器直连",
      "access": "直连模式和指定来源"
    },
    {
      "verb": "POST",
      "path": "/direct/ice",
      "owner": "DirectProbeAccess",
      "method": "ice",
      "params": "",
      "result": "ResponseEntity<?>",
      "condition": "@ConditionalOnProperty(name = \"gateway.direct.enabled\", havingValue = \"true\")",
      "summary": "请求当前浏览器 ICE 配置。要求已允许的本机来源和 X-Voice-ICE 标记，条件不符返回 403。",
      "group": "浏览器直连",
      "access": "直连模式和探针条件"
    },
    {
      "verb": "GET",
      "path": "/direct/probes/{id}/{kind}",
      "owner": "DirectProbeAccess",
      "method": "probe",
      "params": "路径 id String · 路径 kind String",
      "result": "ResponseEntity<?>",
      "condition": "@ConditionalOnProperty(name = \"gateway.direct.enabled\", havingValue = \"true\")",
      "summary": "读取当前直连 WebRTC 探针的 translation 或 live-probe 信息。会话已变或标识无效返回 404。",
      "group": "浏览器直连",
      "access": "直连模式和探针条件"
    },
    {
      "verb": "POST",
      "path": "/v1/direct/calls",
      "owner": "CallControl",
      "method": "dial",
      "params": "头 Authorization String · 正文 Dial",
      "result": "View",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "从登记路由发起直连呼叫。返回任务状态，线路或目标未登记返回 404。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    },
    {
      "verb": "DELETE",
      "path": "/v1/direct/calls/{id}",
      "owner": "CallControl",
      "method": "cancel",
      "params": "头 Authorization String · 路径 id String",
      "result": "View",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "请求取消直连呼叫任务。返回任务视图，最终状态可按同一 ID 查询。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    },
    {
      "verb": "GET",
      "path": "/v1/direct/calls/{id}",
      "owner": "CallControl",
      "method": "get",
      "params": "头 Authorization String · 路径 id String",
      "result": "View",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "获取任务的目标、发起会话、通话腿、当前状态和原因。未知任务返回 404。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    },
    {
      "verb": "GET",
      "path": "/v1/direct/seats/{seat}",
      "owner": "CallControl",
      "method": "waiting",
      "params": "头 Authorization String · 路径 seat String",
      "result": "Waiting",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "使用坐席授权查询下一次来电、排队数量与忙闲状态，授权不符返回 403。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    },
    {
      "verb": "GET",
      "path": "/v1/direct/seats/{seat}/next",
      "owner": "CallControl",
      "method": "incoming",
      "params": "头 Authorization String · 路径 seat String",
      "result": "Object",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "查询下一次来电。队列空且坐席空闲时等待变更，已有来电或忙线时直接返回当前视图。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    },
    {
      "verb": "POST",
      "path": "/v1/direct/seats/{seat}/{id}/abandon",
      "owner": "CallControl",
      "method": "abandon",
      "params": "头 Authorization String · 头 X-Direct-Pickup String · 路径 seat String · 路径 id String",
      "result": "void",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "放弃未完成的接听预约。需同时提供坐席授权和本次接听票。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    },
    {
      "verb": "POST",
      "path": "/v1/direct/seats/{seat}/{id}/accept",
      "owner": "CallControl",
      "method": "accept",
      "params": "头 Authorization String · 路径 seat String · 路径 id String",
      "result": "Object",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "领取当前排队任务，返回本次接听凭据或配对接听信息。已被其他坐席领取时返回 409。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    },
    {
      "verb": "POST",
      "path": "/v1/direct/seats/{seat}/{id}/reject",
      "owner": "CallControl",
      "method": "reject",
      "params": "头 Authorization String · 路径 seat String · 路径 id String",
      "result": "void",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "拒绝队首的指定来电。队列已变化返回 409，其他可用坐席仍可继续接听。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    },
    {
      "verb": "POST",
      "path": "/v1/direct/sessions/{id}/hold",
      "owner": "CallControl",
      "method": "hold",
      "params": "头 Authorization String · 路径 id String",
      "result": "Map<String, Object>",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "使用管理授权保持指定会话。返回 held 和当前音频代次。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    },
    {
      "verb": "POST",
      "path": "/v1/direct/sessions/{id}/resume",
      "owner": "CallControl",
      "method": "resume",
      "params": "头 Authorization String · 路径 id String",
      "result": "Map<String, Object>",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "恢复由当前控制器保持的会话。成功返回 active 和当前音频代次，状态不匹配返回 409。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    },
    {
      "verb": "POST",
      "path": "/v1/direct/sessions/{id}/transfer",
      "owner": "CallControl",
      "method": "transfer",
      "params": "头 Authorization String · 路径 id String · 正文 Dial",
      "result": "View",
      "condition": "@ConditionalOnProperty(prefix = \"gateway.direct\", name = {\"enabled\", \"control-enabled\"}, havingValue = \"true\")",
      "summary": "从已有会话转给指定目标。网关选择已配置的桥接线路，返回可持续查询的任务。",
      "group": "直连与坐席",
      "access": "直连呼控模式与对应角色授权"
    }
  ],
  "schemas": {
    "SessionController.CreateSessionRequest": "id String · call_id String · remote_rtp_address String（必填） · codec String · model_sample_rate Integer · telephone_event_payload_type Integer",
    "SessionController.InterruptRequest": "generation Long · reason String",
    "SessionSnapshot": "id String · call_id String · called_number String · state String · codec String · local_rtp_address String · remote_rtp_address String · model_sample_rate int · generation long · media_client_attached boolean · speech_status SpeechStatus · created_at Instant",
    "SpeechStatus": "state State · reason String",
    "SpeechBackend.TranslationCaption": "kind String · sourceTurn String · runId String · text String · complete boolean",
    "SpeechBackend.LiveProbeEvent": "sequence long · kind String · delegationId String · atMillis long",
    "CallDesk.Command": "commandId String · action String · target Target · expiresAt Long · clip String · mode String · playId String · direction String · muted Boolean · attemptId String · peer Target · bridgeId String · scope String",
    "CallDesk.Target": "callId String · leg String · expectedRevision long（必填） · generation long",
    "CallDesk.Result": "commandId String · state String · ref String · error String",
    "CallDesk.Line": "callId String · leg String · attemptId String · controls GatewaySession.Controls · audio Map<String, Long> · acoustic Map<String, Long> · audioAt long · acousticAt long · audioStatus String · acousticStatus String",
    "GatewaySession.Controls": "revision long · generation long · mode String · bridgeId String · muteInput boolean · muteOutput boolean · playId String · clip String · positionMs int · paused boolean · waiting int · received long",
    "BufferPolicies.Change": "revision long · choice Choice",
    "BufferPolicies.Choice": "route String · transport String · profile String · value Integer · settings MediaPolicy",
    "MediaPolicy": "pacing String · codecs String · frontend String",
    "BufferPolicies.Effective": "route String · transport String · profile String · source String · requested int · spanMs int · frames int · capacity int · packetMs int · global int · revision long · settings MediaPolicy · effective MediaPolicy",
    "RtcProbe.Request": "action String · id String · sdp String",
    "TraceHub.Trace": "head Head · events List<Event>",
    "TraceHub.Head": "id String · instance String · started long · legs List<Branch> · count long · lost long · state String",
    "TraceHub.Branch": "leg String · attempt String · transport String · live boolean · journal String",
    "TraceHub.Event": "seq long · ms long · leg String · kind String · state String · ref String · fields Map<String, Object> · repeat int · lastMs long",
    "CallControl.Dial": "target String · route String",
    "CallControl.View": "id String · target String · origin String · leg String · state String · reason String",
    "CallControl.Waiting": "next String · count int · busy boolean",
    "CallControl.Claim": "ticket String",
    "CallControl.PairedClaim": "ticket String · backupTicket String · partnerPort int · partnerInstance String",
    "Rehearsal.Step": "type String · value String · reference long",
    "Rehearsal.View": "scene String · ended boolean · now long · remaining long · prompt long · readyToConfirm boolean · transaction String · fields Map<String, String> · events List<Event> · lines List<Line> · waiting List<Waiting>",
    "DtmfEvent": "session_id String · generation long · digit String · duration_ms int",
    "ErrorEvent": "error String",
    "GenerationChangedEvent": "session_id String · generation long · reason String",
    "InterruptEvent": "generation long · reason String",
    "SessionStartedEvent": "session_id String · generation long",
    "TranscriptEvent": "session_id String · generation long · text String · sessionId String"
  }
}
