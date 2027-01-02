# 端口、参数与生效条件

## 分机后端

`gateway.routing.routes.<号码>.mode` 选择内置模式，`profile` 引用已定义的厂商参数。`backend` 选择注册的提供方，`options` 为其字符串选项，默认空。配置分机必须二选一。缺少提供方、重复名字、占用内置名字、插件与内置配置混用、非 ATD 线路启用剧本均阻止启动。变更只在重启后生效，未配置插件时默认保持内置处理。见[插件实作](../guides/provider.md)。

## 通话控制和媒体缓冲

[受控操作、归档和回退](../operations.md)。SIP 和 WebRTC 接收端按 20 ms 交付，G.711 入站包长可为 10、20、30、40 ms。十帧队列保留两帧乱序空间。启动和保存均检查范围。档位只对新接入的腿生效。

| 参数 | 默认值与生效条件 |
|---|---|
| `gateway.operations.directory` | 默认空，关闭操作台和事件归档。受管脚本随 `MJSIP_PLAYBOOK_DIR` 使用其 `operations` 子目录。站点须同步部署同源代理 |
| `gateway.media.jitter-buffer-ms` / `RTP_JITTER_MS` | 默认 50，受管日常 20，可选整数 0–140。启动跨度至少一包，向上取整到 20 ms |
| `gateway.routing.routes[号码].buffer-profile` | 默认 `inherit` 继承全局。`local` 20、`lan` 60、`wan` 100，单位毫秒。`custom` 需给出该路由的 `jitter-buffer-ms` |
| `gateway.routing.routes[号码].jitter-buffer-ms` | 未设。单独设置即自定义，范围与全局相同，固定档位不能同时设数值 |
| 操作台 `udp` / `webrtc` / `ws` | 按传输独立覆盖。前两项使用毫秒。网页播放默认 3 包，三个预设依次 2、3、4 包，自定义 2–5 包，队列上限 5 包 |

## 实时媒体选项

[扩展构建和回退](optional-media.md) · [协商、时钟和回声参考](../architecture/playback.md)。直接启动 JVM 时，以下参数放在 `-jar` 前。`deploy/java-atd.sh` 在 `experience` 且有随包库时显式启用前三项。缺少随包库或校验失败时禁用扩展编码和原生声学处理。Java 自适应不依赖该库。

| JVM 选项 | 直接启动默认 | 取值、生效条件与失效行为 |
|---|---|---|
| `mjsip.media.adaptive` | `false` | `true` 时使用逐腿自适应接收时钟。最小目标取 20 ms 与所选档位的较大值，上限 140 ms。关闭后普通 20 ms G.711 使用原固定队列，已协商变长的 G.711 和扩展编码使用固定目标及其解码补偿 |
| `mjsip.media.codecs` | `false` | `true` 且原生库已就绪时允许 Opus、G.722、G.729。无可用交集时拒绝建呼。网页拨测仍为 G.711 |
| `mjsip.media.frontend` | `off` | `monitor` 旁路观察 WebRTC VAD 和 TinySilero。`balanced` 增加 AGC2、自适应回声处理和人声辅助证据。仅 Java 控制语音入口生效，异常保留原音处理路径 |
| `mjsip.media.agcMaxDb` | `12` | 仅在均衡前端启用，整数分贝限制在 0–12，0 关闭增益并保留检测和回声处理。非数字回到 12，越界值按最近边界取值 |
| `mjsip.media.wideRecording` | `true` | 仅在已授权的单腿录音协商到 16 kHz 时附写 `call-16k.wav`。关闭只写原 8 kHz 文件。该项不能开启录音 |
| `mjsip.media.refreshPeers` | 空 | SIP 对话内换端默认只接受初始媒体 IP。可额外登记逗号分隔的精确 IPv4 字面量。独立直连目录始终限原回环地址 |
| `mjsip.media.maxHoldSeconds` | `300` | SIP 单向或保持时限，取 5–3600 秒。连续单向刷新不延期。恢复双向后沿用原 RTP 超时 |
| `mjsip.media.preferWide` | `false` | 扩展 SIP 自动顺序为 PCMU、PCMA、Opus、G.722、G.729。设为 `true` 时先选 Opus、G.722，再选 PCMU、PCMA、G.729。只在包长为 20 ms 时考虑扩展编码。其他已支持的包长只在可用的 G.711 中选择。WebRTC 默认优先 Opus，保留 PCMU、PCMA |

