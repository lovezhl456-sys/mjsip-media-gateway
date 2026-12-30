# 本机模型推理端

同一个 Python 虚拟环境运行两个独立进程。判轮进程保留模型自身流式解码所需的上下文。语音进程接收独立的识别窗口或合成分句。Java 管理业务话轮、识别窗口、优先级、文字生成、预合成许可、对话历史、费用和播放。

## 设备预热

判轮仅预计算全零输入，新通话的真实前视数据始终单独处理。健康检查的 `preparing` 表示仍在预热，`ok` 表示是否可供推理。8 位判轮可设置 `FISH_ATD_RESIDENT=on` 请求 5 GiB 常驻额度。声音进程可加 `--resident` 让主识别与合成共享 1536 MiB 常驻额度。两项默认均关闭，仅作用于各自进程。需要事先确认机器有内存余量。

## 依赖与入口

使用 Apple Silicon 与可访问 Metal 的环境。设置 `FISH_ROOT` 为包含 `realtime` 和 `local_mac` 的 Fish 工程绝对路径。需要本机已有的 `atd_mlx.py`、`cascade/acoustics.py`、模型权重和虚拟环境。单独检出网关无法获得这些文件。

默认解释器为 `$FISH_ROOT/local_mac/vendor/AmphionLive/mac/.venv/bin/python`。可用 `VOICE_MODEL_PYTHON` 指定另一套兼容解释器的绝对路径。两个入口使用同一解释器。运行依赖包括 Python 3.12、aiohttp、NumPy、PyTorch、MLX、MLX LM、MLX Audio、Sherpa-ONNX 与语音前处理依赖。该目录名含 AmphionLive，仅复用其语音运行环境，不加载 AmphionLive 语音理解模型。

### 构建前离线核对

单独检出 Fish Realtime 的上游版本无法还原本机适配层。部署时还要提供 `local_mac/atd_mlx.py`、`local_mac/cascade/acoustics.py` 以及它们依赖的音频处理、数字读法和模型解码文件。[参考清单](runtime-reference.json) 记录 Fish 上游版本、可确认的模型版本、相对文件名、SHA-256 及关键 Python 包版本。清单不包含外部实现、模型或凭据。

从网关根目录运行[离线检查器](check_runtime.py)。使用和启动脚本相同的解释器。换机器时只需指向配套的外置根目录和解释器，不要求原主机路径或 Git 元数据。

```bash
: "${FISH_ROOT:?请指定配套 Fish 根目录}"
model_python="${VOICE_MODEL_PYTHON:-$FISH_ROOT/local_mac/vendor/AmphionLive/mac/.venv/bin/python}"
"$model_python" -I -B inference/check_runtime.py --root "$FISH_ROOT"
```

默认检查外置 Python 源码、29 个关键发行包的版本，以及以下模型与语言资源。小文件验证 SHA-256。超过 8 MiB 的文件只核大小、文件头可读性及 SafeTensors 数据范围。首次部署或更换权重时在命令末尾加 `--full`，顺序读取约 11.3 GB 做完整摘要核对。避免与时延压测同时运行。

| 用途 | 需提供的主要文件 |
|---|---|
| 判轮 | `realtime1-mini-atd` 的配置、梅尔校准、索引、两个权重分片和流式解码源码 |
| 主转写 | `Qwen3-ASR-0.6B-8bit` 的模型、词表、分词规则和预处理配置 |
| 短段转写 | `SenseVoiceSmall-int8` 的 `model.int8.onnx` 与 `tokens.txt` |
| 合成 | `Kokoro-82M-bf16` 主模型、中文 `zf_xiaoxiao` 和英文 `af_heart` 音色。预热同时使用中英文，解释器内还须提供 Misaki 词典与 `en-core-web-sm` |

