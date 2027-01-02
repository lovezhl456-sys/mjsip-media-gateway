# 从接收包到返听回执

[逻辑架构](README.md) · [播放与近端证据](playback.md) · [参数](../deployment/configuration.md) · [验收](../verification/README.md#媒体回归)

## 收发时钟

```mermaid
flowchart LR
    A["UDP 上行"] --> B["解析 RTP 时间戳与 SSRC"]
    B --> C{"语音载荷"}
    C -->|G.711 变长| D["按 80 点半帧合并或拆分"]
    D --> F["有界队列"]
    C -->|20 ms 编码| F
    C -->|电话事件| K["独立解码和按键去重"]
    F --> G["Media Core 每 20 ms 读一次"]
    G --> H["原包、纠错、波形补偿或静音"]
    H --> I["8 kHz 参考及可用的 16 kHz 副本"]
    I --> J["主识别或桥接"]
    I -->|排除补偿帧| V["回声与起声判断"]
    S["对端 RTCP 接收报告"] --> T["发端丢包估计"]
    T --> U["编码、分帧、发送回执"]
    U -->|确认发出后| V
```

普通电话使用 IPv4、RTP/AVP、独立相邻 RTCP。网页拨测的单连接 WS 与独立 WebRTC 的 ICE Lite、DTLS-SRTP 和 RTCP 复用各有自己的接入契约。图中有界队列适用于扩展编码、自适应接收以及已协商变长的 G.711。固定模式下的普通 20 ms G.711 仍可走原队列。

- [入站 SDP](../../src/main/java/com/remond/speechgateway/sip/SdpOffer.java) 接受 G.711 的 10、20、30、40 ms。缺省取 20 ms。扩展编码只协商 20 ms。`ptime` 是对端的接收偏好，实际下行固定每包 20 ms，拒绝 `maxptime` 小于 20 ms 的提议。收发两个方向可有不同包长，见 [RFC 3264 第 6 节](https://www.rfc-editor.org/rfc/rfc3264#section-6)。强制要求其他下行包长的终端仍需适配。
- [G711Framer](../../src/main/java/com/remond/speechgateway/media/engine/G711Framer.java) 依实际载荷的 80、160、240 或 320 个字节填同一队列。30 ms 包的后 10 ms 与下一包的前 10 ms 拼成一帧。重复半帧不覆盖已有声音，过期半帧不能回插。只有半帧丢失时保留另半帧，按 10 ms 累计补偿，整帧都不能独立触发起声。线上收包数与播放解码帧数分开报告。
- [UDP 补丁](../../patches/media-core-udp-batch.patch) 让非阻塞接收在一次就绪时最多读取六包。无数据、当前通道已变或有待发响应时终止这一批。阻塞通道只读一次。接收与换端各自在对应通道上互斥。
- [PlayoutClock](../../src/main/java/com/remond/speechgateway/media/engine/PlayoutClock.java) 以两秒为窗，在最近最多六个窗的低延迟样本上估计收发时钟相对偏差。网络延迟台阶或斜率不稳定时清除估计或暂停校正。偏差稳定且队列接近目标时按分数累计，用现有伸缩器调节，保持单一播放时钟。正值代表发送端慢。零可能表示尚未稳定或偏差不足 35 ppm。
- [DelayTarget](../../src/main/java/com/remond/speechgateway/media/engine/DelayTarget.java) 使用近期到达分布。重复长尾和偶发尖峰处理不同。到包分布仍在起点内且没有超出一拍的尾部时，不为取整上浮目标，避免切开连续原音。连续欠载三拍后重新积累，先用线路下限和 60 ms 中较大者限制恢复等待。降回初始值的时长按实际到包时钟计算。连续欠载重起后，目标已回落而实际仍多等一整帧时，接下来最多 60 次原音读取允许平滑缩短。更新目标、切流或撤销会结束这一阶段。调低等待可能放弃个别晚包。
- Opus 的借包机会以实际出队决定为截止点。后包到达后检查 LBRR。三秒媒体跨度内再次错过带冗余的后包才为自适应时钟增加最多 20 ms 的预留，受 140 ms 总上限约束。后包没有冗余、没有及时到达或解码失败时使用 PLC 或补静音。上行 FEC 成功次数和发端 RTCP 估计分开统计，不能相互代替。

### 回声与媒体调度

每轮媒体输出通过单通回调队列交给业务处理，后续输入阶段再领取已排队的下行帧。线程短暂迟调后，连续补跑可能抢在回调前领取下一帧，形成一个没有音频的周期。此时 RTP 序号仍连续，时间戳可能多前进一拍。

[调度截止时间补丁](../../patches/media-core-media-deadline.patch)保留 20 ms 的原计划和网络收发的独立时钟，限制媒体追赶速度。只有下一轮本会过早启动时，才延后到本轮起点后至少 10 ms 且本轮结束后至少 2 ms。补跑期间可用更短的周期逐步追上，长停顿后的排队恢复时间可能增加。调度器不会等待某个通话的回调结果。排查时把 `tickGapMaxUs`、`tickCatchups`、出站起声标记、序号和时间戳放在同一时间线上看，勿把本机空拍直接计作网络丢包。

## 对话内换端与保持

初次提议只解析一次。后续沿用接听时的解析能力，单独核对已选编码和按键映射。例如开启扩展的分机收到 Opus、PCMA 和两种按键时钟，30 ms 包长时选择 PCMA 和 8 kHz 按键。对端再次同时提供 48 kHz 与 8 kHz 声明时，顺序变化不影响通话。若只剩 48 kHz 或原 8 kHz 载荷号改变，拒绝这次提议，原媒体继续。仅 G.711 的接入策略不会因此开放扩展协商。

[SipMediaRefresh](../../src/main/java/com/remond/speechgateway/sip/SipMediaRefresh.java) 只接受初始 ACK 后的对话内 re-INVITE 或 UPDATE。要求信令来源地址、源端口与初始请求相同，CSeq 递增，保留当前编码、PT、参数和电话事件时钟。无正文 UPDATE 仅刷新信令。无正文 re-INVITE、缺少原编码、不允许的目标或无效媒体格式均拒绝，已有路由不变。地址策略见[配置表](../deployment/configuration.md)。

| 对端有效方向 | 网关应答 | 作用 |
|---|---|---|
| `sendrecv` | `sendrecv` | 恢复双向，重新开始接收计时 |
| `sendonly` | `recvonly` | 接收保持媒体，禁止播放并隔离保持音乐 |
| `recvonly` | `sendonly` | 只向对端发音 |
| `inactive` 或已建会话内的全零连接地址 | `inactive` | 暂停双向媒体，全零地址不交给 UDP |

只改变方向或端点时保留原会话、业务席位和本机端口。媒体层暂停传输，更换 RTP 和 RTCP，核对两个端点后撤销旧播放代次和上行积压，清空旧接收状态。先前已排队的音频和按键按通道代次隔离。换端失败尝试恢复两个原端点，恢复也失败就结束会话。已绑定同机旁路的下行不在通话中迁移。相同媒体参数的刷新不切断语音。单向或保持有独立时限，重复保持不延长期限。此处处理的是对端发起的协商。呼控台的本地保持仍由原有控制命令管理。

## WebRTC 自检

[RTC 自检](../../src/main/java/com/remond/speechgateway/operations/RtcProbe.java) 使用同源操作票及本机回环监听。每次限一条媒体腿，保留至少一个常规媒体名额。测试合成音由[浏览器](../../console/control/rtc.js)生成，按序确认 625 Hz 和 1125 Hz，使用零增益输出。网关只回送原始帧，沿用同一媒体队列、编解码与发送回执，不创建语音业务、预约、账本请求或录音。结束、超时或关闭释放通道和临时密钥。测试过程中浏览器关闭也会在服务端 20 秒期限收尾。

[ICE 配置](../../src/main/java/com/remond/speechgateway/media/webrtc/IcePolicy.java) 只从部署侧读取。浏览器运行完整 ICE，Java 应答为 ICE Lite。可指定同端口地址映射并让浏览器通过 TURN 中继。外部映射和中继仍需部署者提供可达路径。浏览器按实际选中候选对报告类型，`host` 或 `prflx` 都可能出现在直接连接中。`relay` 模式下只有实际选中中继、双向有包、两段音频命中且网关确认发送才能通过。浏览器报告的掩蔽样本、丢包、往返时间与 Java 处理耗时含义不同。

参考 [ICE 规范](https://www.rfc-editor.org/rfc/rfc8445)、[TURN 规范](https://www.rfc-editor.org/rfc/rfc8656)和 [Pion 短期凭据示例](https://github.com/pion/turn/tree/v4.1.4/examples/turn-server/lt-cred-turn-rest)。
