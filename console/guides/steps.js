// 只展示仓库里的部署步骤。所有参数在用户自己的终端提供，不从浏览器接收配置。
const script=(caption,code)=>({caption,code})
const page=(label,title,summary,doc,items,check,remedy)=>({label,title,summary,doc,items,check,remedy})
const buildDoc='docs/deployment/reproduce.md',javaDoc='docs/deployment/java-control.md'
const dailyDoc='docs/deployment/experience.md',legacyDoc='docs/deployment/README.md'
const dbDoc='deploy/mysql/README.md',voiceDoc='inference/README.md'
const initial=script('中控仓库 · 工具链',`source scripts/toolchain.sh
./scripts/mvnw -v
export MAVEN_REPO_LOCAL="\${MAVEN_REPO_LOCAL:-$PWD/.m2/repository}"
java scripts/CheckGatewayBuild.java --dependencies`)
const endpoints=script('本机终端 · 检查占用',`lsof -nP -iTCP:19792 -iTCP:19300 -iTCP:19372 -iUDP:15089
lsof -nP -iUDP:46200-46219`)
const web=script('本机终端 · Java 入口',`curl -q --noproxy '*' -fsS http://127.0.0.1:19792/healthz
curl -q --noproxy '*' -fsS http://127.0.0.1:19792/actuator/health
curl -q --noproxy '*' -fsS http://127.0.0.1:19792/v1/sessions`)
const profile=script('专库终端 · 只读核对',`bash deploy/mysql/local.sh admin <<'SQL'
SELECT profile_name,profile_version,model,enabled,budget_usd,
       call_limit_usd,allocated_usd FROM atd_model_profile;
SQL`)
export const steps={
 host:page('环境与依赖','核对本机环境和接听端口','这里部署一台 Mac 上的单路 9989。下列终端命令均按 Bash 编写，macOS 默认使用 zsh 时先运行 bash，再进入对应仓库。',buildDoc,[
  '使用 Apple Silicon 和可访问 Metal 的会话。准备 Git、tar、JDK 21、Maven 3.9、MySQL 8.4 和 Python 3.12。部署追踪站另需 Node.js 22+ 与本机 Nginx。',
  script('首次获取 · 已有检出可跳过',`git clone https://github.com/lovezhl456-sys/mjsip-media-gateway.git
cd mjsip-media-gateway
git rev-parse HEAD`),
  '公开仓库按版本发布。复现历史版本时，请先签出对应标签。受管安装需另备模型网关，单独接入请选独立部署。下列命令在中控仓库根目录运行。',
  initial,
  '配套工程包括打过补丁的 Media Core、MjSIP、Voice Trace SDK 和带 local_mac 的 Fish。全新机器缺少 Java 依赖时，先按下一步准备。权重、口令和运行库都在仓库外。',
  endpoints,
  '新部署应没有占用。更新现有系统时先从运行状态核对归属、通话和评测任务，保留原发布号、配套参数和制品摘要。'
 ],'Maven 使用 Java 21。确认 SIP 15089、RTP 46200–46219 与管理端 19792 的归属。','依赖检查失败时按下一步补齐。端口冲突时先查对应席位，勿终止未知进程。'),
 build:page('构建与验证','从源码构建 Java 制品','以独立的干净工作树构建。先识别缓存是否齐全，再执行一种构建方式。',buildDoc,[
  '依赖齐全时使用离线构建。Voice Trace SDK 0.1.2 即使在关闭追踪的环境中也要提供。',
  script('已有缓存 · 离线构建','./scripts/mvnw -o verify'),
  '首次构建时，MEDIA_CORE_SOURCE 指向 RestComm 源码，须包含提交 07b8703343708599f60af66bae62aded77ee81b5。VOICE_TRACE_SOURCE 指向独立的 Voice Trace SDK v0.1.2 仓库。MjSIP 由脚本获取，首次运行需要联网。',
  script('首次获取 SDK · 已有源码可跳过',`git clone --branch v0.1.2 --depth 1 https://github.com/lovezhl456-sys/voice-trace-sdk.git ../voice-trace-sdk
export VOICE_TRACE_SOURCE="$PWD/../voice-trace-sdk"`),
  script('首次安装 · 替代离线构建',`: "\${MEDIA_CORE_SOURCE:?指定 Media Core 根目录}" "\${VOICE_TRACE_SOURCE:?指定 SDK 工程根目录}"
export MEDIA_CORE_SOURCE
./scripts/bootstrap-media-core.sh --check-patches
./scripts/bootstrap-media-core.sh
./scripts/bootstrap-mjsip.sh
bash "$VOICE_TRACE_SOURCE/build.sh" "$MAVEN_REPO_LOCAL"
java scripts/CheckGatewayBuild.java --dependencies
./scripts/mvnw verify`),
  script('两种方式都要核对',`java scripts/CheckGatewayBuild.java
java scripts/CheckSurefireReports.java components/llm/target/surefire-reports
java scripts/CheckSurefireReports.java components/voice-test-ws/target/surefire-reports
python3 -B docs/check_docs.py
export ATD_GATEWAY_JAR="$PWD/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
shasum -a 256 "$ATD_GATEWAY_JAR"`)
 ],'构建成功，三组报告有效，网关包含同一次构建的 voice-llm、voice-test-ws、控制类和 JDBC 驱动。保存完整 SHA-256。','先核对 Maven 仓路径、SDK 版本和媒体补丁。只更新文字组件后须重新整包，不要清理在用的 target/direct。'),
 db:page('专库与额度','准备独立 MySQL 和模型配置','日常 9989 需要本机固定专库。独立部署可另选已有库。两种方式均需单独核对配置与权限。',dbDoc,[
  '仅首次空白部署执行 init。MYSQL_HOME 指向包含 bin/mysqld 和 bin/mysql 的安装目录。数据目录必须全新，父目录已存在。',
  script('新建本机专库 · 仅一次',`: "\${MYSQL_HOME:?指定 MySQL 安装根目录}"
export MYSQL_HOME
export ATD_MYSQL_DIR="$HOME/.local/share/voice-gateway-mysql"
export ATD_MYSQL_PORT=33393
bash deploy/mysql/local.sh init
bash deploy/mysql/local.sh start`),
  '已有专库跳过初始化，由管理员核对 deploy/mysql/schema.sql、diagnostics.sql 与最小权限。日常受管安装会核对上面的仓外目录、MySQL 安装位置和 33393 端口。不要改写现有实例标识。',
  profile,
  '新库初始记录禁用。日常安装先保持原状，在后面的受管安装步骤登记专用配置。独立运行时由管理员核对 endpoint、模型、费率、授权预算、单通上限、超时、输出上限和密钥变量名后，启用所选配置并递增版本。保留已预占金额。',
  '独立服务使用专用账号。远程库须验证 TLS 身份，运行环境注入 MJSIP_ATD_DB_URL、MJSIP_ATD_DB_USER、MJSIP_ATD_DB_PASSWORD、MJSIP_ATD_DB_PROFILE。不要把连接口令填入网页、源码或 SQL 示例。'
 ],'日常安装前应能核对原专库和表，已有受管服务不改配置。独立运行须确认已授权额度、版本、模型与文字出口一致。','接通被拒时查 enabled、版本、预占和日额度。不要重建账本或切到其他模型。'),
 assets:page('语音模型','核对四组语音资源','FISH_ROOT 指向包含 realtime 和 local_mac 的配套工程。先做离线检查，初装或换权重时做完整摘要核对。',voiceDoc,[
  '主判轮用 realtime1-mini-atd，主转写用 Qwen3-ASR-0.6B-8bit，短段转写用 SenseVoiceSmall-int8，合成用 Kokoro-82M-bf16。准备中英文音色、词典和配套解码文件。',
  script('中控仓库 · 离线检查',`: "\${FISH_ROOT:?指定 Fish 根目录}"
export FISH_ROOT
model_python="\${VOICE_MODEL_PYTHON:-$FISH_ROOT/local_mac/vendor/AmphionLive/mac/.venv/bin/python}"
"$model_python" -I -B inference/check_runtime.py --root "$FISH_ROOT" --full`),
  '推理环境需 MLX、MLX Audio、PyTorch、NumPy、aiohttp 和 Sherpa-ONNX 等。自备解释器用 VOICE_MODEL_PYTHON 绝对路径，核对 inference/runtime-reference.json。常规复检可去掉 --full。',
  '外部适配层包含 local_mac/atd_mlx.py 和 local_mac/cascade/acoustics.py。仅克隆上游 Fish 无法还原完整运行环境。'
 ],'适配代码、Python 包、四组权重和音色核验通过，推理环境可访问 Metal。','按清单恢复对应版本。缺少模型、解码文件或音色时停止接入，不在进程运行中覆盖。'),
 managed:page('受管安装与更新','用模型网关管理 9989','以下命令在配套 model-gateway 工程根目录执行。首次安装和已有版本更新分开操作。',dailyDoc,[
  '先部署本机 8790 模型网关并核对 mjsip.reply 工作流、受管专库、批准的文字模型和语音共享额度。受管 9989 使用 daily-gpt 与 mjsip_daily_gpt，模型凭据只由网关管理。自检会向正式文字模型发送合成问题并产生用量，须有对应授权。',
  script('已有安装 · 先核对状态','python3.12 -B scripts/telephone_admin.py status'),
  '新装或迁移模型网关时，先执行配置预检，确认工作流、授权的 GPT 型号、专库与预算映射。已有配置无需重复迁移。',
  script('模型网关仓库 · 检查工作流','python3.12 -B scripts/connect_voice_gpt.py'),
  '预检无误并确认迁移范围后，仅首次由管理员执行 python3.12 -B scripts/connect_voice_gpt.py --apply。该命令会修改工作流和额度配置，常规版本更新跳过。',
  '首次安装需要配套 scripts/telephone/README.md 指定的既有专库和语音资产、已验证 JAR、JDK、Python 环境及独立 0.5B 承接语资源。停机后准备，已安装的主机跳过此组。',
  script('首次安装 · 模型网关仓库',`: "\${JAVA_MAIN:?中控主线}" "\${FISH_ROOT:?模型工程}" "\${JAVA_HOME:?JDK 21}"
: "\${MYSQL_HOME:?MySQL 根目录}" "\${ATD_GATEWAY_JAR:?验收制品}"
python3.12 -B scripts/telephone/prepare.py --java "$JAVA_MAIN" --fish "$FISH_ROOT" \\
  --jdk "$JAVA_HOME" --mysql "$MYSQL_HOME"
python3.12 -B scripts/telephone/install.py --java "$JAVA_MAIN" --jar "$ATD_GATEWAY_JAR"`),
  '初次安装结束后，让受管席位保持 stopped。确认日常和固定评测两份 GPT 配置均在授权范围内、没有未结算调用，才能执行以下登记。使用已有工作流时跳过。',
  script('仅初装 · 登记日常与评测配置',`python3.12 -B scripts/telephone/register_gpt.py
python3.12 -B scripts/telephone_admin.py status`),
  '登记 mjsip_daily_gpt 和 mjsip_eval_gpt。两者通过本机 8790，日常和语音评测共享北京时间自然日限额。确认费率、用量和未结算预占，禁止用新增版本清零。',
  '已有安装使用已同步的 master 和相同 Git 树的验收目录。预先确认空闲、专库可用和合成回环外发授权。首次从受管 JDK 17 升级需追加 --jdk-home "$JAVA_HOME"。',
  script('更新已安装版本 · 会启动合成自检',`: "\${JAVA_MAIN:?已同步主线}" "\${VERIFIED_BUILD:?已验收工作树}" "\${VERIFIED_SHA256:?制品完整摘要}"
python3.12 -B scripts/telephone/publish_daily.py \\
  --java "$JAVA_MAIN" --build "$VERIFIED_BUILD" \\
  --sha256 "$VERIFIED_SHA256" --allow-gpt`),
  '在 127.0.0.1:8790 的电话管理页解锁，按需启动中控。监督进程启动声音、判轮、承接语与 Java。日常接听与独立评测互斥，保持评测版本指针不变。'
 ],'运行发布号和摘要相符，experience 策略与本机承接语符合安装清单，合成回环和正式用量回执通过。','发布核验未通过时保留旧指针。核对 8790、专库绑定、评测是否占用，以及声学资源和承接语素材。'),
 site:page('追踪站点','发布语音中控网站','诊断使用本机只读路由。语音测试通过单独的 WebSocket 路径拨打日常 9989，静态说明独立可读。','docs/deployment/diagnostics.md',[
  '新专库已建 atd_call_trace。原有专库由管理员核对 deploy/mysql/diagnostics.sql 并按实际账号授权。受管 Java 使用 MJSIP_ATD_DIAGNOSTICS=on、MJSIP_DIAGNOSTIC_RELEASE、mjsip_daily_gpt 和回环绑定，不能使用评测通道。',
  '在中控仓库中操作。SITE 是仓外专用站点目录，SEAT 是受管电话生成的 status.json，CONF 是待核对的配置输出。使用绝对路径和已存在的父目录，确保服务用户可读。',
  script('检查并暂存静态文件',`: "\${SITE:?站点目录}" "\${SEAT:?受管状态文件}" "\${CONF:?暂存配置}"
node --test console/tests/*.test.mjs console/tools/*.test.mjs
node console/tools/stage-site.mjs "$SITE" "$SEAT" "$CONF"`),
  '更新保留原有 archive。全新站点没有授权合成集时先准备空归档。不要导入真实来电。',
  script('仅首次空站点 · 不覆盖已有文件',`(umask 077
 mkdir -p "$SITE/archive" && set -C && printf '%s\\n' '{"calls":[]}' > "$SITE/archive/calls.json")`),
  '只在首次接入或路由有变化时，把核对过的配置片段放入 8080 的本机 server，执行 nginx -t 通过后再执行 nginx -s reload。限制回环和同源访问，保留诊断只读限制。',
  '网页拨号需向 19792 的 /v1/voice-test/ws 转发 /voice-center/voice-test/ws。受管日常版默认启用。手动部署用 MJSIP_ATD_VOICE_TEST=true 启用，设 false 后重启可关闭。',
  '通话控制使用 api/operations 下的 workspace、trace、command、policy。随 MJSIP_PLAYBOOK_DIR 启用 operations 私有目录。从单通诊断查看转接与信令。修改媒体缓冲后，下一通电话才生效。',
  '业务剧本用独立的 api/playbooks 路径，写入只接受本机同源操作票。受管版给 Java 指定 MJSIP_PLAYBOOK_DIR，首次绑定 9988 的模拟流程。先演练，再发布。切换版本只影响新来电。可选人工坐席需要启用直连呼控。',
  '在 8790 启动并确认 9989 可接听。点顶部「语音测试」，输入 9989，确认使用 GPT 及必要文字外发后点击拨打。麦克风授权仅在拨号时申请。挂断后可以查看本通诊断。',
  script('核对本机入口',`curl -q --noproxy '*' -fsS -o /dev/null http://127.0.0.1:8080/voice-center/
curl -q --noproxy '*' -fsS -H 'X-Voice-Console: 1' -o /dev/null \\
  http://127.0.0.1:8080/voice-center/seat.json`)
 ],'从总导航打开语音中控，两页说明可用，追踪接通后可从历史定位单轮。','页面空白查资源路径和 JS 类型。接口 403 查请求头，502 查 19792，历史空查诊断表和配置名。'),
}
export {script,page,web,javaDoc,dailyDoc,legacyDoc}
