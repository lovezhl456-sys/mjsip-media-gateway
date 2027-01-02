# 9989 的 Java 控制模式部署

[组件与数据边界](../architecture/java-control.md) · [技术总览](../README.md) · [原有双 WebSocket 部署](README.md) · [参数索引](configuration.md) · [可复现构建](reproduce.md)

[实时媒体选项](configuration.md#实时媒体选项)按接入方式和分机解析。电话使用哪个编码由本次协商决定，不能根据服务已经加载扩展库来推断。Java 收包与前端处理不要求改变下游推理协议。

**启动单元为一个 Java 进程、一套 Python 环境中的两个模型进程和独立 MySQL。** 文字模型客户端作为 `voice-llm` 随 Java 网关打包。本例仅面向本机回环的 SIP 9989。文字出口可选本机统一模型网关或已独立配置的直连服务。下图是直连部署。

```mermaid
flowchart LR
    sip["SIP 终端"] <-->|UDP 15089 与 RTP| g["Java 网关<br/>9989"]
    g <-->|WS 19300| det["Fish ATD"]
    g <-->|HTTP 19372| audio["Qwen3-ASR · SenseVoice · Kokoro"]
    g <-->|JDBC| db[("voice_gateway")]
    g <-->|HTTPS 流式文字| model["外部文字模型"]
    op["管理入口"] -->|HTTP 19792| g
```

## 统一模型入口

本机网关是独立运行的可选服务，基础 JAR 不携带网关、模型权重和专库。部署方先启动网关并核对[工作流契约](../atd-cascade.md#统一网关工作流)，再按所选模式预热语音推理进程并核对 GPT 工作流。网关在同一端口提供四种声音工作流与一个文字工作流。Java 在每通的开头验证推理格式、模型绑定和预算。启用判轮时还需单独核对检测连接。

```mermaid
flowchart LR
    phone["本机 SIP 终端"] <--> java["Java 9989"]
    java <-->|"连接、预占、结算"| db[("专库")]
    java <-->|"WS 与 HTTP"| gw["本机模型网关"]
    gw <-->|"mjsip.atd"| atd["独立判轮"]
    gw <-->|"mjsip.asr · mjsip.short-asr · mjsip.tts"| inference["本机识别与合成"]
    gw <-->|"mjsip.reply"| llm["GPT-6 Luna / Mini · 仅文字"]
```

日常电话显式设置 `MJSIP_ATD_GATEWAY_PORT=8790`、`MJSIP_ATD_GATEWAY_PROVIDER=openai` 和 `MJSIP_ATD_GATEWAY_MODE=daily-gpt`，选择专库的 `mjsip_daily_gpt`。地址为 `http://127.0.0.1:8790/v1/chat/completions`。日常默认 `gpt-6-luna`，也可选择 `gpt-5.4-mini-2026-03-17`。两种型号均使用 18 秒超时、192 个输出 token、`disable_thinking=true` 和空 `key_env`。只向 GPT 发送指令、转写和必要上下文。Java 不持有外部凭据，不设置二次代理。

换型必须在日常电话停止时同步更新 `mjsip.reply` 和 `mjsip_daily_gpt` 的型号、输入费率、输出费率并递增专库版本。已接通的通话不自动换型。在配套模型网关项目根目录执行 `python3.12 -B scripts/switch_telephone_model.py gpt-6-luna --apply`，回切时替换为 Mini 完整快照名。仅修改网关目录会因与专库不匹配而拒绝接听。

| 型号 | 输入 / 百万 token | 输出 / 百万 token | 缓存计费 |
|---|---:|---:|---|
| [GPT-6 Luna](https://developers.openai.com/api/docs/models/gpt-6-luna) | 0.10 美元 | 0.50 美元 | 读 0.01、写 0.125 美元，按写入上限预占 |
| [GPT-5.4 mini](https://developers.openai.com/api/docs/models/gpt-5.4-mini) | 0.75 美元 | 4.50 美元 | 按普通输入保守计算 |

评测程序仅以 `eval-gpt` 启动独立的 `AtdEvaluation`。配置名 `mjsip_eval_gpt`，单通上限 0.05 美元。评测固定使用 `gpt-5.4-mini-2026-03-17` 和配置版本 1，日额度 50 美元。模型网关对语音评测和日常电话共同限额。已使用的本机运行参数见[配置表](configuration.md#可选的统一模型入口)。

回环自检先锁定自检专用通道。依次确认识别、短句识别、非静音合成，再使用真实 SIP/RTP 检查回答的声音和GPT 用量回执。通过后才切换接听许可。停止时先撤销许可，排空通话和预占，再停止本套拥有的进程。不要关闭共享网关或仍有其他用户的专库。检测器或文字席位发生故障不能自动回退到其他模型。

## 1. 制品与边界

进入带 Java 控制扩展的网关工程，确认包含 `components/llm`、`inference`、`deploy/mysql` 和 `deploy/java-atd.sh`。只有文档或基础网关源码时不能直接运行以下入口。需要 JDK 21、配套 Maven 依赖、支持 Metal 的本机模型环境和 MySQL 8.4。保持旧路由时不要覆盖原 JAR。

```bash
./scripts/mvnw verify
export ATD_GATEWAY_JAR="$PWD/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
jar tf "$ATD_GATEWAY_JAR" | grep -E 'JavaSpeechController.class|BOOT-INF/lib/(voice-llm-|mysql-connector-j-)'
```

只构建文字组件可运行 `./scripts/mvnw -pl components/llm verify`。完整网关的源码和测试位置不变，`src/pom.xml` 管理网关依赖，根 `pom.xml` 管理两个模块的构建顺序。打包后的网关只携带一份文字组件。

## 2. MySQL 和外部文字接口

已有独立数据库时，管理员按 `deploy/mysql/schema.sql` 建表，并按 `deploy/mysql/README.md` 分配最小权限。请勿将语音评测库设为本入口的业务库。使用新建本机专库时，在数据库终端运行以下命令。目录必须不存在，父目录须已存在。安装根目录应包含 `bin/mysqld` 与 `bin/mysql`。端口可调整。

```bash
: "${MYSQL_HOME:?请指定 MySQL 安装根目录}"
export ATD_MYSQL_DIR="$HOME/.local/share/voice-gateway-mysql"
export ATD_MYSQL_PORT=33393
# 仅空白部署执行一次。已有专库跳过 init。
bash deploy/mysql/local.sh init
bash deploy/mysql/local.sh start
bash deploy/mysql/local.sh admin <<'SQL'
SELECT profile_name, profile_version, model, enabled, budget_usd,
       call_limit_usd, allocated_usd FROM atd_model_profile;
SQL
```

初始记录禁用并且没有额度。管理员需核对地址、模型身份、费率、累计额度和密钥变量名后才能启用。变更配置递增 `profile_version`，不能通过改版本清掉历史占用。`call_limit_usd=0` 仅取消单通限制。`budget_usd` 限制该配置累计金额。

| 部署项 | 如何配置 |
|---|---|
| `MJSIP_ATD_DB_URL` | 如 `jdbc:mysql://127.0.0.1:33393/voice_gateway`，不得带参数。非本机连接验证 TLS 服务身份 |
| `MJSIP_ATD_DB_USER`、`MJSIP_ATD_DB_PASSWORD`、`MJSIP_ATD_DB_PROFILE` | 网关专用账号、口令和配置名。本机脚本生成权限为 0600 的 `gateway.env`，仅在 Java 终端加载 |
| `MJSIP_ATD_LLM_HOST`、`MJSIP_ATD_LLM_KEY_ENV` | 库外绑定允许的 HTTPS 主机与凭据变量名。通过部署环境单独注入相应密钥，避免命令历史、参数、日志和 SQL 保存明文 |
| `MJSIP_ATD_ALLOW_LOCAL_LLM=true` | 仅供隔离验证。只允许指定端口的无凭据回环文字服务。外部接口不依赖此开关，正式运行应移除 |
| `endpoint`、`model` | 当前适配以 `/chat/completions` 结尾、支持单候选流式文本的接口。返回的模型名如存在，须与配置完全相同。实时语音协议不能直接替用 |

### 日常配置的接通检查与预占

日额度按请求创建时的北京时间自然日计算。[计量存储](../../src/main/java/com/remond/speechgateway/provider/atd/store/MysqlVoiceStore.java)读取 `TIMESTAMP(6)` 列的 Unix 秒值，和数据库当前秒数按东八区自然日取整得到的下界比较。没有修改实例或连接的时区。沿用原表结构和授权，不要求迁移或新增索引。若从旧系统迁入，先对照[表定义](../../deploy/mysql/schema.sql)核对 `created_at` 类型，不能将没有时区信息的其他列冒充创建时间。

接通核实与每次模型请求的预占都读取实时金额。预占继续在配置行锁内核对版本、额度和本次上界。按[用量与并发规则](../../deploy/mysql/README.md#预算用量与并发)处理晚到或重复回执。对未知用量保留原额度。上一日的请求在今天结算，归属仍以创建日为准。共享模型网关的额度保护独立生效。

诊断时先看 `reserve_us`，它只记录预占事务耗时。与 `queue_us`、`http_at_us`、文字流到达和接听端回放对齐，不能把预占再叠加到已经包含它的请求耗时中。数据库历史量增长后仍需观察预占分位数。即使按秒比较，也仍需检查同配置下的请求记录。

### 直连 GPT 绑定与凭据

`endpoint` 使用完整的 HTTPS Chat Completions 地址。固定 `model` 为响应中会返回的模型标识，按本次授权配置独立费率、可用预算、输出上限和超时。`api.openai.com` 使用 `max_completion_tokens` 和 `store=false`。`disable_thinking=true` 时会要求 `reasoning_effort=none`，仅适用于支持该选项的模型。兼容端的字段由[文字组件](../../components/llm/README.md)单独管理。变更配置应同步提升版本。更换配置或切换环境不得重置已有占用。

| 设置 | 默认行为与边界 |
|---|---|
| `MJSIP_ATD_LLM_KEY_SOURCE` | 默认 `env`，取库外绑定的密钥变量。选 `stdin` 时由专用启动器向私有管道写入一行 1–4096 字节可打印 ASCII 凭据并关闭写端。禁止空白字符、交互终端和复用管道。进程只读取一次并绑定同一凭据变量名，轮换后重新启动。首次读取最多等待 3 秒，超时拒绝接通，需要修复启动器并重启该进程 |
| `MJSIP_ATD_LLM_PROXY_PORT` | 默认 `0` 表示直连。仅允许 `https://api.openai.com:443` 经 `127.0.0.1` 的 1024–65535 端口建立 HTTP CONNECT 隧道。目标 TLS 校验通过后才发送凭据和正文。握手失败不会改走明文 |
| `MJSIP_ATD_TEST_PIN` | 默认不设置。仅隔离拨测可启用，SIP、RTP、HTTP 均必须显式绑定 `127.0.0.1`。按配置名、十进制配置版本、完整 ASCII 接口地址、模型名的顺序，以单个换行符连接，无尾换行，取 UTF-8 字节的 SHA-256 小写十六进制。每通与读取到的 MySQL 配置比对。不得用真实密钥生成 |

## 3. 本机模型

在独立的模型终端指定 `FISH_ROOT`，指向含 `local_mac` 和 `realtime` 的 Fish 工程。两个终端均需这个变量。默认解释器为 `$FISH_ROOT/local_mac/vendor/AmphionLive/mac/.venv/bin/python`。可用 `VOICE_MODEL_PYTHON` 指定同一兼容环境的绝对路径。运行细节在 `inference/README.md`。模型进程以精简环境启动，不继承 Java 的数据库和模型凭据。

```bash
# 判轮终端
: "${FISH_ROOT:?请指定含本机权重的 Fish 工程}"
export FISH_ROOT
bash inference/detector.sh --port 19300 --bits 8
```

```bash
# 声音终端
: "${FISH_ROOT:?请指定同一个 Fish 工程}"
export FISH_ROOT
bash inference/serve.sh --port 19372
```

8 位判轮可在判轮终端单独设置 `FISH_ATD_RESIDENT=on`，请求最多 5 GiB 的进程级常驻额度，默认关闭。声音终端可用 `bash inference/serve.sh --port 19372 --resident` 让 Qwen3-ASR 和 Kokoro 合用 1536 MiB 常驻额度，默认关闭。这两个选项会减少其他进程可用的内存。先确认机器有足够余量。首次启动等待权重和零输入预滚完成。不应把其他进程的 9300 误当成本协议。

单独启动默认采用标准解码。可追加 `--deferred-asr` 合并短窗主识别的设备提交。配套日常启动器在安装清单包含 `inference/asr_decoder.py` 时启用。核对 [本机约束](../../inference/README.md) 后再操作，在声音端 `/health` 检查 `asr_decode`。选项不要求开启常驻。启用后若运行库版本、模型接口不符，停止开放接听，按整包恢复上一份已核验发布。不要在运行时覆盖模块或改清单。

需要本机文本判轮时，按 [TEN Q4](ten-turn.md) 在另一终端启动独立进程，然后在 Java 终端设置相同目录和端口。默认关闭，纯 ASR 模式跳过。保留 [VAD、受话人和声纹](caller-evidence.md) 的独立配置。

## 4. Java 电话入口

使用本机新库时，Java 终端加载本库的受保护配置。远程专库由运行环境注入前述四项数据库变量。外部模型凭据另行注入，切勿在模型推理终端加载。

```bash
source "$HOME/.local/share/voice-gateway-mysql/gateway.env"
export ATD_GATEWAY_JAR="$PWD/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
export ATD_TURN_POLICY=standard
bash deploy/java-atd.sh
```

脚本固定 `MJSIP_ATD_CONTROL=java`、`SPEECH_MODE=external` 以及本机回环绑定，检查 JAR 中的控制类、模型 JAR 和 JDBC 驱动。若未指定网关 JAR，使用 `target/direct/mjsip-media-gateway-direct.jar`。默认端口为 HTTP 19792、SIP 15089、RTP/RTCP 46200–46219。通过 `HTTP_PORT`、`SIP_PORT`、`RTP_MIN_PORT`、`RTP_MAX_PORT` 单独指定。修改推理端口须同时调整 `MJSIP_ATD_PORT` 和 `MJSIP_SPEECH_PORT`。

| `ATD_TURN_POLICY` | 加载范围 |
|---|---|
| `standard` | 默认，无额外 JVM 参数 |
| `experience` | [动态确认、预合成、首段静音、插话和上下文](experience.md)。不叠加 p0、followup 或 compact。显式设置 `MJSIP_ATD_ACK_DIR` 时才开启本地承接语 |
| `p0` | [句末与预连接](p0.args) |
| `followup` | 句末与预连接加[打断后聚焦与首段](reply.args)，仍需满足预调用等前提 |
| `compact` | 在 `followup` 上启用 `mjsip.atd.compactAnswer`。只对符合条件的中文普通问答提示先答重点、尽量一至两短句。不会硬截文本，也不更改输出上限 |

切回原策略时设置 `ATD_TURN_POLICY=standard`，清除另行注入的实验参数，在空闲时重启该实例。切换策略不变更模型、计价或历史占用。故障处理不依赖短答开关，见[完整状态表](../architecture/atd-failures.md)。

### 分开验证话轮与首段策略

先锁定相同模型、输入、编码、缓冲与音色，再按[参数依赖](configuration.md)在 `-jar` 之前单独增加一个 JVM 开关。用 `deploy/java-atd.sh` 时，可在该进程的 `JAVA_TOOL_OPTIONS` 中追加一个选项。不要覆盖原有选项或调整全局环境。

| 开关 | 应观察的结果 | 需要退回原策略的信号 |
|---|---|---|
| `-Dmjsip.atd.focusAfterAudio=true` | 普通追问明确打断已发声的回答后优先答当前问题 | 已撤回的目标复活、回答旧问题或丢失必要背景 |
| `-Dmjsip.atd.firstQuestion=true` | 普通首问在更新覆盖后开始准备，实收首声提前 | 草稿过期、完整问句未确认就播音、平均请求提早但实际首声没有改善 |
| `-Dmjsip.atd.measuredEnd=true` | 稳定的中等置信问句少等一拍 | 低置信提前结束，或停顿后数字、条件、改口丢失 |
| `-Dmjsip.atd.responsivePause=true` | 接听端旧声更早停止，误判后原答能恢复 | 附和误清队、旧声回流、弱声接不住。与旧策略对照时每次只开一种暂停逻辑 |
| `-Dmjsip.atd.dynamicEnd=true` | 满足条件的同一问句提前提交 | 吞掉声音较弱的尾字或改口 |
| `-Dmjsip.atd.previewHead=true` | 正式请求等待已有合成的时间缩短 | 抢占识别、重复合成或文字不一致 |
| `-Dmjsip.atd.trimFirst=true` | 电话实收正文起声提前且首字完整 | 弱辅音或音节开头被切掉 |
| `-Dmjsip.atd.localAck=true` | 慢回答前先听到一次短语 | 盖住正文、普通快答也插入或被写进历史 |
| `-Dmjsip.atd.bargeGuard=true` | 清晰短问能暂停，单独附和能继续播 | 误停、恢复抖动或明确停止指令变慢 |
| `-Dmjsip.atd.contextFocus=true` | 只沿用当前意图和已交付内容 | 沿用已撤销字段、跳过业务限制或凭空代办 |
| `-Dmjsip.atd.dualTurn=true` | Java 让 ASR 和 ATD 各自提供句末依据。显式 `MJSIP_ATD_TURN_MODE=asr` 时不启动判轮连接，`required` 时恢复原协议和就绪约束 |
| `-Dmjsip.atd.idleCatchUp=true` | 原固定缓冲的直连 9989 经过长数字静音时同步送入一包已积压的静音，缩小下一句到达输入端的时差 | 输入少包、乱序、弱声变化、非静音内容误入或同条件未缩短实际等待 |
| `-Dmjsip.atd.freshTail=true` | 追问可提前补查末音，续说时跳过尚未开始的旧停顿复核 | 有效定稿延迟、吞尾字、识别漏段或消耗没有改善 |

### 关闭与恢复可选检测器

双路运行时，跟踪 `detector_ready` 和 `asr_fallback`。按输入音频计，未握手或运行中落后超过 1280 毫秒即交给本通的独立识别。已握手且首拍尚未到达的连接可在开通后 3.2 秒内追赶。`detector_warming` 期间仅校验过期数据，落后缩至 640 毫秒内时记录 `detector_current`。识别持续工作，无需等检测器恢复。

独立运行时保留声音推理、计量、数据库和原有电话参数。只启动声音推理与 Java，在调用 `deploy/java-atd.sh` 前导出 `MJSIP_ATD_TURN_MODE=asr`。独立核验声音依赖时可给 `inference/check_runtime.py` 加 `--without-detector`。检查 `asr_only` 和一次正式下行，确认检测端口无连接。切回 `dual` 前完整核对检测器的依赖与路由，检测器就绪后从新通话开始联合判断。受管入口从其私有目录的 `turn-mode` 读取相同模式，通过独立的 `atd-ready` 许可判断每通是否接入检测器。改模式需先排空再启动。

`firstQuestion` 开启时，文字组件可能在正式判停前收到已有两份一致转写的问句。使用外部模型须先确认该工作流的外发范围和费用授权。取消草稿不会撤回已经送达的文字或已发生的费用。仅允许本机单稿起草的选项不改变这条授权边界。

撤掉对应 JVM 参数、排空后只重启本实例，核对实际启动参数与实收语音。关闭时序选项不会撤销回答授权和业务证据检查。不需要变更模型、数据库表或路由。回退整个制品时使用已经核验的上一版和配套参数。

## 5. 就绪、故障和回退

```bash
curl -fsS http://127.0.0.1:19300/health
curl -fsS http://127.0.0.1:19372/health
curl -fsS http://127.0.0.1:19792/healthz
curl -fsS http://127.0.0.1:19792/actuator/health
curl -fsS -o /dev/null http://127.0.0.1:19792/actuator/prometheus
curl -fsS http://127.0.0.1:19792/v1/sessions
```

- 判轮返回 `atd-detector/1`，预热完成、`ok=true`、`sessions=0` 且 `draining=false` 时可接入单席。语音推理返回 `atd-inference/1`，输入 16 kHz，输出 24 kHz。
- 进程健康不等于模型配置生效。每通还要核对语音协议并加载有效的数据库配置。强制模式须建立判轮连接，双路模式还应核实失联时的降级事件。启用前使用隔离账号和合成输入核实首次送音、续说、打断、同通重问和挂断清理。未授权外发时只使用回环替身。
- 配置缺失、停用或协议不匹配不自动退回兼容通道。无额度、模型流异常或合成失败时，检查 `atd_model_request` 和当前配置。`RESERVED` 表示待清算，`UNKNOWN` 表示用量不明，不能直接冲销。
- 停止接收新来电，核对会话排空后再终止本次启动的 Java 与两个推理进程。本机专库仅在无其他使用方时，用初始化时相同的三个变量执行 `bash deploy/mysql/local.sh stop`。
- 旧路由仅在明确选择 `MJSIP_ATD_CONTROL=legacy` 后，配合原 9300、9372 双 WebSocket 和原模型绑定使用。切换时移除新模式的端口及凭据设置。评测适配器 `AtdEvaluation` 保留原工作台签发的绑定，拒绝借用 Java 电话账户。