操作台按分机、传输独立保存 `settings`，优先于 JVM 默认。`pacing` 支持 `adaptive/fixed`，`codecs` 支持 `auto/wide/g711`，`frontend` 支持 `balanced/monitor/off`。各项均可 `inherit`。WebRTC 的扩展选择为 Opus 优先，网页拨测只允许改播放包数和声学处理。策略快照对已建腿保持不变。停用单独加载的 VAD 或降噪还须移除对应的独立配置。`idleCatchUp` 与原有 G.711 溢出保护只作用于原固定缓冲。

## 浏览器 ICE

[收发和自检生命周期](../architecture/transport.md)。这些是 Spring 启动项及一个进程环境变量，只用于已明确启用的浏览器直连和本机音频质量自检。常规 SIP 和单连接网页试拨不使用这些配置。

| 参数 | 默认 | 生效条件 |
|---|---|---|
| `gateway.ice.mode` | `local` | 本机只发回环候选，不启用外部 ICE 服务。`all` 允许直接或中继，`relay` 要求 TURN。未知模式不启动 |
| `gateway.ice.stun` | 空 | `all` 下一个 STUN 地址，例如 `stun:stun.example.org:3478`。不接受用户名、密码和任意路径 |
| `gateway.ice.turn` | 空 | 一个 TURN 或 TURNS 地址，例如 `turns:relay.example.org:5349?transport=tcp`。强制中继缺地址时不启动 |
| `MJSIP_TURN_SECRET` | 未设置 | 仅在启用 TURN 时需要，与中继端共享至少 32 字节的短期凭据签发密钥。通过进程环境注入，禁止写入启动参数、页面或日志 |
| `gateway.ice.credential-seconds` | `600` | 有效期 60–3600 秒，浏览器每次获取新的临时账户。服务端和签发端须对时 |
| `gateway.ice.candidate` | `127.0.0.1` | 非本机模式可填已配置同端口 UDP 映射的可用 IPv4 字面量。只改变 WebRTC SDP 中的地址，不修改 HTTP、SIP 或 RTP 绑定，不创建 NAT 规则 |

外部中继须能到达所宣告的媒体地址。配置 TURN 不保证选路或接通。回到 `local` 并重启可停用浏览器外部服务。自检还依赖同源呼控入口、空闲媒体名额、临时目录和 PATH 中的 OpenSSL 或兼容的 LibreSSL。生成 P-256 临时证书时显式指定命名曲线，兼容 macOS 系统工具和浏览器。准备证书失败只拒绝该次自检。

## 业务剧本

[装配、调用和回退](../playbooks.md)。只用于 Java ATD 分机，各参数在进程启动时读取。编排文件和分机绑定可在本机站点更新，来电期间不重新加载。

| 参数 | 默认值与生效条件 |
|---|---|
| `MJSIP_PLAYBOOK_DIR` | 默认空。启动脚本接收私有绝对目录并开放 9988。移除后重启即关闭测试入口，保留数据 |
| `MJSIP_PLAYBOOK_FILE` | 默认空，使用随包演练。仅首次创建目录时按所给绝对路径导入 YAML |
| `gateway.routing.routes[号码].playbook` | 默认 false。仅允许 atd-cascade，须有 Java 控制和发布版本。未绑定或目录不可用时拒绝该分机，避免意外转为普通问答 |
| `gateway.playbooks.directory` | 裸 JAR 启用剧本时必须提供的私有绝对目录，一个进程独占，不得放在静态站内 |
| `gateway.playbooks.seed-number` / `seed-file` | 默认空。裸 JAR 不自动发布。首次指定开放的号码后，按可选文件或随包演练创建 v1。已存在目录以保存结果为准 |
| `gateway.playbooks.business-port` | 默认 0，本机模拟。显式配置 1024–65535 后只请求该回环端口的固定合同 |
| `gateway.playbooks.timeout-ms` | 默认 2500 毫秒，200–10000。查单和预约在语音线程外等待。预约请求单独保留迟到结果 |
| `gateway.direct.playbook-seat` | 默认已启用的 assistance-seat，未登记时走不可用分支。要求直连与控制能力，仅可选已登记本机分机或浏览器坐席，禁止中继 |
| `gateway.voice-test.console-port` | 剧本管理同源端口也默认 8080。变更须同步 Nginx 与浏览器来源 |

