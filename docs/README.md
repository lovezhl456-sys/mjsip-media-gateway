# Java 语音中控与 Fish ATD

| 你要做的事 | 推荐入口 |
| --- | --- |
| 第一次接通，核对上行、下行和打断 | [首次回环与失败定位](guides/quickstart.md) |
| 新增语音后端或输入观察者 | [外部插件教程](guides/provider.md) · [装配、回调与清理](architecture/java-control.md#从号码到媒体回执) |
| 用剧本、坐席和信令串起场景 | [剧本演练](playbooks.md) · [呼叫控制](operations.md) · [直连接听](direct-local.md) |
| 按路径、动作、记录字段查接口 | [接口参考](reference/api.md) · [JSON 索引](reference/api.json) · [协议与兼容性](../CONTRACT.md) |
| 准备交付或排查失败 | [分层验证](verification/quality.md) · [构建复现](deployment/reproduce.md) · [版本说明](../CHANGELOG.md) · [维护发布记录](releases/README.md) |

[音频格式与处理](architecture/playback.md) · 逐腿时钟、宽带协商、补偿来源、回声和识别增益。[启用扩展](deployment/optional-media.md) · [查看通话质量](operations.md#每条腿的缓冲)

[通话控制与多腿信令](operations.md) · 登记提示、保持、静音、坐席、桥接和分线路缓冲。

[业务剧本](playbooks.md) · 9988 语音和按键查单、预约确认、坐席、模拟与版本切换。

[网页语音测试](deployment/voice-test.md) · 9989 浏览器拨号、私有 SIP/RTP 传输、接听状态与返听时延。

[来电人声、通内声纹、受话人判断和叠说对照](deployment/caller-evidence.md)

**Java 控制一通电话从接听到挂断的全过程。** Fish ATD 返回语音标签，Java 结合识别文字决定何时回答、何时让话。Java 模式下，Python 只运行四个本机模型，文字调用通过独立组件完成，模型配置与费用由中控专用 MySQL 管理。原双 WebSocket 通道保留兼容能力。

[系统架构图](architecture/README.md)　·　[离线横版图](architecture/java-atd.html)　·　[部署与回退](deployment/README.md)　·　[配置索引](deployment/configuration.md)

[Java 组件与数据边界](architecture/java-control.md) · [Java 控制模式部署](deployment/java-control.md) · [兼容模式协议](atd-cascade.md)

[TEN Q4 可选判轮](deployment/ten-turn.md) · [部署指南与架构视图](deployment/diagnostics.md#站内指南)

## 从职责看系统

| 组件 | 它知道什么 | 它能决定什么 |
|---|---|---|
| Java 接入与媒体 | 对端地址、分机、协商编码、媒体时钟、实际发出的帧 | 接听或拒绝、路由、转人工、送音、挂断 |
| Java 会话控制 | 当前识别窗口、用户意图、播放代次、已发完的分句 | 等待续说、起草、提交、撤销、恢复和对话记忆 |
| Fish ATD | 近期语音、机器人是否正在播放 | 输出开口、附和、第三方、预判句末与结束等信号 |
| Java 回答控制 | 上下文、回执、任务约束、私有首段与语速 | 决定何时起草、哪些分句能合成、何时放音或撤销 |
| `voice-llm` 独立组件 | 受控模型地址、单次文字请求与生成流 | 预连接、流式解析、用量回报、超时和取消 |
| 专用 MySQL | 模型配置、计费版本和请求状态 | 原子预占和清算，防止并发透支或重复扣款 |
| 本机语音推理 | 当前识别窗口或待合成分句 | 返回转写或合成音频 |
| 外部文字模型 | 当前问题、指令、有限历史与业务约束 | 生成候选文字。没有直接向电话送音或执行真实业务的权限 |

## 按技术问题查阅

[可选媒体组件](deployment/optional-media.md)说明 9900 / 9904 上行降噪、受控采音和独立 Live 文字管道的边界。[直连验证](verification/README.md#可选媒体与直连验证)列出需要的测试入口和隔离条件。

| 想弄清什么 | 对应章节 |
|---|---|
| SIP、浏览器、FreeSWITCH 分别从哪里接入，谁持有会话 | [总体架构与接入边界](architecture/README.md) |
| 同一条语音怎样变成判轮事件和不断修订的文字 | [判轮、识别与句末确认](architecture/turns.md) |
| 一声“嗯”、一句“等一下”和一个新问题为什么处理不同 | [打断、媒体与播放回执](architecture/playback.md) |
| 预连接、草稿、首段音频各能省什么，哪些需要作废 | [回答生成、首段合成与上下文](architecture/replies.md) |
| 两条 WebSocket 各传什么，如何识别迟到消息 | [Java 与 ATD 级联接口](atd-cascade.md) |
| 如何接分机、转人工、切回 AI，双接入保护什么 | [本机直连与呼叫控制](direct-local.md) · [独立业务中继](direct-relay.md) |
| 端口、模型依赖、JVM 选项与恢复默认配置 | [部署拓扑与启动](deployment/README.md) · [参数及生效条件](deployment/configuration.md) |
| 哪通电话慢、为什么没回答、怎样定位录音与原事件 | [历史对话和单通诊断](diagnostics.md) · [诊断站部署](deployment/diagnostics.md) |
| 进程健康却接不通、回答为空、播放卡顿时看哪里 | [可观测性与故障边界](verification/README.md) |

## 适用范围

- [基础工程](../README.md)提供 SIP 网关和既有语音后端。既有接入可由 FreeSWITCH 向 Java 转发呼叫。
- 本目录详述配套直连扩展的 `9989 / atd-cascade` 路由。Java 可在受控环境直接处理 SIP 与浏览器呼叫。公网接入、运营商互通、NAT 穿透和跨机坐席一致性不在该路由的保证范围内。
- Java 直连制品、配套 Fish 的 `local_mac` 实现、模型和私有运行配置需独立提供。仅有基础工程源码及本目录，无法直接启动整套语音服务。文中类名和模块路径同时用于定位相应扩展中的实现。
- Git 阅读器可直接显示 Markdown 中的 Mermaid 图。横版 HTML 内置矢量图和文字说明，下载后可离线打开。
