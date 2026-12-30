# voice-llm

独立的 Java 21 流式文字模型客户端。入口为 `com.remond.speechgateway.llm.LanguageModel`。从仓库根目录运行 `./scripts/mvnw -pl components/llm verify`，独立 JAR 位于 `components/llm/target/`。不需要语音模型、MySQL 或电话服务。

每个客户端持有自己的连接池与凭据。`warm` 仅握手，`prepare` 固定当次消息并给出输入用量预估上界。`Call.execute` 在调用线程按顺序输出文字，结束后提供 `STOP` 或 `LENGTH`。调用者可以从其他线程取消。`mayHaveSent` 表示可能已经发出请求，`tokens` 为空表示没有足够证据确认用量。每个请求至多执行一次。调用者负责预占、清算、业务审查和严格的模型绑定。

`chat` 子包实现单一文本候选的 Chat Completions 流。遇到工具调用、身份不一致、异常结束或畸形事件时停止。拒绝普通 HTTP 外发凭据。回环 HTTP 只用于无凭据的显式网关绑定或隔离替身。不要在宿主启用 HTTP 请求头或网络报文日志。

`ChatCompletionsModel.gateway` 只接受 IPv4 回环的完整对话地址。发送工作流别名，按照预期供应商编码参数，用预期计价型号核对返回头和流式事件。业务端负责锁定部署配置和费率。绑定异常先终止请求，禁止自动重发。连接复用观测分别标明客户端和上游，未拿到上游观测时保留空值。

新协议在单独的子包实现 `LanguageModel`。协议单测使用回环服务覆盖预连接、失效、正常及异常结束、取消和缺失用量。组件禁止引入 SIP、ATD、语音策略或存储依赖。网关通过 `AtdComponents` 注入实现。

## 本机文本判轮

`turn.LocalTenModel` 以同一 `LanguageModel` 接口提供单段、本地、可取消的 [TEN Q4 协议](../../docs/atd-cascade.md#可选-ten-句末意见)。只输出白名单标签，不结算外部用量。连接、鉴权与正式回答隔离。何时发起、采纳和撤销由调用方决定。

## 请求、连接与失败

`ChatRequest` 根据目标主机选择参数。对 `api.openai.com` 的 Chat Completions 请求使用 `max_completion_tokens` 和 `store=false`，禁用推理时发送 `reasoning_effort=none`。绑定的模型必须支持这些选项。其他兼容端保留 `max_tokens` 和原有 `thinking` 参数。两种路径都要求流式用量和与配置一致的模型标识。未返回用量时交给调用方保留预占。

默认直连。可选的本机代理只接受 `127.0.0.1` 的指定端口且目标必须是 `https://api.openai.com:443`。预热只建立 CONNECT 隧道并验证目标 TLS，代理拒绝时不回退到明文。没有模型请求的握手不产生模型用量。连接池只供本通请求使用，正式发送前检查空闲连接，HTTP 错误用 `ModelHttpException.status()` 表达，不传递响应正文。禁止根据状态码自动重发。