## 网页语音测试

[部署与停用](voice-test.md)。本机网页默认使用 `/voice-center/voice-test/ws`，Nginx 回环转发至 19792 的 `/v1/voice-test/ws`。诊断 GET、SIP/UDP 15089 和 ICE/WebRTC 配置各自独立。

| 参数 | 默认值与限制 |
|---|---|
| `MJSIP_ATD_VOICE_TEST` | 由 `deploy/java-atd.sh` 转换，接受 `true` 或 `false`。仅 `mjsip_daily_gpt` 且无测试 PIN 和探针通道时默认开启，其他部署默认关闭。变更后重启，保留既有电话控制配置 |
| `gateway.voice-test.enabled` | 直接启动 JAR 时默认 false。开启后只允许已配置 ATD 级联的 9989 和显式启用剧本的 9988，和原生电话共用一席。受管接听许可、隔离检查与用量控制继续生效 |
| `gateway.voice-test.console-port` | 来源端口默认 8080，合法范围 1–65535。限可信本机 HTTP 站点。修改后须同步站点监听与 CSP，不能用来改写媒体目的地 |

[部署入口](README.md) · [架构](../architecture/README.md) · [握手协议](../atd-cascade.md) · [运行状态](../verification/README.md)

## 可选来电证据

[装配、依赖、停用及测试](caller-evidence.md)。下列变量由 `deploy/java-atd.sh` 转为 JVM 属性。默认均不设置，仅适用于 Java 控制的电话。

| 环境变量 | JVM 属性 | 条件与失效行为 |
|---|---|---|
| `MJSIP_ATD_VAD_LIBRARY` | `mjsip.atd.vadLibrary` | libfvad JNI 绝对路径。不可加载时保留原近端与弱声路径。提前暂停另需响应式暂停、保护、短稿和 ATD |
| `MJSIP_ATD_ADDRESSEE` | `mjsip.atd.addressee` | on 对应 true，在有原答时利用当时可见上下文，关闭后沿用原规则 |
| `MJSIP_ATD_SPEAKER_PORT` | `mjsip.atd.speakerPort` | 本地 CAM++ 端口 1024～65535。单独启用只记录声纹提示，结合上一开关才参与旁话判断 |

## 可选 TEN 句末复核

[本机启动、模型校验和回退](ten-turn.md)。Java 直接读取环境，兼容模式与纯 ASR 不加载。服务端和 Java 端使用同一独立密钥目录。

| 变量 | 默认值 | 适用进程及边界 |
|---|---|---|
| `MJSIP_ATD_TEN_MODE` | `off` | Java。仅 `shadow` 记录建议或 `guard` 为未完句增加一次有限等待。其他值禁用 |
| `MJSIP_ATD_TEN_DIR` | 无 | 两端。仓库外绝对目录，启动脚本要求本人独占；Java 读取 `ten.key`，缺失则不装配 |
| `MJSIP_ATD_TEN_PORT` | 19384 | 两端。专用回环端口 1024～65535。错误时不改变原提交决策 |
| `MJSIP_ATD_TEN_DEVICE` | `auto` | 服务端。自动卸载或 `cpu` 强制 CPU。其他值拒绝启动 |
| `ATD_LLAMA_SERVER` | 无 | 服务端。已核验的可执行文件绝对路径。可与承接语共用程序，模型目录、端口和进程分开 |

## Java 运行环境

| 变量 | 默认值 | 作用和依赖 |
|---|---|---|
| `JAVA_HOME` | 优先选择工程同层的 `.local-tools/jdk-21`，缺失时使用 `PATH` | 显式指定时应指向含 `bin/java`、`bin/javac` 和 `bin/jar` 的 JDK 根目录。构建及启动脚本拒绝低于 21 的运行时。Media Core 重建与受管电话固定使用 JDK 21 |

受管 9989 由监督进程注入独立的 `assets/java`。[部署和回退](experience.md)需要同时核对运行时与制品。仅更改交互终端的环境变量不会更新运行中的电话。

## 日常电话追踪

