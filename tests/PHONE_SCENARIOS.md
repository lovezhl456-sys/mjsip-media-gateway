# 电话场景回归

使用测试机上的 JAR 和本地模拟语音服务。两条媒体入口分别是呼叫网关，以及拨打 FreeSWITCH 测试分机 `9900` 由 Sofia 桥接到网关。

## 运行入口

```bash
tests/media/run.sh --expanded
tests/freeswitch/run-local.sh --expanded
tests/freeswitch/run-local.sh --proxy-media --expanded
```

两个脚本都接受 `cascade`、`realtime`、`streaming-cascade` 或 `moss-realtime` 参数。省略 `--expanded` 时只跑 PCMU 音频和挂断冒烟。SIPp 用例由 [SIPp runner](sipp/run.sh) 执行。网关设置 `SIP_ANSWER_DELAY_MS=700` 后，可单独运行下列四条。
加 `--proxy-media` 时，测试 Sofia 路由启用 RTP 代理，网关启用空闲保活。

```bash
tests/sipp/run.sh hold-sendonly cancel-after-answer unsupported-ptime empty-sdp
```

## 场景和通过标准

| 场景 | 刺激 | 可观测的通过条件 |
|---|---|---|
| 通话中按保持 | 发送 `a=sendonly` 的 re-INVITE | 当前返回 `488`，原对话依然接受正常 `BYE` |
| 接通后收到迟到的 CANCEL | 完成 INVITE、200、ACK 后，按原事务分支发送 CANCEL | CANCEL 返回 `481`，该通话依然接受正常 `BYE` |
| 对端以 30 ms 打包 | 用 PCMU、`a=ptime:30` 发起呼叫 | 返回 `488` |
| 延迟 SDP 报价 | 发出标为 `application/sdp` 的空 INVITE | 当前返回 `488` |
| PCMA 通话 | 发起仅提供 PCMA 的 SIP 电话并讲话 | 来电按 PT8 协商，收到模型回放，下行仍走 PT8，并在 BYE 后回收会话 |
| FreeSWITCH 转码短播 | 正常媒体模式下，主叫以 PCMA 拨测试分机 `9901`，网关腿固定用 PCMU | 主叫 RTP 为 PT8，网关会话协商为 PCMU，ASR 接收上行，10 帧短回复经转码全部到达，挂断后会话回收 |
| 空闲挂断 | 主叫接通后全程不发 RTP，随后发送 BYE | 通话中无可听音频，BYE 后三秒内网关会话归零 |
| 静音、短噪声、正常讲话 | 先持续发送静音，再发两帧近似噪声，最后发一段完整合成语音 | 静音和短噪声期间 ASR、TTS 均没有调用，后续语音能够正常识别和回放 |
| ASR 暂时不可用 | 第一次识别返回 HTTP `503`，第二轮恢复 | 同一通电话保持，失败轮不触发 TTS，下一轮讲话收到回放，语音状态由 `degraded` 恢复为 `ready` |
| 播报中挂断 | TTS 每 20 ms 持续发送一帧，电话听到后立即挂断 | 挂断时确认 TTS 仍在发送。BYE 后会话归零且回放停止 |
| 级联长回复排队时插话 | TTS 一次返回四秒音频，电话开始播放后立即讲话 | 旧回复从待播队列清除，电话收到下一轮回复 |
| 两通电话重叠 | 建立两通电话，先挂断其中一通，再在另一通讲话 | 两路独立 RTP 端口，剩余会话继续收音和回放，最终均回收 |
| 连续按键 | 发送真实 RTP `telephone-event` 的 `11#`，每键含重复结束包 | 网关 Agent WebSocket 依次收到三个按键事件 |
| 生成中插话 | 首轮仍在生成和播放时发送第二段语音，随后模型仍发送迟到音频 | 模型依次收到原回复的取消和截断，截断点在已发送的连续 RTP 音频内，新回复可听，迟到旧音频不可听 |
| 快速推送长回复 | 模型连续推送四段各一秒的音频 | 四段在电话端按顺序播放 |
| 生成完成后插话 | 模型先报告四秒回复生成完成，电话还在播放时发送第二段语音 | 模型只收到截断，积压旧帧清空，新回复可听，迟到旧音频不可听 |
| 长回复溢出后插话 | 模型快速推送超出 30 秒缓冲的音频，电话听到开头后插话 | 已入队开头可听，模型只收到一次取消，插话时按送出进度截断，后续正常回复使状态恢复 |
| Realtime 握手失败 | 模型端点在 WebSocket 握手时返回 HTTP `503` | 网关直连 SIP 返回 `503`，不留下会话，本机健康仍为 UP |
| Realtime 接通后断线 | 模型先接受配置，接收来电者的音频后断开 | 模型就绪后接听，断线后主叫收到 BYE，网关释放会话 |
| 错误对话标签的挂断 | 复用正在通话的 Call-ID，发送 To tag 不匹配的 BYE | 网关直连返回 `481`，原电话仍能接收音频，使用正确标签后正常挂断 |

