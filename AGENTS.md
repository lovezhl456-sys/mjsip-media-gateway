# 语音网关项目约定

- 评审或实施网关运行时变更时，必须检查功能回归，性能优化也适用。按 [CONTRIBUTING.md 的功能回归要求](CONTRIBUTING.md#功能回归必检) 验证并报告结果。

## 技术文档

- [docs/README.md](docs/README.md) 是 Java 语音中控与 Fish ATD 的技术文档入口。随实现同步更新，不在技术文档中写开发过程、聊天摘要、版本流水账、测试批次、逐题对照或工作汇报。运行参数要注明默认值、依赖、作用范围和失效条件。
- 接入、判轮、语音、打断、回执或故障处理有变化时，同步核对 [架构图](docs/architecture/README.md)、[离线图](docs/architecture/java-atd.html)、[协议](docs/atd-cascade.md)与[运行状态](docs/verification/README.md)。说明由谁决策、哪些数据可以复用、何时必须撤销和状态如何释放。
- 依赖、制品、启动方式、网络、参数、健康检查或回退有变化时，同次更新[部署文档](docs/deployment/README.md)、[配置表](docs/deployment/configuration.md)和相关参数文件。明确区分基础工程和需额外安装的直连扩展。
- 提交前用 `python3 -B docs/check_docs.py` 校验文档，并核对图、命令和受影响的实际入口。验证结论在交付时说明。凭据、账本、原始通话、模型、制品及本机私有路径不得进入文档提交。

## 语音中控的模块边界

- `routing` 解析号码与直连策略，`assembly` 装配后端。插件用 `SpeechBackendProvider`，路由只暴露剧本号码给剧本运行时。会话与信令只引用 `CallTrace` 和 `MediaPolicySource`，不读写控制台文件。ATD 的语言识别放在 `policy/language`，属于规则的下游。`AtdObserver` 和 `TurnSink` 需要访问包内事件与状态，留在同包并保持包私有。
- 三个模块构建后运行 `python3.12 -B -m scripts.quality.boundaries` 检查字节码。禁止跨包环，保留的同包顶层类型组及原因见 [例外清单](tests/quality/cycles.tsv)。消除组时同时删除对应例外。`npm --prefix console run lint` 检查网站模块循环和导入目标。完整门禁与失败判据见[质量指南](docs/verification/quality.md)。

- 能力按组件划分，外部文字模型调用放在独立 Maven 模块 `components/llm`。新模型协议实现 `LanguageModel`，由 `AtdComponents` 装配。禁止把密钥读取、供应商协议或流式解析散落在 SIP、判轮、合成和对话规则中。文字模块不依赖网关、JDBC 或本机语音服务。
- 网页语音测试的 SIP 事务、私有 SDP、RTP 和发送节拍归 `components/voice-test-ws`。Spring 适配归 `voicetest`，媒体回调归 `media/WsRtpMediaSession`，两种入口共用 `TelephoneSeat`。网页组件位于 `console/dial`，不把网络或音频对象附在会随导航重建的 DOM 上。独立测试运行 `./scripts/mvnw -pl components/voice-test-ws verify`。实际拨测遵循 [网页拨测部署](docs/deployment/voice-test.md)。
- Java 控制模式下，语音窗口、判轮事件、打断、业务规则、费用、授权和回执在 Java 内。Python 仅处理推理和必要的声学预处理、模型状态与设备调度。新增协议分别回归两个入口，禁止隐式降级到兼容模式。
- `./scripts/mvnw -pl components/llm verify` 可独立验证文字组件。整包使用 `./scripts/mvnw verify`，从根目录的 `target/` 取网关制品。组件测试和网关测试分别统计。`src/pom.xml` 沿用现有源码和制品位置。架构和部署见 [Java 控制架构](docs/architecture/java-control.md) 和 [Java 控制部署](docs/deployment/java-control.md)。

## 剧本边界

- `playbook` 只决定可用输入、场景、受控动作和回执。`playbook/runtime` 连接单通事件队列与后台执行，`playbook/store` 负责目录、事务和摘要。预约只由 `TaskState` 持有，媒体发送权只在 Java 语音控制，直连坐席只交给 `CallControl`。禁止从剧本执行代码、发任意网络请求或选择任意外呼号码。
- `console/playbooks` 只维护表单、视图和模拟步骤，禁止在前端复制业务状态机。测试见[剧本回归入口](docs/playbooks.md#回归入口)。变更同时核对 [9988 试拨](docs/deployment/voice-test.md)、未配置分机、按键去重、迟到结果、重开读回和共享席位。

## 媒体处理边界

- `media/engine` 按接收腿维护包序、缓冲、时钟、补偿来源与回授。`media/signal` 维护各方向独立的重采样状态。`media/dsp` 通过 `native/media-engine` 装配可选原生能力。SIP、WebRTC 和业务逻辑不能直接持有原生句柄。
- `sip/SipMediaRefresh` 管理对话内提议，`media/rtp` 定义媒体端点，`media/webrtc` 只处理已登记的候选、ICE 服务和媒体身份。`operations/RtcProbe` 只能建立受限回环测试，不能指定呼叫目标。用 `extended.interop` 和 `tests/direct/browser/verify.py rtc` 核对换端与回收。
- 不改相邻 Media Core 工作树。按 `scripts/bootstrap-media-core.sh` 顺序应用补丁。上行只走一个出队时钟，补偿音不得成为独立起声或打断证据。发送回执和撤销代次同样约束宽带副本。
- 基础构建须保留 G.711。原生包按[可选媒体组件](docs/deployment/optional-media.md)构建，按[媒体回归](docs/verification/README.md#媒体回归)核验真实 RTP、编码时钟和互通。同步检查 `console/control` 的在通、结束、旧档案和关闭模式。

## 通话控制边界

- `operations` 管理操作编号、登记提示、线路策略和有界匿名轨迹。媒体代次和播放游标归 `service`，坐席拨号归 `direct`，数字窗口归 `digits`。新命令不得暴露任意目标或路径。按[通话控制回归](docs/operations.md#回归)验证新旧线路、撤销、重复命令和释放。
- 新增网页和 Python 用例递归发现，目录迁移或改名后按[验证清单](docs/verification/quality.md)核对实际执行项。常规检查运行 `python3.12 -B -m scripts.quality portable`。完整检查还要跑真实双腿、断开回切、插件故障与空库剧本编辑器。
- `console/control` 只渲染已授权的操作和事件。调整控制入口必须同步部署白名单、代理和界面说明。

## 通话诊断边界

- `diagnostics` 只记录已决定的事件。媒体线程禁止读写历史数据库或录音文件。外部模型供应商协议仍仅由 `components/llm` 处理。日常不录音，真实转写和合成归档不得进入 Git。
- `console/domain` 只归纳证据，`history`、`trace`、`player` 分别负责检索、诊断和音频。`guides` 负责静态部署步骤和架构视图，不读取口令、不执行管理操作。变更模型、端口、路由或命令时同步核对两个指南入口。改动后运行 `node --test console/tests/*.test.mjs console/tools/*.test.mjs`。有经授权合成归档时按[诊断部署](docs/deployment/diagnostics.md)补齐归档和实播验证。页面从本机总导航检查现有入口、两次选择定位、双轨播放、断开和无证据降级。
- 更新观测站仅用站点文件清单发布，禁止将测试、工具、运行目录和数据带入静态资源包。受管日常电话变更同时核对 MySQL 接口、日常自检、实际发布号与独立评测指针。

## 公开版本维护

- 本仓库用于发布稳定源码快照。日常实现与内部评测留在开发仓库。发布时保留已经发布的历史和标签。
- 补丁及发布文档要能从公开依赖复现。只引入本次发布审核过的源码与说明，检查提交、作者、邮箱和依赖来源。
- 公共仓库的验证使用独立检出与本机合成数据，禁止由公开仓库的提交、标签或构建自动切换电话服务、改动在用数据库、外发转写或启动计费自检。