| 变量 | 默认值 | 作用和依赖 |
|---|---|---|
| `MJSIP_ATD_DIAGNOSTICS` | 关闭 | `on` 启用日常 9989 事件和本机只读接口。仅显式 Java 控制、日常 GPT 配置、三个回环绑定且无测试绑定时有效。需预建[诊断表](../../deploy/mysql/diagnostics.sql) |
| `MJSIP_DIAGNOSTIC_RELEASE` | 空 | 受管发布标识。仅接受 20 个小写十六进制字符，其余显示未知。缺失时无法绑定该版本的自检录音 |

[诊断站部署和回退](diagnostics.md)说明本机端口、受管自检附件与数据保留。

## 控制模式优先于端口

| 控制选择 | 判轮 / 语音默认端口 | 文字模型与数据 |
|---|---|---|
| `MJSIP_ATD_CONTROL=java` 或未指定模式且存在 `MJSIP_ATD_DB_URL` | WS 19300 / HTTP 19372 | [Java 控制部署和数据库变量](java-control.md)。`voice-llm` 组件与独立 MySQL。旧的非零 `MJSIP_SPEECH_LIMIT` 与此模式冲突 |
| `MJSIP_ATD_CONTROL=legacy` 或模式和库地址均未设置 | WS 9300 / WS 9372 | 旧 `/speech` 和工作台模型绑定，按下面的兼容部署配置 |

`deploy/java-atd.sh` 的 `ATD_TURN_POLICY` 可选 `standard`（默认）、`p0`、`followup`、`compact`、[experience](experience.md)。`MJSIP_ATD_LLM_KEY_SOURCE` 默认 `env`，可选 `stdin`。`MJSIP_ATD_LLM_PROXY_PORT` 默认 `0`。`MJSIP_ATD_TEST_PIN` 默认关闭。凭据与本机隧道限制见[Java 模式配置](java-control.md)。

两种模式共用 Java 的判轮、回执与打断策略。Java 模式下预热、草稿和分句授权在进程内完成，不读取旧 Fish 启动器的开关。不识别的模式值、缺失的数据库或错误的协议不会触发自动切换。

## 可选的统一模型入口

以下选项只作用于 Java 控制线路。普通直连部署无需设置。

| 变量或 JVM 参数 | 默认 | 约束与失效条件 |
|---|---|---|
| `MJSIP_ATD_GATEWAY_PORT` | 0，关闭 | 设置独立回环端口，例如 8790。数据库必须绑定同一端口的 `/v1/chat/completions`，无凭据，无二次代理。判轮与合成仍须有各自上游，禁止使用 9300 兼容服务代替 |
| `MJSIP_ATD_GATEWAY_PROVIDER` | `qwen-phone`（兼容入口） | 下方两种 GPT 模式均须显式选择 `openai`。语音网关拒绝将 GPT 请求降级为本机 Qwen。历史隔离对照仍需要独立通道、绑定摘要和单独授权 |
| `MJSIP_ATD_GATEWAY_MODE` | 未设置 | 日常电话用 `daily-gpt`，要求 `mjsip_daily_gpt` 和 `mjsip.reply`。固定语音评测用 `eval-gpt`，要求 `mjsip_eval_gpt` 和 `eval.atd.answer`。仅适用 8790 回环网关，[日常型号与费率](java-control.md)同一次更新，评测固定使用 Mini。没有外部服务凭据时失败 |
| `MJSIP_ATD_EVAL_PIN` | 未设置 | 仅 `eval-gpt` 使用，由评测入口向本次子进程提供。模型确认字段不一致时拒绝建立会话，不保存至日志或语料 |
| `MJSIP_ATD_DIRECT_AUDIO` | false | 仅在设置网关端口且有隔离测试绑定摘要时允许。判轮、识别和合成改用各自直连端口。文字请求依旧经过指定网关 |
| `MJSIP_ATD_PROBE_AUDIO_PORT` | 0 | 仅供已锁定的本机零费率文字替身回归。要求 `MJSIP_ATD_ALLOW_LOCAL_LLM=true` 和测试摘要，不能与正式网关端口同时使用 |
| `MJSIP_ATD_PROBE_CHANNEL` | 空 | 隔离测试进程随机生成的 32 位十六进制值。设置后仅接受来自匹配测试头且媒体目的地为 IPv4 回环的 9989 初次 INVITE。普通来电不设置 |
| `MJSIP_ATD_ADMISSION_FILE` | 空，保留普通接入行为 | 本机 9989 专属接听许可文件绝对路径。内容为 `open` 或自检通道标识，原子替换，八秒内有效。过期或缺失时拒接新来电，现有会话保留至释放。启用后限定单席、回环 RTP |
| `MJSIP_ATD_LOCAL_DRAFT` | 关闭 | `on` 只允许在网关选择本机零费率 Qwen 时使用。以下追问路径还需 `mjsip.atd.tailCheck`。首问和单拍复核的额外条件见下方独立选项。已让话的普通中文追问进入短暂停顿后，可在复核的同时对距末声不超过 40 毫秒的完整转写起草一次。弱音、改口、精确字段、敏感操作、续说和未完句不适用。新语音或文本修订立刻撤销，最终文本与上下文不一致时禁止复用 |
| `mjsip.atd.dualTurn` | false | Java 体验组合开启。主识别和可选 ATD 共同推进，任一时刻只有一个话轮可以获准提交 |
| `MJSIP_ATD_TURN_MODE` | 由上项选择 | `asr` 不建检测连接。`dual` 两路并行。`required` 保留原强制判轮。显式值优先，旧控制协议保持强制模式 |
| `MJSIP_ATD_READY_FILE` | 未设置 | 仅受管 `dual` 读取。每通接起时核对绝对路径普通文件，须是 8 秒内写入的 `ready`。无效时本通走识别路径。独立进程不设置时直接验证可选检测连接 |
| `mjsip.atd.idleCatchUp` | false | Java 控制的 9989 直连电话，20 毫秒抖动配置、普通 G.711。禁用条件包括逐腿自适应、转接、双向桥接、坐席接管、录音、降噪、DTLS 和已有上行溢出保护。只有持续落后且连续两秒数字静音，才允许在同一周期顺序接收额外一包已有静音。无积压或线索不完整时保持原节拍。需按[依赖构建](reproduce.md)更新本地 Media Core |
| `mjsip.atd.tailCheck` | false | Java、低时延、预取和普通追问条件同时满足时可提前补查末音。在 Java 低延迟预取下，对分段口述的尺寸另有短句复听，需启用短句识别和足够停顿，占用上限 180 毫秒。停声后第一帧可以申请本机识别，至少 40 毫秒静音后核对起草资格。默认仍需不同覆盖窗口的相同文字。启用本机提前起草时见上项，最终仍须逐字匹配才能复用。默认播音许可规则保持不变 |

