# Fish ATD 与 TEN Q4 句末复核

[Java 部署](java-control.md) · [参数表](configuration.md) · [话轮状态](../architecture/turns.md) · [事件复核](../verification/README.md)

**默认关闭。** 适用于本机 Java 控制、Fish ATD 启用且有可用中间稿的 9989。不连接外部文字服务，不改变正式模型、费用、承接语或 SIP 协议。旧版双 WebSocket 和纯 ASR 路径不使用 TEN。受管日常安装不会自动带入本页的本机服务或试验环境变量。

## 本机模型与许可

Powered by ten-turn-detection

使用 [TEN 原模型](https://huggingface.co/TEN-framework/TEN_Turn_Detection) 的第三方 [Mungert Q4_K_M](https://huggingface.co/Mungert/TEN_Turn_Detection-GGUF/tree/997cf1162e58e7607340bd4053306d3ac5bfb3c6)。模型与量化仓库的元数据不能代替[项目许可](https://github.com/TEN-framework/ten-turn-detection/blob/main/LICENSE)。分发、端侧和商业使用先核对上游附加条款。本仓库只提供本机接口，不分发权重和第三方运行时。

- 文件 `TEN_Turn_Detection-q4_k_m.gguf`，4,777,648,704 字节，SHA-256 为 `ae0c14af2f9e4b4589c9877ec0cc3df90489464c3fae467dca2eeb4eabd014bc`。磁盘大小不能代表推理内存。
- 另备 Bash、OpenSSL、shasum 与能识别[启动脚本](../../deploy/phone-ten.sh)参数的 [llama-server](https://github.com/ggml-org/llama.cpp/blob/master/tools/server/README.md)。选择回环专用端口，避免与模型网关、承接语、声纹及其他服务重合。
- 在仓库外使用当前用户独占、权限 700 的绝对目录。将权重放入该目录，避免使用符号链接。`prepare` 只校验本地权重并创建或核验独立口令 `ten.key`（600）。不得向其他服务复用口令，也不要将该目录放入站点、制品或 Git。

## 启动与停用

两个终端使用 Bash 在网关仓库根目录执行。第一终端设置两个绝对路径，在语音环境以外单独运行。服务只占一个槽，512 token 上下文，关闭界面、日志和工具入口。启动时会重新核验文件摘要。

```bash
: "${MJSIP_ATD_TEN_DIR:?请设置模型目录}"
: "${ATD_LLAMA_SERVER:?请设置 llama-server 可执行文件}"
export MJSIP_ATD_TEN_DIR ATD_LLAMA_SERVER
export MJSIP_ATD_TEN_PORT=19384
bash deploy/phone-ten.sh prepare && bash deploy/phone-ten.sh serve
```

第二终端保留独立 Java 入口所需的已验证 JAR、专库、模型和所选话轮参数，并指向同一口令目录。先在隔离来电中观察。

```bash
: "${MJSIP_ATD_TEN_DIR:?请指定同一模型目录}"
export MJSIP_ATD_TEN_DIR MJSIP_ATD_TEN_PORT=19384
export MJSIP_ATD_TEN_MODE=shadow
curl -q --noproxy '*' -fsS http://127.0.0.1:19384/health
bash deploy/java-atd.sh
```

- `shadow` 只记标签和建议等待。`guard` 只允许匹配的 `unfinished` 延后一次提交。`wait` 只记录，明确的等待请求沿用原话轮规则。`finished` 不能提前接话。标签不决定打断、清队、主讲人或业务办理。
- 健康检查只说明服务可用。以当前通话的 `ten_request`、标签及实际提交顺序核对模型和权限。切换前排空，在 Java 终端修改模式后重新启动。回退为 `off`，验证原链路后再关闭独立 TEN 服务。关闭开关本身不会释放另一个进程的权重。
- 缺口令、端口非法或模式不适用时不装配。已装配的服务断开、回调迟到、标签异常或结果未到均沿用原提交时机，不向正式回答端重试。出现资源争用先停用选配模型，保留原电话入口。

## 离线复测

[TenReview](../../tests/turn/TenReview.java) 复用正式适配器。每行 JSON 仅提供匿名 `id`、`expected` 和单条 `text`。期望值支持 `finished`、`unfinished`、`wait` 和只供观察的 `backchannel`。只使用获准文本，结果文件必须不存在。下列命令从已验收的整包提取 Java 依赖到空白的私有测试目录，不修改包或在线服务。

```bash
: "${TEN_REVIEW_DIR:?指定仓外新建空目录的绝对路径}"
: "${TEN_INPUT:?指定已授权的 JSONL 输入}"
(
  set -eu
  umask 077
  source scripts/toolchain.sh
  jar_path="$PWD/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
  runner="$PWD/tests/turn/TenReview.java"
  cd "$TEN_REVIEW_DIR"
  jar xf "$jar_path" BOOT-INF/lib
  javac -encoding UTF-8 -cp 'BOOT-INF/lib/*' -d . "$runner"
  java -cp '.:BOOT-INF/lib/*' TenReview "$TEN_INPUT" result.jsonl
)
```

输出不含转写，`us` 为适配器端到端微秒，失败保留 `unknown`。原始标签复测不执行电话切窗或保护逻辑。电话验收要用同输入的开关配对，分开对比提前提交、实际听到的抢答、正常答复等待和资源占用。

## 两段合成输入合为一问的实拨核对

在隔离库按[电话验证](../verification/README.md)准备本机测试席位，两组分别使用同一份合成输入和同一编码。将 [拨测工具](../../tests/media/atd_gpt_phone.py) 的两组输出按组名放在仓外私有目录的 `off`、`guard` 子目录。显式指定应当合并为一问的匿名题号。不要混入独立追问、附和或旁话。

```bash
: "${TEN_CALLS:?两组输出的父目录}" "${CASE_ID:?单问续说题号}"
python3 -B tests/turn/score_pairs.py "$TEN_CALLS" --cases "$CASE_ID"
python3 -B -m unittest discover -s tests/turn -p 'test_*.py'
```

[配对工具](../../tests/turn/score_pairs.py) 核对录音摘要、清单、计划输入、释放和链路完整性。以第二段实发末声为界，分别计数窗口内提前提交和下行有声。缺音、未提交、多次提交和故障单列。仅两边各正常提交一次并有实收时，统计首声等待的逐题差值中位数。该工具衡量提前出声，不把承接语或发送回执解释为完整正文，也不评价语义。
