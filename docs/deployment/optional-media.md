# 可选媒体组件与独立文字管道

[部署入口](README.md) · [配置表](configuration.md) · [验证入口](../verification/README.md#可选媒体与直连验证) · [直连分机](../direct-local.md)

## 实时媒体扩展

基础包提供 G.711、流式采样率转换与可选 Java 自适应缓冲。要同时使用 Opus、G.722、G.729、TinySilero、WebRTC VAD、AGC2 和自适应回声处理，按目标机器的平台构建原生包。功能开关见[配置表](configuration.md#实时媒体选项)，验收见[媒体回归](../verification/README.md#媒体回归)。

### 准备本机依赖

- 按[构建复现](reproduce.md)准备 JDK 21 和 Maven 依赖。在独立构建目录用 [Media Core 构建脚本](../../scripts/bootstrap-media-core.sh) 更新本地依赖。`g711-endpoints` 修正满幅与迟到边界，`audio-engine` 接入收发时钟和 RTCP，`wideband` 提供 G.722 和宽带按键协商，`udp-batch` 在非阻塞套接字按有限批次读取并提供换端核对。仅版本号相同的旧快照不够。
- 准备支持 Rust 2024 的 Cargo、C 编译器和本机开发头文件。按 [Cargo.lock](../../native/media-engine/Cargo.lock) 预先缓存依赖。构建只读该缓存。`audio-codec` 0.4.14 用于 G.722、G.729 与相应补偿，`sonora-agc2` 0.2.0 用于自动增益。上行降噪继续使用原 nnnoiseless 组件，按路由独立开启。
- `MJSIP_TINY_VAD_DIR` 指向 [Active Call 的媒体目录](https://github.com/miuda-ai/active-call/tree/6589106d700c07682a31dc1583c83a03810b5626/src/media/vad) 中 `src/media/vad`，默认取同级 `../active-call` 的该目录。使用提交 `6589106` 对应的 `simd.rs`、`utils.rs`、`tiny_silero.rs` 和 `silero_weights.bin`。`LIBFVAD_SOURCE` 必须指向 [libfvad 源码](https://github.com/dpirch/libfvad/tree/532ab666c20d3cfda38bca63abbb0f152706c369)。脚本核对源码和权重摘要。原生库链接了模型，运行端无需外部源码和权重目录。
- `MEDIA_DSP_PREFIX` 下需有 `include/opus`、`include/speex`、`lib/libopus.a`、`lib/libspeexdsp.a`。使用带 `opus_packet_has_lbrr` 的 libopus 1.6.1 和 SpeexDSP 1.2.1。macOS 默认 `/opt/homebrew`，Linux 默认 `/usr/local`，静态库须可链接进共享对象。构建与运行的架构、系统和小端字节序应一致。仅在本机 macOS arm64 完成实测。分发前核对依赖、模型及其许可。

```bash
source scripts/toolchain.sh
: "${LIBFVAD_SOURCE:?需要已核验源码目录}"
export LIBFVAD_SOURCE
./scripts/bootstrap-media-core.sh
java scripts/CheckGatewayBuild.java --dependencies
./scripts/mvnw -o -Pmedia-engine verify
java scripts/CheckGatewayBuild.java
```

[构建脚本](../../scripts/build-media-engine.sh)把平台库和摘要写入 `BOOT-INF/classes/native-media/`。普通构建会先移除扩展输出，防止沿用上一次的文件。用 [CheckGatewayBuild](../../scripts/CheckGatewayBuild.java) 校验同一份构建目录的接口、依赖、平台和库摘要。运行时只有随包且校验通过的库可由 `NativeMedia` 加载。组件故障不允许把已协商的宽带字节当 G.711 解码。

独立验证时从仓库根目录执行以下命令。基础 VAD 输入为每通独立的 16 kHz 单声道流，输入不足 512 个样本时没有新概率。短块累计到边界再出结果。每次创建通话时重建状态。

```bash
export TINY_VAD_DIR="${MJSIP_TINY_VAD_DIR:-$PWD/../active-call/src/media/vad}"
cargo test --manifest-path native/media-engine/Cargo.toml --locked --offline --release
cargo clippy --manifest-path native/media-engine/Cargo.toml --locked --offline --release --all-targets -- -D warnings
```

[构建适配器](../../native/media-engine/build.rs)核对[四项指纹](../../native/media-engine/vad.sha256)，只在 Cargo 输出目录移除依赖 Active Call 事件与音轨的测试模块声明，同时保留生产实现、权重和授权边界。宿主测试仍由上游工程执行。更新 VAD 版本时须同时核对许可、文件指纹、上游测试声明和本仓独立流式回归。

### 开启和回退

普通启动时在 `-jar` 前给出 JVM 选项。下列示例只在默认回环端口开启一个本地回声分机，运行前确认该实例的 HTTP、SIP 和媒体端口空闲。

```bash
java -Dmjsip.media.adaptive=true -Dmjsip.media.codecs=true -Dmjsip.media.frontend=balanced \
  -jar target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar \
  '--gateway.routing.routes[9901].mode=local-echo'
```

受管 `experience` 启动器检测到随包媒体库后添加同样的三项开关。`frontend` 实际处理的是 Java 控制模式下的电话。无原生库时可继续用 Java 缓冲和 G.711。现有 8 kHz 投影回声过滤仍生效。先在「通话控制 → 媒体缓冲」把目标线路调为固定、仅 G.711、基础近端判断，下一条腿生效。要撤销整包，先排空通话再恢复已校验的旧版程序和配套启动脚本。旧版不认识新的线路设置字段时，先在新版把全部项目恢复继承，并还原原有档位文件。

## 来电降噪的数据流

```mermaid
flowchart LR
    A["电话上行 · 8 或 16 kHz / 20 ms"] --> B["Java 会话"]
    B --> R["原始录音（按配置）"]
    B --> D{"已应答且路由开启降噪"}
    D -->|否| P["原声"]
    D -->|是| J["JNI · 每通独立状态"]
    J -->|正常| S["降噪后的电话帧"]
    J -->|失败| P
    S --> M["转换为路由采样率"]
    P --> M
    M --> U["识别或已连接的 Agent"]
```

[UplinkDenoiser](../../src/main/java/com/remond/speechgateway/media/UplinkDenoiser.java)在私有帧副本上工作。[原生库](../../native/uplink-denoise/src/lib.rs)将每个 320 或 640 字节的单声道 PCM16LE 帧分成两个 10 ms 块，经独立低通滤波，以 48 kHz 处理后转回原采样率。宽带优先使用 16 kHz 副本，处理后重新生成 8 kHz 参考。保留原媒体周期和时间戳。短缺帧用静音推进滤波状态，丢弃填充输出。采样率改变、输入切换、媒体周期倒退、相隔超过 3 个周期或采集间隔达到 80 ms 时重建状态。挂断后销毁句柄。

### 构建、开启与回退

在 macOS arm64 准备 JDK 21、Rust、Cargo 和带 JNI 头文件的 C 编译环境。先完成[网关构建](reproduce.md)。以下命令从仓库根执行，`clean` 会清除 `target/`，应在构建动态库之前执行。

```bash
cargo test --release --locked --offline --manifest-path native/uplink-denoise/Cargo.toml
./scripts/build-uplink-denoise.sh
MJSIP_DENOISE_LIBRARY="$PWD/target/libmjsip_uplink_denoise.dylib" \
  ./scripts/mvnw -pl src -am -Dtest=UplinkDenoiserTest -Dsurefire.failIfNoSpecifiedTests=false test
```

[构建脚本](../../scripts/build-uplink-denoise.sh)使用 [Cargo.lock](../../native/uplink-denoise/Cargo.lock) 锁定依赖。默认测试排除原生用例。指定有效库后，测试应同时覆盖原声、异常帧回退、短缺帧和输入切换。缺少依赖缓存时须先准备依赖。

- 基础包直接运行 JAR 时，给进程设置 `MJSIP_DENOISE_LIBRARY` 的绝对路径，并在已有路由设置 `gateway.routing.routes.<分机>.uplink-denoise=true`。原生媒体包已经包含同一降噪库，不设外部路径也能加载。只有缺失原生宽带副本时才处理窄带输入。激活双轨录音白名单并协商单腿宽带时，录音目录可同时包含 8 kHz 的 `call.wav` 和 16 kHz 的 `call-16k.wav`。两者通道顺序相同，左侧上行、右侧下行，采集点为接收端和已确认发送端。`status.json` 中 `wide_rx_frames`、`wide_tx_frames` 计入真实宽带帧。补齐的窄带帧升采样后不计为原生宽带。
- 相邻 `mjsip-call-test` 的统一启动器支持 `MJSIP_DENOISE_ROUTES=9904`、`9900` 或 `9904,9900`。将同版动态库置于 JAR 旁，或显式提供绝对路径。在拨测目录运行 `MJSIP_DENOISE_ROUTES=9904 ./start.command full` 仅对相应配置生效。
- 默认关闭。库不可加载、输入帧格式不符或处理返回失败时，本通后续帧保持原声。排空已有通话，再清除启动器变量或关闭路由并重启。加载失败的库也需重启才能重新加载。
- 在已启用 Voice Trace 的拨测中，挂断事件 `uplink.denoise_summary` 分开记录处理帧、原声帧与回退帧。回退帧已计入原声。`processing_p95_us` 是成功帧处理耗时的分桶上界，常规桶宽 25 微秒，无成功帧时省略。该指标无法推断来电人的听感或识别准确率。

### 受控采音

[采音工具](../../scripts/capture-uplink.mjs)使用 Node.js 24 和本机回环地址。只用于获准录音的合成拨测。先确认 9904 或 9900 测试会话已建立且没有 Agent 占用媒体连接，再传入 HTTP 端口、以 `probe-` 开头并带 32 位小写十六进制后缀的会话 ID、全新的目标文件名。

```bash
node scripts/capture-uplink.mjs 8088 "$PROBE_ID" "$PRIVATE_OUTPUT/call.wav"
```

工具只在连接期间采集该路由交给 Agent 的 PCM。按会话使用 8 或 16 kHz，序号与采集时间反映的缺口取较大值补静音。挂断或 Ctrl-C 后等待网关确认排空；只有收到正常关闭和 `capture complete` 且存在音频，才发布目标 WAV。断连或排空失败以非零退出，已经写入的内容留在权限为 0600 的 `*.partial.wav`。输出目录应在仓库外。

## Live 文字委派

[LiveTextController](../../src/main/java/com/remond/speechgateway/provider/openai/LiveTextController.java) 是按通话启动的本地子进程。使用 Live 原生发声时，调用方管理音频及模型传输，Java 复用 [LiveClientDialogue](../../src/main/java/com/remond/speechgateway/provider/openai/LiveClientDialogue.java) 管理转写片段、委派、取消和已播历史。此入口不监听 SIP，不调用合成器。常规网关启动和 9989 的 `voice-llm` 均不启动它。

```bash
java -Dloader.main=com.remond.speechgateway.provider.openai.LiveTextController \
  -cp target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher
```

标准输入、输出各为逐行 UTF-8 JSON，诊断写入标准错误。输入行上限 65,536 字节，输出行上限 131,072 字节，均含换行。启动后先核对握手。

```json
{"type":"ready","version":"mjsip-live-text-1"}
```

| 阶段 | 调用方发给 Java | Java 行为 |
|---|---|---|
| 转写 | `session.input_transcript.delta`，含 `event_id`、`start_ms`、`end_ms`、`delta` | 按事件去重，选择与委派时间相符的最近一句 |
| 委派 | `session.delegation.created`，含 `offset_ms` 和 `delegation`，目标为 `client` | 对有效 ID 返回 `request` 和 `messages`。最多等待 1.5 秒收齐转写，缺失则返回 `failed` |
| 文字结果 | `result`，含相同 `id` 和 `content` | 最多等待 16 秒。有效结果作为 `commentary` 返回，空白或超过 300 个 Java 字符单元的回答失败 |
| 发声回执 | `spoken`，含实际播出的 `text` | 只有实际发声内容记入助手历史。晚到的委派回执保留下一个问题的转写 |
| 打断与退出 | `interrupt` 或关闭输入管道 | 撤销在途任务，已发出的未完成请求按 ID 发出 `cancel`。旧结果无效，结束后释放执行线程和历史 |

调用方应将 `cancel` 传递给实际模型连接。每通使用独立进程，关闭后可回到原有 Live 语音路径。