回环接听可单独调节 `RTP_JITTER_MS`。默认 50 毫秒。缩短到 20 毫秒时，需复核丢包、乱序、打断和实收内容。跨主机或存在明显抖动时应重新评估。

## 兼容部署与共用参数

配置分为三个作用域。**Java 电话进程**读取自己的环境变量、Spring 属性和 JVM 选项。**Fish 启动器**负责模型、语音服务及配套适配器。**双方握手**决定本通实际协商出的功能。只改变其中一层，其他条件可能仍然不满足。

## 地址与容量

| 对象 | 默认值或约束 | 说明 |
|---|---|---|
| `HTTP_BIND_IP`、`HTTP_PORT` | `127.0.0.1`、8088 | Java 管理与健康接口。独立 SIP 示例使用 19792 |
| `SIP_BIND_IP`、`SIP_ADVERTISE_IP`、`SIP_PORT` | 回环、UDP 5070 | 监听和对端看到的地址分开配置。独立示例使用 15089 |
| `RTP_BIND_IP`、`RTP_ADVERTISE_IP` | 回环 | 媒体收发地址和 SDP 声明地址 |
| `RTP_MIN_PORT`、`RTP_MAX_PORT` | 40000–40199 | 独立示例使用 46200–46219。电话端 RTP 与 RTCP 成对占用，二十个端口对应十对 |
| `gateway.routing.routes[9989].mode` | 显式指定 `atd-cascade` | 只对匹配被叫选择此后端。端口开放不等于路由已配置 |
| `gateway.direct.enabled` | `false` | 浏览器直连入口另须证书、私钥和允许的分机集合 |
| `gateway.direct.atd-capacity` | 1 | 仅在 `gateway.direct.enabled=true` 时限制 ATD 路由准入。提高它不会生成额外的模型服务或解除单席限制 |
| `MJSIP_ATD_PORT`、`MJSIP_SPEECH_PORT` | 9300、9372 | Java 连接本机判轮和语音服务的端口，须与服务端相同、彼此不同且在 1024–65535 内 |
| `MJSIP_SPEECH_LIMIT` | 0 | Java 不会据此自动获得付费能力。语音端打开真实会话要求正值，且不超过该服务允许的单通上限 |
| `SPEECH_INSTRUCTIONS` | 由 Java 语音配置提供 | 作为业务指令交给语音端。本机语言选择读取输出语言要求，明确要求英语时选择英文，否则使用中文 |

