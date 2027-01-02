# 来电人声、声纹与受话人判断

[部署入口](README.md) · [参数表](configuration.md) · [协议](../atd-cascade.md) · [运行状态](../verification/README.md)

适用于 Java 控制的电话。WebRTC VAD 使用 8 kHz 电话参考。基础包默认关闭下列三项，可独立启用。[原生媒体包](optional-media.md)可内置 libfvad，观察与均衡模式不要求单独指定外部库。声纹和受话人判断仍需显式启用。停止接入新通话、等在途通话结束后，使用已验证的参数和配套库启动。兼容通道不读取这些选项。主识别、短段识别、回声过滤与原有 Fish ATD 判轮不依赖它们。

## 上行人声

从 [libfvad](https://github.com/dpirch/libfvad/tree/532ab666c20d3cfda38bca63abbb0f152706c369) 准备该提交的源码目录。遵循其 LICENSE、PATENTS 和原始版权说明。使用本地 JDK 21 和 C 编译器，不随网关分发原生二进制。只加载经部署方验证的本机库。

```bash
bash scripts/build-webrtc-vad.sh "$LIBFVAD_SOURCE"
export MJSIP_ATD_VAD_LIBRARY="$PWD/target/libmjsip_vad.dylib"
export MJSIP_ATD_ADDRESSEE=on
```

Linux 后缀为 `.so`。WebRTC VAD 在回声处理后逐帧观察 8 kHz PCM16LE，每帧 20 ms、模式 1。仅整帧绝对值均不超过 8 的数字静音在 VAD 内部归零。连续两个阳性确认起声，连续三个阴性确认停声，时间回指连续段的第一帧。内部尾部延续仍在，停声位置不可替代人工标注。每通最多记 128 对边界，超出记录一次 `vad_limit`。判定状态仍继续更新。挂断时尚未闭合的段不伪造停声。

这些边界只代表 WebRTC VAD。均衡模式下，Java 在同一帧上还结合 TinySilero、过零率和增益前的平均绝对幅度判断近端起声。两路支持时按噪声底将门槛限制在 12–115。任一检测器不可用时按原始幅度门槛 115 判断。补偿音和纯回声不更新底噪。连续近端人声、判轮和实际暂停分别计数，见[播放路径](../architecture/playback.md)。

新起声和近端幅度共同触发现有末音复核。只有启用低延迟、重叠、可逆暂停及 `bargeGuard`，正文播放中、非弱声、连续近端、短稿明确叫停或改口且有新鲜 ATD 支持才允许提前冻结。不得凭此新证据清队。缺库或分类失败记录 `vad_unavailable`，回到原近端路径。

## 通内主讲人

复用本机声音环境中的 sherpa-onnx、NumPy、aiohttp。单独启动受限回环服务，仅加载可信的[中文 CAM++ ONNX 权重](https://github.com/k2-fsa/sherpa-onnx/releases/tag/speaker-recongition-models)。文件 `3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx` 的 SHA-256 为 `e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25`。

```bash
python3 -B inference/speaker.py --model "$CAMPLUS_MODEL" --port 19383
```

在另一个终端，保留本机已有网关配置及选定的 VAD、受话人开关。端口应专用，仅绑定回环。Java 不使用外部代理，不发送用户标识。服务只对比本次请求中的片段，无持久化。启动前确认端口归属，禁止把服务反向代理至公网。

```bash
export MJSIP_ATD_SPEAKER_PORT=19383
bash deploy/java-atd.sh
```

参考限第一轮已确认、无回声命中、无播放竞争且累计有效声至少 1.6 秒的窗口，最长四秒。这只能降低被污染风险，不能证明录音是单人。每个后续窗口累计 800 ms 有效声后首查，此后至少再累计 600 ms 才能再查，只容许一个在途请求。超时 350 ms，回调时媒体进度已超出 360 ms 则丢弃。挂断、旧窗口或交接使原回调失效。明确换人并提交后冻结本通参考，后续保持身份未知。“换我来接电话”属于交接，“别换人接听”和“换我来接孩子”不应冻结参考。参考不跨通，不作为认证。

余弦相似度小于 0.20 为疑似不同，说话相似度达到 0.55 为相似，中间保持未知。不同提示最多有效至片段结束后 620 ms。参数为保守初值，未做真实电话标定。受话人规则结合当前短稿、原问题和已播文字，声纹不同仅能辅助识别现场动作。启用受话人和打断保护时，称呼后只有“你、您、麻烦、请”等未完片段时暂不清队。

正在播报时，尚缺动作的“把、将”字句分三种情况处理。时限均从同一次近端起声算起，转写覆盖位置距当前超过 640 ms 则退出本项保护。

| 受话人证据 | 最晚复核到 |
|---|---:|
| 称呼和不完整请托 | 2,200 ms |
| 已有受词，最近 180 ms 仍有近端发声 | 2,840 ms |
| 相邻两份未完主稿都含受词，后一份继续补充，覆盖向前推进不超过 640 ms，距末声不超过 320 ms | 3,480 ms |

后一份主稿必须更长并保留前一份文字。唯一允许的修订是“把、将”后刚听到一个字时，这个字可随下一个音节改写，前面的称呼和句式必须不变。这些时限只限制提前清队。短段识别、重复回调和等长修改不能单独取得第三档保护。保护不延长停播，不把不完整片段判为旁话。明确叫停、改口与已确认请求优先。单独的停声、称呼、声纹或 `taken` 无权授权执行任务。

移除需要回退的单项环境变量并排空重启。停用声纹后再停止其独立进程。验证从合成通话追踪确认信号，在 `speaker_unavailable` 后仍应能继续通话。原生 VAD 预检和声纹回环用 [独立探针](../../tests/media/CallerEvidenceProbe.java)，三个样本均需至少三秒、16 kHz、单声道 PCM16LE，依次为主讲人参考、同人不同句和其他人。

```bash
javac -encoding UTF-8 -cp target/classes -d target/test-classes tests/media/CallerEvidenceProbe.java
java -cp target/classes:target/test-classes com.remond.speechgateway.provider.atd.CallerEvidenceProbe \
  "$MJSIP_ATD_VAD_LIBRARY" "$MJSIP_ATD_SPEAKER_PORT" "$REFERENCE" "$SAME" "$OTHER"
```

## VoxLock 离线对照

只用于已知同一上行有两位说话人的授权混音。下载并验证 [VoxLock 1.1.1 的 sherpa-onnx INT8 包](https://k2-fsa.github.io/sherpa/onnx/speech-enhancement/voxlock.html)，目录中应有 `enroll.onnx` 和 `chunk_int8.onnx`。使用现有 ONNX Runtime 环境。输入同为 16 kHz 单声道 PCM16LE，参考开头三秒必须是独立清晰目标音。叠说输入最长三十秒。不能用 CAM++ 向量代替注册音。

```bash
python3 -B inference/voxlock_compare.py --models "$VOXLOCK_DIR" --reference "$REFERENCE" \
  --overlap "$MIXED" --output "$NEW_WAV"
```

仅创建新的对照文件，原文件保持不动。挂载至任意在线识别、清队或办理路径之前，应分别核对目标语音、非目标残留、否定和数字。对照稿不可自动覆盖原稿。
