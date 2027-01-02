# 语音中控接口参考

共 35 个 HTTP 动词与路径组合、4 个 WebSocket 地址。这里列出网关源码声明的入口。注册条件和访问要求决定实际可用范围。不含 Actuator、静态文件、反向代理别名、推理服务和厂商接口。

[快速上手](../guides/quickstart.md) · [会话与音频合同](../../CONTRACT.md) · [机器可读索引](api.json)

由 `python3.12 -B -m scripts.contracts.reference --write` 生成。路径、签名、条件、字段和动作来自 Java 源码。语义与典型错误来自处理方法的 Javadoc，分组和动态 JSON 正文由生成器补充。参数中没标可选的值按 Spring 绑定要求提供。记录字段列出声明类型，具体必填规则取决于操作。响应的可选字段可能省略。本页不枚举动态 Map 中的每一个键。

## 就绪状态

### `GET /healthz`

读取网关和各组件就绪状态。UP 返回 200，未就绪返回 503。

- 适用范围　本机网关 · [场景说明](../deployment/README.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`ResponseEntity<Map<String, Object>>`
- 处理方法　[`HealthController.health`](../../src/main/java/com/remond/speechgateway/web/HealthController.java#L22)

## 媒体会话

### `GET /v1/sessions`

查询会话列表，可按 call_id 精确筛选。没有匹配时返回空数组。

- 适用范围　手工 RTP 会话与探针 · [场景说明](../../CONTRACT.md)
- 绑定参数　`查询 call_id String（可选）`
- 返回值　`List<SessionSnapshot>`
- 处理方法　[`SessionController.list`](../../src/main/java/com/remond/speechgateway/web/SessionController.java#L40)

### `POST /v1/sessions`

手工创建 RTP 会话，返回 201 和 Location。同键同参复用，协商冲突返回 409 与 session_parameters_conflict，参数无效返回 400，暂不可用返回 503。

- 适用范围　手工 RTP 会话与探针 · [场景说明](../../CONTRACT.md)
- 绑定参数　`正文 CreateSessionRequest`
- 返回值　`ResponseEntity<SessionSnapshot>`
- 处理方法　[`SessionController.create`](../../src/main/java/com/remond/speechgateway/web/SessionController.java#L46)

### `DELETE /v1/sessions/{id}`

关闭会话并等待清理。成功返回 204，不存在返回 404，清理超时返回 503 且后台继续释放。

- 适用范围　手工 RTP 会话与探针 · [场景说明](../../CONTRACT.md)
- 绑定参数　`路径 id String`
- 返回值　`ResponseEntity<Void>`
- 处理方法　[`SessionController.delete`](../../src/main/java/com/remond/speechgateway/web/SessionController.java#L87)

### `GET /v1/sessions/{id}`

读取指定会话当前代次、媒体地址和语音状态，找不到时返回 404。

- 适用范围　手工 RTP 会话与探针 · [场景说明](../../CONTRACT.md)
- 绑定参数　`路径 id String`
- 返回值　`SessionSnapshot`
- 处理方法　[`SessionController.get`](../../src/main/java/com/remond/speechgateway/web/SessionController.java#L61)

### `POST /v1/sessions/{id}/interrupt`

外部打断并清空旧音频。省略代次时自动加一，显式跳代返回 400，不支持外部打断返回 409。成功返回 generation_changed 事件。

- 适用范围　手工 RTP 会话与探针 · [场景说明](../../CONTRACT.md)
- 绑定参数　`路径 id String · 正文 InterruptRequest（可选）`
- 返回值　`GenerationChangedEvent`
- 处理方法　[`SessionController.interrupt`](../../src/main/java/com/remond/speechgateway/web/SessionController.java#L93)

### `GET /v1/sessions/{id}/live-probe`

读取 Live 探针事件。仅接受规则匹配的探针 ID，不存在或不符合约束时返回 404。

- 适用范围　手工 RTP 会话与探针 · [场景说明](../../CONTRACT.md)
- 绑定参数　`路径 id String`
- 返回值　`ResponseEntity<List<LiveProbeEvent>>`
- 处理方法　[`SessionController.liveProbe`](../../src/main/java/com/remond/speechgateway/web/SessionController.java#L77)

### `GET /v1/sessions/{id}/translation`

读取翻译探针字幕。仅接受规则匹配的探针 ID，不存在或不符合约束时返回 404。

- 适用范围　手工 RTP 会话与探针 · [场景说明](../../CONTRACT.md)
- 绑定参数　`路径 id String`
- 返回值　`ResponseEntity<List<TranslationCaption>>`
- 处理方法　[`SessionController.translation`](../../src/main/java/com/remond/speechgateway/web/SessionController.java#L67)

### `WS /v1/sessions/*/media`

绑定单个 Agent。星号为会话 ID，使用 JSON 控制消息和带有 28 字节头的二进制 PCM 帧。

- 适用范围　每通至多一个 Agent · [场景说明](../../CONTRACT.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`WebSocket`
- 处理方法　[`WebSocketConfiguration.registerWebSocketHandlers`](../../src/main/java/com/remond/speechgateway/web/WebSocketConfiguration.java#L21)

## 网页拨测

### `WS /v1/voice-test/ws`

网页语音拨测，使用 voice-test.v1 子协议。在同一连接中传输信令和 G.711 音频。

- 适用范围　须启用网页语音测试 · [场景说明](../deployment/voice-test.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`WebSocket`
- 处理方法　[`VoiceTestSocket.registerWebSocketHandlers`](../../src/main/java/com/remond/speechgateway/voicetest/VoiceTestSocket.java#L51)
- 注册条件　`@ConditionalOnProperty(name = "gateway.voice-test.enabled", havingValue = "true")`

## 通话控制

### `POST /v1/operations/command`

操作通话腿。仅接受本机同源 JSON 和 X-Voice-Operation 操作票。正文最多 8192 字节。成功返回 200，票失效返回 403，状态冲突返回 409，参数不合法返回 422，意外执行错误返回 500。

- 适用范围　本机控制台和已启用的追踪 · [场景说明](../operations.md)
- 绑定参数　`正文 CallDesk.Command`
- 返回值　`CallDesk.Result`
- 处理方法　[`OperationsController.execute`](../../src/main/java/com/remond/speechgateway/web/OperationsController.java#L75)

### `POST /v1/operations/policy`

更新缓冲与媒体策略。仅接受本机同源 JSON 和 X-Voice-Operation 操作票。正文最多 8192 字节。成功返回 200，票失效返回 403，状态冲突返回 409，参数不合法返回 422，意外执行错误返回 500。

- 适用范围　本机控制台和已启用的追踪 · [场景说明](../operations.md)
- 绑定参数　`正文 BufferPolicies.Change`
- 返回值　`已保存的线路策略`
- 处理方法　[`OperationsController.execute`](../../src/main/java/com/remond/speechgateway/web/OperationsController.java#L75)

### `POST /v1/operations/rtc`

网页媒体自检，须启用拨测。仅接受本机同源 JSON 和 X-Voice-Operation 操作票。正文最多 8192 字节。成功返回 200，票失效返回 403，状态冲突返回 409，参数不合法返回 422，意外执行错误返回 500。

- 适用范围　本机控制台和已启用的追踪 · [场景说明](../operations.md)
- 绑定参数　`正文 RtcProbe.Request`
- 返回值　`自检会话结果`
- 处理方法　[`OperationsController.execute`](../../src/main/java/com/remond/speechgateway/web/OperationsController.java#L75)

### `GET /v1/operations/trace`

按脱敏根 ID 读取本次进程或归档的逐腿信令、桥接步骤和媒体事件。未找到返回 404。

- 适用范围　本机控制台和已启用的追踪 · [场景说明](../operations.md)
- 绑定参数　`查询 id String`
- 返回值　`ResponseEntity<Object>`
- 处理方法　[`OperationsController.trace`](../../src/main/java/com/remond/speechgateway/web/OperationsController.java#L67)

### `GET /v1/operations/workspace`

读取可操作的通话腿、策略和临时操作票。仅限本机控制台，未开放时返回 404。

- 适用范围　本机控制台和已启用的追踪 · [场景说明](../operations.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`ResponseEntity<Object>`
- 处理方法　[`OperationsController.workspace`](../../src/main/java/com/remond/speechgateway/web/OperationsController.java#L54)

## 业务剧本

### `GET /v1/playbooks/workspace`

读取分机、草稿、已发布版本和操作票。未启用返回 404，存储不可用返回 503。

- 适用范围　本机控制台和已启用的剧本库 · [场景说明](../playbooks.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`ResponseEntity<Object>`
- 处理方法　[`PlaybookController.workspace`](../../src/main/java/com/remond/speechgateway/web/PlaybookController.java#L61)

### `POST /v1/playbooks/{operation}`

校验、演练、发布和回退。用本机同源 JSON 和 X-Voice-Playbook 操作票提交指定剧本动作。正文上限 256 KiB。版本冲突返回 409，参数不合法返回 422。

- 适用范围　本机控制台和已启用的剧本库 · [场景说明](../playbooks.md)
- 绑定参数　`路径 operation String · 正文 JSON 对象`
- 返回值　`按剧本动作返回结果`
- 处理方法　[`PlaybookController.execute`](../../src/main/java/com/remond/speechgateway/web/PlaybookController.java#L91)

## 运行诊断

### `GET /v1/diagnostics/calls`

分页读取通话，limit 为 1 到 50，offset 为 0 到 1000000。越界返回 400，读槽满返回 429，存储失败返回 503。

- 适用范围　本机控制台和受管诊断 · [场景说明](../deployment/diagnostics.md)
- 绑定参数　`查询 limit int（可选） 默认 32 · 查询 offset int（可选） 默认 0`
- 返回值　`ResponseEntity<Object>`
- 处理方法　[`DiagnosticController.history`](../../src/main/java/com/remond/speechgateway/diagnostics/DiagnosticController.java#L74)

### `GET /v1/diagnostics/calls/{id}`

按诊断 ID 读取单通记录，先查在途再查存储。未找到返回 404，繁忙返回 429，存储失败返回 503。

- 适用范围　本机控制台和受管诊断 · [场景说明](../deployment/diagnostics.md)
- 绑定参数　`路径 id String`
- 返回值　`ResponseEntity<Object>`
- 处理方法　[`DiagnosticController.detail`](../../src/main/java/com/remond/speechgateway/diagnostics/DiagnosticController.java#L94)

### `GET /v1/diagnostics/live`

读取当前接听状态和在途通话摘要。诊断未开放时返回 404。

- 适用范围　本机控制台和受管诊断 · [场景说明](../deployment/diagnostics.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`ResponseEntity<Object>`
- 处理方法　[`DiagnosticController.live`](../../src/main/java/com/remond/speechgateway/diagnostics/DiagnosticController.java#L67)

### `GET /v1/diagnostics/recording/{id}.wav`

读取检查通话的 WAV 音频。仅对允许回放的检查记录提供，未找到返回 404，读槽满返回 429。

- 适用范围　本机控制台和受管诊断 · [场景说明](../deployment/diagnostics.md)
- 绑定参数　`路径 id String`
- 返回值　`ResponseEntity<byte[]>`
- 处理方法　[`DiagnosticController.recording`](../../src/main/java/com/remond/speechgateway/diagnostics/DiagnosticController.java#L106)

### `GET /v1/diagnostics/runtime`

供管理页核对运行进程，不枚举在途来电、请求或转写。

- 适用范围　本机控制台和受管诊断 · [场景说明](../deployment/diagnostics.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`ResponseEntity<Object>`
- 处理方法　[`DiagnosticController.runtime`](../../src/main/java/com/remond/speechgateway/diagnostics/DiagnosticController.java#L57)

## 浏览器直连

### `POST /direct/help/{action}`

用当前通话授权查询状态、加入或离开协助，受保护坐席可处理预约和恢复。可按 after 等待状态变化。

- 适用范围　直连模式和指定来源 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 路径 action String · 查询 after String（可选） · 查询 reservation String（可选） · 查询 instance String（可选）`
- 返回值　`Object`
- 处理方法　[`BrowserSip.assist`](../../src/main/java/com/remond/speechgateway/direct/BrowserSip.java#L109)
- 注册条件　`@ConditionalOnProperty(name = "gateway.direct.enabled", havingValue = "true")`

### `WS /direct/sip`

浏览器直连 SIP，协商 sip 子协议。两个地址进入同一处理器，来源须在配置名单中。

- 适用范围　直连模式和指定来源 · [场景说明](../direct-local.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`WebSocket`
- 处理方法　[`BrowserSip.registerWebSocketHandlers`](../../src/main/java/com/remond/speechgateway/direct/BrowserSip.java#L69)
- 注册条件　`@ConditionalOnProperty(name = "gateway.direct.enabled", havingValue = "true")`

### `GET /direct/status`

读取直连服务能力与坐席状态。仅在启用直连时注册。

- 适用范围　直连模式和指定来源 · [场景说明](../direct-local.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`Map<String, Object>`
- 处理方法　[`BrowserSip.status`](../../src/main/java/com/remond/speechgateway/direct/BrowserSip.java#L75)
- 注册条件　`@ConditionalOnProperty(name = "gateway.direct.enabled", havingValue = "true")`

### `WS /mjsip-call-test/sip`

浏览器直连 SIP，协商 sip 子协议。两个地址进入同一处理器，来源须在配置名单中。

- 适用范围　直连模式和指定来源 · [场景说明](../direct-local.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`WebSocket`
- 处理方法　[`BrowserSip.registerWebSocketHandlers`](../../src/main/java/com/remond/speechgateway/direct/BrowserSip.java#L69)
- 注册条件　`@ConditionalOnProperty(name = "gateway.direct.enabled", havingValue = "true")`

### `POST /direct/ice`

请求当前浏览器 ICE 配置。要求已允许的本机来源和 X-Voice-ICE 标记，条件不符返回 403。

- 适用范围　直连模式和探针条件 · [场景说明](../direct-local.md)
- 绑定参数　无额外声明的绑定参数
- 返回值　`ResponseEntity<?>`
- 处理方法　[`DirectProbeAccess.ice`](../../src/main/java/com/remond/speechgateway/direct/DirectProbeAccess.java#L46)
- 注册条件　`@ConditionalOnProperty(name = "gateway.direct.enabled", havingValue = "true")`

### `GET /direct/probes/{id}/{kind}`

读取当前直连 WebRTC 探针的 translation 或 live-probe 信息。会话已变或标识无效返回 404。

- 适用范围　直连模式和探针条件 · [场景说明](../direct-local.md)
- 绑定参数　`路径 id String · 路径 kind String`
- 返回值　`ResponseEntity<?>`
- 处理方法　[`DirectProbeAccess.probe`](../../src/main/java/com/remond/speechgateway/direct/DirectProbeAccess.java#L56)
- 注册条件　`@ConditionalOnProperty(name = "gateway.direct.enabled", havingValue = "true")`

## 直连与坐席

### `POST /v1/direct/calls`

从登记路由发起直连呼叫。返回任务状态，线路或目标未登记返回 404。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 正文 Dial`
- 返回值　`View`
- 处理方法　[`CallControl.dial`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L164)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

### `DELETE /v1/direct/calls/{id}`

请求取消直连呼叫任务。返回任务视图，最终状态可按同一 ID 查询。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 路径 id String`
- 返回值　`View`
- 处理方法　[`CallControl.cancel`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L249)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

### `GET /v1/direct/calls/{id}`

获取任务的目标、发起会话、通话腿、当前状态和原因。未知任务返回 404。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 路径 id String`
- 返回值　`View`
- 处理方法　[`CallControl.get`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L239)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

### `GET /v1/direct/seats/{seat}`

使用坐席授权查询下一次来电、排队数量与忙闲状态，授权不符返回 403。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 路径 seat String`
- 返回值　`Waiting`
- 处理方法　[`CallControl.waiting`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L319)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

### `GET /v1/direct/seats/{seat}/next`

查询下一次来电。队列空且坐席空闲时等待变更，已有来电或忙线时直接返回当前视图。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 路径 seat String`
- 返回值　`Object`
- 处理方法　[`CallControl.incoming`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L327)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

### `POST /v1/direct/seats/{seat}/{id}/abandon`

放弃未完成的接听预约。需同时提供坐席授权和本次接听票。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 头 X-Direct-Pickup String · 路径 seat String · 路径 id String`
- 返回值　`void`
- 处理方法　[`CallControl.abandon`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L394)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

### `POST /v1/direct/seats/{seat}/{id}/accept`

领取当前排队任务，返回本次接听凭据或配对接听信息。已被其他坐席领取时返回 409。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 路径 seat String · 路径 id String`
- 返回值　`Object`
- 处理方法　[`CallControl.accept`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L367)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

### `POST /v1/direct/seats/{seat}/{id}/reject`

拒绝队首的指定来电。队列已变化返回 409，其他可用坐席仍可继续接听。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 路径 seat String · 路径 id String`
- 返回值　`void`
- 处理方法　[`CallControl.reject`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L404)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

### `POST /v1/direct/sessions/{id}/hold`

使用管理授权保持指定会话。返回 held 和当前音频代次。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 路径 id String`
- 返回值　`Map<String, Object>`
- 处理方法　[`CallControl.hold`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L133)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

### `POST /v1/direct/sessions/{id}/resume`

恢复由当前控制器保持的会话。成功返回 active 和当前音频代次，状态不匹配返回 409。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 路径 id String`
- 返回值　`Map<String, Object>`
- 处理方法　[`CallControl.resume`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L149)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

### `POST /v1/direct/sessions/{id}/transfer`

从已有会话转给指定目标。网关选择已配置的桥接线路，返回可持续查询的任务。

- 适用范围　直连呼控模式与对应角色授权 · [场景说明](../direct-local.md)
- 绑定参数　`头 Authorization String · 路径 id String · 正文 Dial`
- 返回值　`View`
- 处理方法　[`CallControl.transfer`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L172)
- 注册条件　`@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")`

## 动作与事件

### 通话控制

示例编号与时间已经替换。先从同源工作区读取 ticket、通话腿、revision 和 generation，在 target 中把 revision 写为 expectedRevision。使用新 UUID，expiresAt 取当前 Unix 毫秒加 10000。请求头使用 X-Voice-Console: 1、X-Voice-Operation: ticket 和 Content-Type: application/json。相同编号重试须保持整个正文不变。

#### 静音与解除 `setMute`

仅原服务或桥接中可用。先断开 Agent。静音期间不能绑定新 Agent，按键单独处理。

direction 选 input 或 output，muted 用 true 或 false。输入指本腿说话，输出指本腿听到的声音。

提交请求

```json
{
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
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "done", "ref": "", "error": ""}
```

#### 保持通话 `hold`

先解除静音并断开 Agent。已有提示会被撤销。

无附加字段。重复保持不会再次换代。

提交请求

```json
{
  "commandId": "00000000-0000-4000-8000-000000000021",
  "action": "hold",
  "target": {
    "callId": "00000000-0000-4000-8000-000000000023",
    "leg": "A",
    "expectedRevision": 2,
    "generation": 3
  },
  "expiresAt": 1893456010000
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "done", "ref": "", "error": ""}
```

#### 恢复通话 `resumeCall`

仅能解除操作员保持。播放暂停请用继续播放。

无附加字段。操作完成后读取新代次。

提交请求

```json
{
  "commandId": "00000000-0000-4000-8000-000000000021",
  "action": "resumeCall",
  "target": {
    "callId": "00000000-0000-4000-8000-000000000023",
    "leg": "A",
    "expectedRevision": 2,
    "generation": 3
  },
  "expiresAt": 1893456010000
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "done", "ref": "", "error": ""}
```

#### 播放提示 `play`

先解除静音并断开 Agent。只向当前通话腿播放登记的提示。

clip 取 workspace.prompts 的 id，direction 固定 output。mode 选 ifIdle、replace 或 enqueue，最多再排三条。

提交请求

```json
{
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
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "queued", "ref": "00000000-0000-4000-8000-000000000022", "error": ""}
```

#### 暂停播放 `pausePlayback`

当前提示正在播放。按已发帧暂停，保留播放游标。

playId 取本腿 controls.playId。

提交请求

```json
{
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
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "done", "ref": "00000000-0000-4000-8000-000000000022", "error": ""}
```

#### 继续播放 `resumePlayback`

该提示已暂停且没有被替换。旧代次的回执不推进游标。

playId 取当前暂停的提示编号。

提交请求

```json
{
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
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "done", "ref": "00000000-0000-4000-8000-000000000022", "error": ""}
```

#### 停止播放 `stop`

提示仍在播放或暂停。停止后清空等候提示，恢复原语音链。

playId 必须与当前提示一致。

提交请求

```json
{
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
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "done", "ref": "00000000-0000-4000-8000-000000000022", "error": ""}
```

#### 转接人工 `requestTransfer`

已配置坐席。受理后仍须核对接听和双向首帧。

无附加字段。ref 是本次转接编号，不能指定任意号码。

提交请求

```json
{
  "commandId": "00000000-0000-4000-8000-000000000021",
  "action": "requestTransfer",
  "target": {
    "callId": "00000000-0000-4000-8000-000000000023",
    "leg": "A",
    "expectedRevision": 2,
    "generation": 3
  },
  "expiresAt": 1893456010000
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "queued", "ref": "00000000-0000-4000-8000-000000000022", "error": ""}
```

#### 取消转接 `cancelTransfer`

转接已受理且尚未桥接。取消结果需查看轨迹。

attemptId 使用当前尝试编号。

提交请求

```json
{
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
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "cancelling", "ref": "00000000-0000-4000-8000-000000000022", "error": ""}
```

#### 桥接两腿 `bridge`

同一进程内两个不同的可控腿都已应答，且均未静音。

peer 与 target 同结构，分别读取版本。scope 固定 resumeBoth。

提交请求

```json
{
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
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "done", "ref": "00000000-0000-4000-8000-000000000022", "error": ""}
```

#### 解除桥接 `unbridge`

使用当前桥接编号，按关系类型选择回切去向。

bridgeId 必填。手动桥接用 scope=resumeBoth 并提供 peer。坐席桥接用 scope=releaseSeat，无需 peer，返回 cancelling。

提交请求

```json
{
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
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "done", "ref": "00000000-0000-4000-8000-000000000022", "error": ""}
```

#### 挂断通话 `hangup`

当前腿仍可控。等待 BYE 及最终释放后再判断是否结束。

scope 选 leg 仅挂本腿，或 all 结束关联双方。

提交请求

```json
{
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
}
```

HTTP 200

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "ending", "ref": "", "error": ""}
```

#### 控制失败时

HTTP 400　多写未知字段或将布尔值写成字符串

```json
{"error": "控制参数无效"}
```

HTTP 422　静音缺少 muted 或方向无效

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "invalid", "ref": "", "error": "请核对动作、目标和参数"}
```

HTTP 409　沿用旧代次或旧版本

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "rejected", "ref": "", "error": "通话状态已经变化"}
```

HTTP 500　保持回调失败且已用新代次恢复

```json
{"commandId": "00000000-0000-4000-8000-000000000021", "state": "failed", "ref": "", "error": "控制失败，已恢复通话，请刷新状态"}
```

### 剧本操作

`disable`、`draft`、`publish`、`report`、`restore`、`retry`、`simulate`、`validate`、`version`

### Agent 控制消息

- `dtmf`　[`DtmfEvent`](../../src/main/java/com/remond/speechgateway/protocol/DtmfEvent.java#L5)
- `error`　[`ErrorEvent`](../../src/main/java/com/remond/speechgateway/protocol/ErrorEvent.java#L3)
- `generation_changed`　[`GenerationChangedEvent`](../../src/main/java/com/remond/speechgateway/protocol/GenerationChangedEvent.java#L5)
- `interrupt`　[`InterruptEvent`](../../src/main/java/com/remond/speechgateway/protocol/InterruptEvent.java#L3)
- `session_started`　[`SessionStartedEvent`](../../src/main/java/com/remond/speechgateway/protocol/SessionStartedEvent.java#L5)
- `transcript`　[`TranscriptEvent`](../../src/main/java/com/remond/speechgateway/protocol/TranscriptEvent.java#L7)

## 请求与响应字段

### SessionController.CreateSessionRequest

[`SessionController.CreateSessionRequest`](../../src/main/java/com/remond/speechgateway/web/SessionController.java#L106)

`id String · call_id String · remote_rtp_address String（必填） · codec String · model_sample_rate Integer · telephone_event_payload_type Integer`

### SessionController.InterruptRequest

[`SessionController.InterruptRequest`](../../src/main/java/com/remond/speechgateway/web/SessionController.java#L115)

`generation Long · reason String`

### SessionSnapshot

[`SessionSnapshot`](../../src/main/java/com/remond/speechgateway/domain/SessionSnapshot.java#L7)

`id String · call_id String · called_number String · state String · codec String · local_rtp_address String · remote_rtp_address String · model_sample_rate int · generation long · media_client_attached boolean · speech_status SpeechStatus · created_at Instant`

### SpeechStatus

[`SpeechStatus`](../../src/main/java/com/remond/speechgateway/domain/SpeechStatus.java#L7)

`state State · reason String`

### SpeechBackend.TranslationCaption

[`SpeechBackend.TranslationCaption`](../../src/main/java/com/remond/speechgateway/provider/SpeechBackend.java#L83)

`kind String · sourceTurn String · runId String · text String · complete boolean`

### SpeechBackend.LiveProbeEvent

[`SpeechBackend.LiveProbeEvent`](../../src/main/java/com/remond/speechgateway/provider/SpeechBackend.java#L85)

`sequence long · kind String · delegationId String · atMillis long`

### CallDesk.Command

[`CallDesk.Command`](../../src/main/java/com/remond/speechgateway/operations/CallDesk.java#L28)

`commandId String · action String · target Target · expiresAt Long · clip String · mode String · playId String · direction String · muted Boolean · attemptId String · peer Target · bridgeId String · scope String`

### CallDesk.Target

[`CallDesk.Target`](../../src/main/java/com/remond/speechgateway/operations/CallDesk.java#L27)

`callId String · leg String · expectedRevision long（必填） · generation long`

### CallDesk.Result

[`CallDesk.Result`](../../src/main/java/com/remond/speechgateway/operations/CallDesk.java#L82)

`commandId String · state String · ref String · error String`

### CallDesk.Line

[`CallDesk.Line`](../../src/main/java/com/remond/speechgateway/operations/CallDesk.java#L83)

`callId String · leg String · attemptId String · controls GatewaySession.Controls · audio Map<String, Long> · acoustic Map<String, Long> · audioAt long · acousticAt long · audioStatus String · acousticStatus String`

### GatewaySession.Controls

[`GatewaySession.Controls`](../../src/main/java/com/remond/speechgateway/service/GatewaySession.java#L111)

`revision long · generation long · mode String · bridgeId String · muteInput boolean · muteOutput boolean · playId String · clip String · positionMs int · paused boolean · waiting int · received long`

### BufferPolicies.Change

[`BufferPolicies.Change`](../../src/main/java/com/remond/speechgateway/operations/BufferPolicies.java#L31)

`revision long · choice Choice`

### BufferPolicies.Choice

[`BufferPolicies.Choice`](../../src/main/java/com/remond/speechgateway/operations/BufferPolicies.java#L25)

`route String · transport String · profile String · value Integer · settings MediaPolicy`

### MediaPolicy

[`MediaPolicy`](../../src/main/java/com/remond/speechgateway/config/MediaPolicy.java#L6)

`pacing String · codecs String · frontend String`

### BufferPolicies.Effective

[`BufferPolicies.Effective`](../../src/main/java/com/remond/speechgateway/operations/BufferPolicies.java#L35)

`route String · transport String · profile String · source String · requested int · spanMs int · frames int · capacity int · packetMs int · global int · revision long · settings MediaPolicy · effective MediaPolicy`

### RtcProbe.Request

[`RtcProbe.Request`](../../src/main/java/com/remond/speechgateway/operations/RtcProbe.java#L21)

`action String · id String · sdp String`

### TraceHub.Trace

[`TraceHub.Trace`](../../src/main/java/com/remond/speechgateway/operations/TraceHub.java#L48)

`head Head · events List<Event>`

### TraceHub.Head

[`TraceHub.Head`](../../src/main/java/com/remond/speechgateway/operations/TraceHub.java#L47)

`id String · instance String · started long · legs List<Branch> · count long · lost long · state String`

### TraceHub.Branch

[`TraceHub.Branch`](../../src/main/java/com/remond/speechgateway/operations/TraceHub.java#L46)

`leg String · attempt String · transport String · live boolean · journal String`

### TraceHub.Event

[`TraceHub.Event`](../../src/main/java/com/remond/speechgateway/operations/TraceHub.java#L44)

`seq long · ms long · leg String · kind String · state String · ref String · fields Map<String, Object> · repeat int · lastMs long`

### CallControl.Dial

[`CallControl.Dial`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L68)

`target String · route String`

### CallControl.View

[`CallControl.View`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L69)

`id String · target String · origin String · leg String · state String · reason String`

### CallControl.Waiting

[`CallControl.Waiting`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L259)

`next String · count int · busy boolean`

### CallControl.Claim

[`CallControl.Claim`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L260)

`ticket String`

### CallControl.PairedClaim

[`CallControl.PairedClaim`](../../src/main/java/com/remond/speechgateway/direct/CallControl.java#L261)

`ticket String · backupTicket String · partnerPort int · partnerInstance String`

### Rehearsal.Step

[`Rehearsal.Step`](../../src/main/java/com/remond/speechgateway/playbook/Rehearsal.java#L11)

`type String · value String · reference long`

### Rehearsal.View

[`Rehearsal.View`](../../src/main/java/com/remond/speechgateway/playbook/Rehearsal.java#L14)

`scene String · ended boolean · now long · remaining long · prompt long · readyToConfirm boolean · transaction String · fields Map<String, String> · events List<Event> · lines List<Line> · waiting List<Waiting>`

### DtmfEvent

[`DtmfEvent`](../../src/main/java/com/remond/speechgateway/protocol/DtmfEvent.java#L5)

`session_id String · generation long · digit String · duration_ms int`

### ErrorEvent

[`ErrorEvent`](../../src/main/java/com/remond/speechgateway/protocol/ErrorEvent.java#L3)

`error String`

### GenerationChangedEvent

[`GenerationChangedEvent`](../../src/main/java/com/remond/speechgateway/protocol/GenerationChangedEvent.java#L5)

`session_id String · generation long · reason String`

### InterruptEvent

[`InterruptEvent`](../../src/main/java/com/remond/speechgateway/protocol/InterruptEvent.java#L3)

`generation long · reason String`

### SessionStartedEvent

[`SessionStartedEvent`](../../src/main/java/com/remond/speechgateway/protocol/SessionStartedEvent.java#L5)

`session_id String · generation long`

### TranscriptEvent

[`TranscriptEvent`](../../src/main/java/com/remond/speechgateway/protocol/TranscriptEvent.java#L7)

`session_id String · generation long · text String · sessionId String`