总容量至少受媒体端口对、通话准入、ATD 路由名额、可用模型席位分别约束。`/healthz` 的 `availableMediaSlots` 只描述网关媒体资源。真人坐席和双接入的占位另见[接入说明](../direct-local.md)。

### 声音进程

`inference/serve.sh --deferred-asr` 仅改变本机短窗主识别的计算提交。独立启动默认关闭，受管日常电话按发布清单启用。重启声音进程后生效。超出适用窗口时由原模型解码，依赖不兼容时拒绝启动。`/health` 中的 `asr_decode` 表示进程策略，判轮和短句识别不受此参数影响。详见[推理端说明](../../inference/README.md)。

## 可选上行处理

| 参数 | 默认 | 生效条件 |
|---|---|---|
| `gateway.routing.routes.<分机>.uplink-denoise` | `false` | 在指定路由应答后处理 8 kHz 上行，布尔值按 Spring 配置读取 |
| `MJSIP_DENOISE_LIBRARY` | 未设置 | 网关进程加载 JNI 动态库的绝对路径。加载结果在进程内复用，变更后重启 |
| `MJSIP_DENOISE_ROUTES` | 空 | 由相邻统一拨测启动器读取，只接受 9900 和 9904，多个分机用英文逗号分隔。单独启动 JAR 时用第一行的路由属性 |

部署、失效条件和采音权限见[可选媒体组件](optional-media.md)。

## Java 环境变量

下列常规布尔项由 `AtdOptions.enabled` 读取。值为 `off` 时关闭，忽略大小写。未设时开启。推荐明确填写 `on` 或 `off`，不要用 `false` 代替 `off`。

| 名称 | 作用 | 依赖或关闭后的行为 |
|---|---|---|
| `MJSIP_ATD_PREFETCH` | 允许按稳定转写提前起草 | 关闭后等定稿才发正式文字请求，同时失去草稿音频复用和依赖预调用的追问能力 |
| `MJSIP_ATD_FAST` | 快速中文起草时机与相应语义检查 | 语音侧 `fast_start` 还依赖预调用。关闭时 Java 低延迟组合也关闭 |
| `MJSIP_ATD_LATENCY` | 允许低延迟策略 | 依赖 `FAST`。向语音侧协商 `low_latency` 时还要求预调用 |
| `MJSIP_ATD_EOT` | 依据 `p_eot` 进行额外句末复核 | 关闭后不附加概率等待，定稿、未完句和续说检查仍在 |
| `MJSIP_ATD_OVERLAP` | 重叠语音的短段文字与近期判轮辅助 | 关闭后不能用这组证据提前暂停，不等于禁止一切打断 |
| `MJSIP_ATD_DRAFT_TTS` | 允许提前准备首段 PCM | 依赖预调用与服务端能力。可单独关闭，保留文字草稿 |
| `MJSIP_ATD_EARLY_QUESTION` | 在普通中文追问的短暂停顿中检查转写 | 依赖快速、低延迟和预调用。关闭后相关句末确认与追问预连接链路也关闭 |
| `MJSIP_ATD_FOLLOWUP_END` | 允许在问句证据充分时缩短剩余复核 | 依赖提前问句检查，仍需真实结束及定稿 |
| `MJSIP_ATD_FOLLOWUP_WARM` | 通告语音端允许追问刷新预连接 | 依赖提前问句检查和客户端预连接能力 |

以下是不同读法的参数。

| 名称 | 默认值 | 作用 |
|---|---|---|
| `MJSIP_ATD_WEAK` | 独立电话 JVM 为 `observe` | `off` 关闭，`observe` 只观察，`active` 允许弱音影响让话。Fish 启动器为自己创建的 Java 适配器默认传入 `active` |
| `MJSIP_ATD_SHORT_FOLLOWUP` | 关闭 | 仅小写 `on` 启用短首句提示。依赖低延迟和预调用，追问聚焦已命中时不重复叠加 |
| `MJSIP_ATD_TEST_PIN` | 未设置 | 隔离回环的可选模型版本摘要。仅接受 64 位小写十六进制字符，要求 HTTP、SIP、RTP 绑定变量显式为回环。启用后核对模型绑定并输出受限事件 |