保持与延迟 SDP 项验证当前网关的拒绝策略。语音后端的错误和打断由本地接口注入。级联路径发起两类 G.711 通话，从网关直连和 FreeSWITCH 桥接两侧验收；后一条链路的两个呼叫腿可使用不同编码。

## 腾讯实时识别与阿里普通语音合成

两个 runner 均可追加 `streaming-cascade` 参数。夹具模拟腾讯和阿里 WebSocket、阿里 Token 接口及业务 JSON-RPC 和 NDJSON，验收通过真实电话 RTP 完成。

| 场景 | 通过条件 |
|---|---|
| PCMU、PCMA、静音及首包 | 静音以 200 ms 音频包持续送 ASR，重复稳态仅创建一个业务任务。跨 delta 拼齐首句后提交，第一个可听 RTP 出现在业务 `done` 前。无标点尾句在 `done` 后提交，两句顺序播出。网关发送全部 29 帧，直连收齐，桥接记录主叫实际收到的帧数。 |
| 插话与挂断 | 插话推进 generation，旧转写不再触发回复，业务模型和阿里任务均取消，旧播放停止，原 ASR 连接可用于下一轮；BYE 后通话与云服务连接释放。 |
| 业务、ASR 与 TTS 故障 | 错误响应 ID、提前 EOF、流超时与阿里 SDK `TaskFailed` 结束本轮；后续有效回复恢复；ASR 断线后以新 `voice_id` 恢复，初始失败返回 503，接通后重连耗尽发送 BYE。 |
| 24 通、峰值 8 路 | 每通输入不同测试频率并收到对应回复，网关和夹具均无残留连接。 |

真实云联调用已开通测试账号、真实业务和中文素材拨测至少 30 轮。记录部署地域、并发、账号配额、最后一句话到主叫收到首个可听 RTP 的时间、插话起声到主叫侧旧音频停止的时间，以及网关各阶段耗时。试点验收目标依次为 P95 ≤ 2.5 秒和 P95 ≤ 600 ms。

## MOSS Live

```bash
tests/media/run.sh --expanded moss-realtime
tests/freeswitch/run-local.sh --expanded moss-realtime
```

夹具校验鉴权、音色、人设、媒体确认、静音节奏、跨 WebSocket 消息的 PCM 组帧和片段回执。真实 RTP 覆盖 PCMU 和 PCMA、双向可听、插话期间收音、旧回复停止和下一轮可听。信令覆盖媒体协商失败、上游限额、应答前 CANCEL、接通后掉线 BYE、三路并发与第四路拒绝，及关闭后名额回收。Java 单元测试另外覆盖 RTP 回调缺失、跨片段部分回执、重复停止、无 ID 的打断终态与旧回调。

## Media Core 调度验收

用 `tests/media/run-core-concurrency.sh quick` 检查 1、2、4、10 个 JVM 可见 CPU 下的接收分布和媒体短测。用 `isolation` 对照 1/4 分片，在 8 路 RTP 中注入 30 次约 120 ms 的混音停顿。用 `full` 串行对比 1/4 分片的 24、96、160 路标准时长。通过 `GATEWAY_JAR` 明确指定候选构建，测试使用回环和独立的 RTP 池，日志记录 JAR 指纹、时序与资源数据。

电话回归使用 `MEDIA_SCHEDULER_SHARDS=4` 运行本机 SIP 和 FreeSWITCH 夹具。对比时保留原 JAR 和端口配置，候选版本使用独立进程。另设 `MEDIA_PHONE_TIMING_DIR` 运行 `realtime` 时，夹具采集 30 通的主叫 RTP 首播、插话停声和代表性双声道录音。