检查器只读本机文件和当前解释器的发行包信息，不加载推理框架、联网、启动进程或改写依赖。退出码 0 表示与参考清单一致，1 表示存在差异，2 表示参数或根目录不正确。不同版本的兼容性仍需另行验证，现有启动脚本不会强制执行此检查。即使完整摘要一致，也不能证明原生库、Metal、模型输出或实际电话质量可用。

在网关目录分别启动两个进程。给每个终端设置相同的 `FISH_ROOT`。脚本只向模型进程传递本机计算所需的环境，不传数据库密码、文字模型密钥或代理配置。

```bash
bash inference/detector.sh --port 19300 --bits 8
```

```bash
bash inference/serve.sh --port 19372
```

## 主识别的计算调度

声音端单独启动时默认使用原模型的 `stream_generate`。如需合并短窗推理中的设备提交，在 `bash inference/serve.sh --port 19372` 后追加 `--deferred-asr`。`GET /health` 的 `asr_decode` 分别返回 `standard` 或 `deferred`。选项在加载模型时生效，重启声音服务时移除即可恢复默认。使用该选项前按上节核对运行库和权重。加载时 [解码器](asr_decoder.py) 还要核对三项 MLX 包版本与模型接口，不兼容则启动失败。

仅处理未指定语言、16 kHz 单声道不超过 7 秒、最多 96 词元、提示长度为 2 至 2048 词元的窗口。其余请求仍由原模型逐词生成。保留音频特征、输入嵌入、预填充和最后一词的计算形状，按顺序取最大概率词元。每次调用新建键值缓存，取到结束标记或到达上限即终止。调用方只读词号，按词检查取消。只保留设备分配器可以重用的内存，不把一句的识别状态用于下一句。短句复听、合成、模型参数和 Java 端判轮策略各自独立。

## 传输契约

全部接口只接受 `127.0.0.1`，Host 使用该地址与实际端口。带 Origin 的浏览器请求和压缩请求体会被拒绝。推理端不需要外网、计费账本、密钥库或数据库连接。

| 入口 | 请求 | 响应 |
|---|---|---|
| 判轮 GET /health | 本机 HTTP | 协议 `atd-detector/1`，含 tick_ms、text_bits、sessions、draining |
| 判轮 WS /v1/atd/session?sr=16000 | 二进制 16 kHz 单声道小端 PCM16 和文本消息 `{"type":"playing","value":true}` 或 `false` | 首条为 ready，随后每 320 毫秒一条 tick。需 240 个采样点前视，端点只传标签、概率、播放状态和可选的模型重置元数据，不产生业务 events |
| 语音 GET /health | 本机 HTTP | 协议 `atd-inference/1`，含 input_hz、output_hz 和三个模型名 |
| 语音 POST /v1/asr | 16 kHz 单声道小端 PCM16 完整窗口，不带 WAV 头 | Qwen3-ASR 主转写，JSON 字段 `text` |
| 语音 POST /v1/short-asr | 同上 | SenseVoice 短转写，JSON 字段 `text`，不判定业务意图 |
| 语音 POST /v1/tts | `application/json`，字段为 text、lang 和 speed，文本最长 1,500 字符，语言 zh 或 en，速度 1.0 或 0.7 | Kokoro 24 kHz 单声道小端 PCM16，最长 36 秒，不含头部 |

HTTP 音频类型为 `application/octet-stream`。POST 需提供 Content-Length，输入音频按 640 字节的 20 毫秒帧对齐，窗口最长 90 秒。单条请求只针对一份音频或一段文字。Java 在收到结果后仍需确认该请求所属代次和播放许可。

判轮仅一席。旧连接断开而设备仍在运算时，`draining=true`，新连接暂不能占用席位。主识别与合成共用串行 Metal 资源，短段识别独立使用 CPU。每种资源同时最多受理三个客户端请求。超额返回 503，语音请求超时返回 504。已开始且无法抢占的算子退出后才释放设备。空转写可以合法返回空字符串，空或全零合成不得作为成功的音频返回。