## JVM 选项

下表全部默认关闭。通过 `-Dmjsip.atd.名称=true` 传入，必须在 `-jar` 前。`p0.args` 和 `reply.args` 只给显式加载它们的 JVM 生效，改完参数需重新启动对应实例。

| JVM 属性 | 实际授权的行为 | 限制 |
|---|---|---|
| `mjsip.atd.firstQuestion` | 仅为完整首问申请更新覆盖、私有准备 | 独立默认关闭，`experience` 启用。Java、快速、低延迟、预取、`EARLY_QUESTION`。要求两份覆盖不同的相同普通问句。使用外部模型时，准备可能提前产生计费请求 |
| `mjsip.atd.measuredEnd` | 在真实结束事件处核对稳定文字与单拍等待 | 默认关闭。Java、快速、低延迟、预取、`EOT`。单独使用时不缩短三拍低置信等待 |
| `mjsip.atd.dynamicEnd` | 复用已经听过的静音和两份一致识别，按 20 ms 检查 | 默认关闭。需要 `measuredEnd`。低置信提前确认需两拍实收静音。末音后至少三个稳定覆盖且首拍投票通过时，可由第二拍实收静音和后续 60 毫秒近端静音完成核对。已经让话、关轮前已连续安静五拍的稳定追问可保留原有一拍确认 |
| `mjsip.atd.previewHead` | 正式采用同稿后继续准备首段，优先调度已获准的同一项合成 | 默认关闭。需要 Java 预合成，`MJSIP_ATD_DRAFT_TTS=off` 优先。定稿识别仍优先于预合成 |
| `mjsip.atd.trimFirst` | 第一段正式电话音频最多跳过 20 ms 近零电平，保留 10 ms 过渡 | 默认关闭。仅 Java 电话模式。弱起音、短段、全静音、后续分句保留 |
| `mjsip.atd.localAck` | 独立本地 0.5B 模型从固定短语中择一或保持静默 | 默认关闭。需要 Java 电话模式、`MJSIP_ATD_ACK_DIR` 绝对路径、素材和回环服务。每通至多一次，失败不影响主答 |
| `mjsip.atd.bargeGuard` | 短问联合证据可先暂停。只有发声信号时要求相邻两拍且仍在说 | 默认关闭。依赖 `responsivePause`。区别提示与正文起播。附和保留原请求，改口仍可接管 |
| `mjsip.atd.contextFocus` | 按当前话题、来电人更正与助手已发完分句组织上下文。预约意向可按字段撤回改动，作废值同时受生成与播出检查 | 默认关闭。Java 控制模式。完整原话优先做权限检查。仅在正式提交接受变更，话题、上下文或播放代次变化后重新核对复用资格，挂断时释放 |
| `mjsip.atd.responsivePause` | 持续语音与近期信号联合触发可逆暂停。播放时可向判轮器提供弱音副本，并按回执速度调节在途上限 | 默认关闭。Java、快速、低延迟、`OVERLAP`。旧声已播时优先于 `earlyPause`。撤销仍需确认让话 |
| `mjsip.atd.freshTail` | 续说时丢弃排队的旧停顿复核，并可补查尺寸歧义 | 默认关闭。Java、低延迟、预取。普通追问第一帧复核由 `tailCheck` 决定。只淘汰尚未执行的独立停顿复核。尺寸歧义复核另需短句识别和长停顿，排队与推理合计限 180 毫秒 |
| `mjsip.atd.earlyPause` | 话轮明确开启前已有近期发声和中文证据时，可逆地暂停投递 | 需低延迟与重叠辅助。没有单独清队权限 |
| `mjsip.atd.earlyRefresh` | 安全追问最早在近端安静约 60 毫秒时检查转写，符合条件可再取更新窗口 | 需快速、低延迟、预调用与提前问句检查。数字、预约、弱音和风险表达保留保护 |
| `mjsip.atd.confirmedEnd` | 对齐的普通问句可在真实结束当拍释放单拍等待 | 还需 `FOLLOWUP_END`。三拍低置信、补判、迟到定稿和弱音不适用 |
| `mjsip.atd.retainWarm` | 已发生语音重叠的中文窗口可保留有效连接并按需刷新 | 还需 `FOLLOWUP_WARM`、语音服务 `--preconnect` 和文字客户端支持 |
| `mjsip.atd.recheckWarm` | 占用时暂缓，持续说话时复查空连接，按条件换新 | 依赖 `retainWarm`。不重发模型正文 |
| `mjsip.atd.focusAfterAudio` | 已有实质语音回执的普通追问优先回答当前问题 | 独立默认关闭，`experience` 启用。需低延迟、预调用、当前历史版本和语言策略匹配。未出声、具体任务和精确格式走原有逻辑 |
| `mjsip.atd.replyHead` | 在审核和约束允许时先合成完整短首段 | 需低延迟、预调用及语音端允许长句分段。未启用预合成时仍可对批准后的文本分段 |
| `mjsip.atd.compactAnswer` | Java 文字策略对一般中文问题提示短答，默认关闭 | 不处理明确要求长答、格式、翻译、清单或业务核对的请求。独立参数不自动开启其他策略 |

