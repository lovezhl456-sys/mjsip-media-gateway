import {steps,script,page,web,javaDoc,dailyDoc,legacyDoc} from './steps.js'

const independent={
 audio:page('启动语音服务','分两个终端预热语音服务','两个终端都从中控仓库启动，使用相同的 FISH_ROOT 和语音解释器。不要在这里加载数据库口令或文字密钥。','inference/README.md',[
  script('终端 A · Fish ATD',`: "\${FISH_ROOT:?模型工程}"
export FISH_ROOT
bash inference/detector.sh --port 19300 --bits 8`),
  script('终端 B · ASR 与 TTS',`: "\${FISH_ROOT:?模型工程}"
export FISH_ROOT
bash inference/serve.sh --port 19372`),
  script('终端 C · 等待两端完成预热',`curl -q --noproxy '*' -fsS http://127.0.0.1:19300/health
curl -q --noproxy '*' -fsS http://127.0.0.1:19372/health`),
  '可另选 --deferred-asr，但先确认运行库和模型兼容。判轮与声音常驻选项默认关闭，开启前要核对其他进程所需的统一内存。'
 ],'两个接口返回正确的协议和模型，ok 为真，判轮结束 preparing 状态。','查模型路径、Metal 可用性、端口归属和日志。19300 只接 Java 判轮协议，不可混入 9300。'),
 caller:page('人声与说话人','选配人声、受话人和声纹','模块均可独立关闭。若只需要标准链路，可直接跳过选配步骤。以下示例的变量须在对应终端导出。','docs/deployment/caller-evidence.md',[
  '原生媒体包已含 WebRTC VAD 和 TinySilero。基础包可单独编译 libfvad。受话人判断还需短段 ASR 与通内上下文。',
  script('Java 终端 · 选配 VAD 和受话人',`: "\${LIBFVAD_SOURCE:?指定 libfvad 固定版本源码}"
bash scripts/build-webrtc-vad.sh "$LIBFVAD_SOURCE"
export MJSIP_ATD_VAD_LIBRARY="$PWD/target/libmjsip_vad.dylib"
export MJSIP_ATD_ADDRESSEE=on`),
  '独立语音终端使用包含 sherpa-onnx 的解释器，CAMPLUS_MODEL 指向通过核验的中文 CAM++ ONNX 权重。声纹只对比本通片段，不跨通保留。',
  script('语音终端 · 主讲人比对',`: "\${CAMPLUS_MODEL:?本机 CAM++ 权重}"
python3 -B inference/speaker.py --model "$CAMPLUS_MODEL" --port 19383`),
  script('Java 终端 · 启用比对','export MJSIP_ATD_SPEAKER_PORT=19383'),
  'VoxLock 仅离线对照。输入为获准的 16 kHz 单声道 PCM16LE，独立目标参考至少 3 秒，叠说最长 30 秒。准备 enroll.onnx 与 chunk_int8.onnx，输出到新文件。',
  script('离线终端 · 目标语音提取',`: "\${VOXLOCK_DIR:?模型目录}" "\${REFERENCE:?主讲人参考}" "\${MIXED:?叠说样本}" "\${NEW_WAV:?新文件}"
python3 -B inference/voxlock_compare.py --models "$VOXLOCK_DIR" --reference "$REFERENCE" \\
  --overlap "$MIXED" --output "$NEW_WAV"`)
 ],'合成电话可见 vad_start、vad_end。主讲人需先取得有效参考。离线分离单独复核数字、否定和旁人残留。','缺库或超时退回原路径。移除对应环境变量后排空重启，再停止专用比对服务。'),
 ten:page('TEN Q4 判轮','启用本机文本判轮','默认 off。Java 模式需启用 Fish ATD，纯 ASR 模式跳过。先用 shadow 只记判断，独立验证后再评估 guard。两种模式都没有提前抢答、打断或授权办理的权限。','docs/deployment/ten-turn.md',[
  '准备 llama-server、OpenSSL、shasum 和仓外独占目录，权限 700。上游对终端托管与竞争性部署有额外限制，先核对使用范围，再放入 Mungert 的 TEN_Turn_Detection-q4_k_m.gguf。文件约 4.45 GiB，另需运行内存。模型不随仓库分发。',
  script('独立终端 · 校验并启动',`: "\${MJSIP_ATD_TEN_DIR:?私有模型目录}" "\${ATD_LLAMA_SERVER:?可执行文件绝对路径}"
export MJSIP_ATD_TEN_DIR ATD_LLAMA_SERVER
export MJSIP_ATD_TEN_PORT=19384
bash deploy/phone-ten.sh prepare && bash deploy/phone-ten.sh serve`),
  script('Java 终端 · 使用同一目录与端口',`: "\${MJSIP_ATD_TEN_DIR:?与判轮进程相同的私有目录}"
export MJSIP_ATD_TEN_DIR MJSIP_ATD_TEN_PORT=19384
export MJSIP_ATD_TEN_MODE=shadow
curl -q --noproxy '*' -fsS http://127.0.0.1:19384/health`),
  '先跑合成电话，核对 ten_request 与返回标签。guard 仅采纳同轮同稿的有效 unfinished，增加一次最多 320 ms 的静音等待。期间若客户再次开口，确认起声还需额外采样。wait 只记录。仅凭健康检查无法证明判轮已生效。',
  'Powered by ten-turn-detection · 仅在上游许可允许的范围内使用，分发或商用前复核。'
 ],'shadow 只标记 ten_shadow_hold。guard 可能记录 ten_hold，续说时撤销，未续说则按界限释放。','缺服务、文本变化或结果迟到时使用原决策。设 MJSIP_ATD_TEN_MODE=off，排空重启后再停止专用服务。'),
 java:page('启动中控','接通数据库、文字出口和 Java','以下使用已配置的独立 HTTPS 文字出口。检查授权和费率，确保日常或评测服务没有占用同一席位。',javaDoc,[
  '仅在 Java 终端加载本机专库生成的 gateway.env。使用其他专库时改由运行环境注入。绑定允许的 HTTPS 主机和库外密钥变量名，由凭据服务另行提供密钥值。',
  script('Java 终端 · 独立文字出口',`source scripts/toolchain.sh
source "$HOME/.local/share/voice-gateway-mysql/gateway.env"
: "\${MJSIP_ATD_LLM_HOST:?获准的主机名}" "\${MJSIP_ATD_LLM_KEY_ENV:?凭据变量名}"
export MJSIP_ATD_LLM_HOST MJSIP_ATD_LLM_KEY_ENV
export ATD_GATEWAY_JAR="$PWD/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
export ATD_TURN_POLICY=standard`),
  '接口须支持单候选流式文本，路径以 /chat/completions 结尾。使用统一网关的受管 9989 请选日常路径，由 8790 工作流负责授权与凭据。不要同时配置两套文字出口。',
  '默认 standard。需要动态确认和插话策略时改为 experience。若选配 0.5B 承接语，另备私有 MJSIP_ATD_ACK_DIR、llama-server 和 8790 的 mjsip.tts，在独立终端执行 bash deploy/phone-ack.sh prepare 后用 serve 启动，Java 同时导出该目录并选 experience。',
  script('Java 终端 · 确认前置项后启动','bash deploy/java-atd.sh')
 ],'JAR 与验收摘要一致，19792、15089、46200–46219 均绑定本机，模型、专库和所选策略匹配。','脚本默认查找 target/direct 制品。若路径错误，显式导出已验证的 ATD_GATEWAY_JAR。更换推理端口要同步 MJSIP_ATD_PORT 和 MJSIP_SPEECH_PORT。'),
}
const legacy={
 dual:page('旧版双 WebSocket','恢复兼容通道','仅用于已有配套扩展、获准文字服务和原版模型环境的系统。先排空本机 Java 控制实例。',legacyDoc,[
  '先根据兼容部署文档核对两个 JAR 和原版策略。主包提供 AtdEvaluation，另备经过协议验证的 target/direct/mjsip-media-gateway-direct.jar。标准构建不会创建直连目录。',
  script('中控仓库 · 核对直连制品',`source scripts/toolchain.sh
export JAVA_GATEWAY_ROOT="$PWD"
jar tf target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar | grep '/provider/atd/AtdEvaluation.class$'
jar tf target/direct/mjsip-media-gateway-direct.jar | grep '/provider/atd/AtdSpeechCall.class$'`),
  '终端 A 从中控根目录开始。使用原有私有账本路径、原总额与已授权的单通参数。兼容语音服务走 9372，判轮走 9300。核对配套的 9373、9374。',
  script('终端 A · 兼容适配器',`: "\${FISH_ROOT:?模型工程}" "\${PRIVATE_RUN_DIR:?已有私有账本目录}"
: "\${TOTAL_USD:?获准总额}" "\${CALL_USD:?单通参数}"
export JAVA_GATEWAY_ROOT="$PWD"
cd "$FISH_ROOT/local_mac" && ./fish-atd-cascade --java-project "$JAVA_GATEWAY_ROOT" \\
  --ledger "$PRIVATE_RUN_DIR/flash.jsonl" --max-usd "$TOTAL_USD" --per-call "$CALL_USD" \\
  --check-detector --preconnect`),
  '等待适配端全部就绪。第二个终端回到中控仓库，沿用相同的单通参数。不要用 deploy/java-atd.sh 启动兼容模式。',
  script('终端 B · 兼容入口',`: "\${CALL_USD:?与适配器一致的参数}"
source scripts/toolchain.sh
HTTP_BIND_IP=127.0.0.1 HTTP_PORT=19792 \\
SIP_BIND_IP=127.0.0.1 SIP_ADVERTISE_IP=127.0.0.1 SIP_PORT=15089 \\
RTP_BIND_IP=127.0.0.1 RTP_ADVERTISE_IP=127.0.0.1 RTP_MIN_PORT=46200 RTP_MAX_PORT=46219 \\
SPEECH_MODE=external MJSIP_ATD_CONTROL=legacy MJSIP_SPEECH_LIMIT="$CALL_USD" \\
MJSIP_ATD_PORT=9300 MJSIP_SPEECH_PORT=9372 java -jar target/direct/mjsip-media-gateway-direct.jar \\
  '--gateway.routing.routes[9989].mode=atd-cascade'`)
 ],'原版模型端口、握手与费用控制都正确，9989 进入 atd-cascade。','兼容依赖缺失时停止切换。不要让两套控制方式共用同一模型席位。')
}
const checks={
 verify:page('验收与试拨','确认能接、能听、能释放','从健康检查走到真实 SIP/RTP 回环。先用合成问题，正式文字出口的自检会产生用量。',javaDoc,[
  web,
  '受管模式从管理页查看本次自检时间、模型、发布号、承接语和回环用量。独立模式分别确认 19300、19372，兼容模式确认 9300、9372。只看端口可以连接不足以放行。',
  script('本机 SIP 终端 · 拨号地址','sip:9989@127.0.0.1:15089'),
  '在通话控制的「音频质量」先做 WebRTC 回环自检。该测试只收发合成音，无需麦克风或模型。确认实际 ICE 路径、双向收发和回执。日常网页试拨另走 WebSocket。',
  '用 PCMA 或 PCMU 建呼。启用扩展后可选宽带，在通话控制的「音频质量」核对实际格式。说半句再补数字，检查中控是否等到后半句。正文播放时明确叫停再改口，复听旧回答是否停下、改口是否保留、正文是否完整。最后挂断再拨一次。',
  '日常单席忙时第二通应返回 486。核对挂断后 sessions 释放、模型槽归还、用量结算。对照上行停声、承接语和第一段正文实收时间，避免将承接语算作正文。'
 ],'合成来电有双向声音，改口后无旧音，挂断后可再次接通。受管日常还需看到正式模型回执和版本。','能接无声先查 RTP 地址、编解码和音色。只有承接语时查文字首包、播放许可、TTS 和发送回执。'),
 rollback:page('停机与回退','排空通话，按版本恢复','先撤销新接听，保留旧安装清单、参数、运行时和制品。确认无活动通话和待处理请求后再切换。',dailyDoc,[
  web,
  '受管日常由电话管理页停止。发布失败时核对原版摘要与日常指针，确认发布器已经恢复配套运行时、模型与参数。不要改独立评测的 pair-current。',
  '独立部署先停止自己的 Java，再停止本次启动的判轮、语音与可选进程。通过原启动命令恢复上一份已验收的 JAR 和同版配置。兼容模式恢复旧双 WebSocket 和对应直连制品。',
  '仅回退 TEN 时先将 MJSIP_ATD_TEN_MODE 改为 off，排空并重启 Java 后停止它的独立服务。其余选配功能可逐项移除变量。保留共享模型网关、账本、未结算预占与历史记录。',
  '站点可单独恢复旧版静态文件清单，保留 archive 与 seat.json 映射。重新核对运行版本，复做合成回环再开放接听。'
 ],'原版本和参数恢复，新旧进程不争用同一端口，现有账本和评测指针不变。','无法核对旧版摘要或仍有通话时，保持当前实例和证据，暂停切换。')
}
export const pages={...steps,...independent,...legacy,...checks}
export const routes={
 daily:{label:'日常 9989',note:'由本机模型网关管理，按需启停',ids:['host','build','db','assets','managed','site','verify','rollback']},
 standalone:{label:'独立部署',note:'独立进程与专库，可单独验证 TEN、声纹和 VAD',ids:['host','build','db','assets','audio','caller','ten','java','verify','rollback']},
 legacy:{label:'兼容模式',note:'恢复已有的 9300 与 9372 双 WebSocket 服务',ids:['host','build','dual','verify','rollback']}
}
