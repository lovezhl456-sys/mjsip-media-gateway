# 可选媒体组件与独立文字管道

[部署入口](README.md) · [配置表](configuration.md) · [验证入口](../verification/README.md#可选媒体与直连验证) · [直连分机](../direct-local.md)

## 来电降噪的数据流

```mermaid
flowchart LR
    A["电话上行 · 8 kHz / 20 ms"] --> B["Java 会话"]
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

[UplinkDenoiser](../../src/main/java/com/remond/speechgateway/media/UplinkDenoiser.java)在私有帧副本上工作。[原生库](../../native/uplink-denoise/src/lib.rs)将每个 320 字节的单声道 PCM16LE 帧分成两个 10 ms 块，以 48 kHz 处理后转回 8 kHz。保留原媒体周期和时间戳。短缺帧用静音推进滤波状态，丢弃填充输出。输入切换、媒体周期倒退、相隔超过 3 个周期或采集间隔达到 80 ms 时重建状态。挂断后销毁句柄。

### 构建、开启与回退

在 macOS arm64 准备 JDK 21、Rust、Cargo 和带 JNI 头文件的 C 编译环境。先完成[网关构建](reproduce.md)。以下命令从仓库根执行，`clean` 会清除 `target/`，应在构建动态库之前执行。

```bash
./scripts/build-uplink-denoise.sh
MJSIP_DENOISE_LIBRARY="$PWD/target/libmjsip_uplink_denoise.dylib" \
  ./scripts/mvnw -pl src -am -Dtest=UplinkDenoiserTest -Dsurefire.failIfNoSpecifiedTests=false test
```

[构建脚本](../../scripts/build-uplink-denoise.sh)使用 [Cargo.lock](../../native/uplink-denoise/Cargo.lock) 锁定依赖。默认测试排除原生用例。指定有效库后，测试应同时覆盖原声、异常帧回退、短缺帧和输入切换。缺少依赖缓存时须先准备依赖。

- 直接运行 JAR 时，给进程设置 `MJSIP_DENOISE_LIBRARY` 的绝对路径，并在已有路由设置 `gateway.routing.routes.<分机>.uplink-denoise=true`。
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