另有独立的 `mjsip.atd.mandarinR2` 中文策略，控制特定未完句和疑似中文追问。它不在上述两个参数文件内。启用后，匹配的未完句要等到末声后 3,520 毫秒和结束位置后 1,600 毫秒两条界线都满足才离开扩展等待。

### 承接语时间参数

仅在 `localAck` 及其本地组件可用时读取。一次接通固定一份数值。启用前检查[配置与失效条件](experience.md#配置承接语等待时间)。

| 环境变量 | 默认值和范围 | 生效条件 |
|---|---|---|
| `MJSIP_ATD_ACK_AFTER_MS` | 3200 毫秒，1 至 18000 | 独立进程。近端最后一次发声后至少等待这一时长，同时正式提交须满 450 毫秒。文本先到就撤销未播提示 |
| `MJSIP_ATD_ACK_AFTER_FILE` | 未指定，受管入口传入绝对路径 | 只读整毫秒数，首次无文件取默认值。与直接数值互斥，错误只停用本通提示 |

## Fish 级联启动器

| 选项 | 生效端与作用 |
|---|---|
| `--java-project`、`--workbench`、`--workbench-python` | 指定 Java 工程与本地文字适配器运行目录、解释器。与模型权重目录不同 |
| `--ledger`、`--max-usd`、`--per-call` | 私有累计账本、服务总预算和每通上限。账本独占，换新文件会改变累计口径 |
| `--atd-port`、`--speech-port` | 修改判轮和语音服务端口。Java 电话进程必须同步指定对应端口 |
| `--prefetch-port`、`--final-port` | 独立语音适配端点，默认 9373、9374。不能用作电话 SIP 或 WebSocket 模型端口 |
| `--check-detector` | 开放适配器前检查 ATD 的音频时钟能否跟上输入 |
| `--preconnect` | 启用文字连接准备。只有连接客户端支持时 `/health` 才会报告 `preconnect=true` |
| `--fixed-refresh`、`--fifo` | 分别停用长句自适应刷新和常规首句优先调度。未经授权的预合成仍让位于正式任务 |
| `--weak-mode` | 作用于该启动器创建的适配器。独立 Java 电话进程读取自己的 `MJSIP_ATD_WEAK` |
| `--mandarin-r2` | 启动器只允许与 `--v9-port` 同用，还需配套源码编译控制器。纯 SIP 电话直接使用支持该功能的 JAR 和 `-Dmjsip.atd.mandarinR2=true` |

启动器只向子进程传递筛选过的环境。可传递关闭值的项目限 `MJSIP_ATD_EOT`、`MJSIP_ATD_OVERLAP`、`MJSIP_ATD_DRAFT_TTS`、`MJSIP_ATD_FAST`、`MJSIP_ATD_LATENCY`。直接运行语音进程时，`FISH_ATD_SPLIT_LONG=off` 关闭长段分割，`FISH_ATD_LOCAL_REVIEW=on` 启用受限的只读预约核对。不能假定调用启动器时外层 Shell 的这两个值会自动传入。

**实现定位**　Java 的 `AtdOptions.local`、`AtdSpeechCall` 构造器、`WeakSpeech.Mode.local` 与 `DirectPolicy`。Fish 的 `cascade/launch.py`、`service.py`、`replies.py`、`runtime/handshake.py`。
