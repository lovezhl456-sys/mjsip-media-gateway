# 本机通话追踪站点的部署与回退

[诊断语义与架构](../diagnostics.md) · [部署目录](README.md) · [日常配置](experience.md)

## 依赖和网络

Java 21 网关内置采集和只读接口。沿用日常受管 9989、MySQL 8.4、Java HTTP 19792 和本机 8080 站点。浏览器使用原生模块与 Web Audio。Node.js 22 或更新版本用于离线准备静态文件、验证合成归档和运行前端测试。没有额外的常驻 Python 应用、外部追踪服务或浏览器登录凭据。

访问权限限定在可信单用户本机。仅使用回环地址，前端和 API 同源。静态站点路径 `/voice-center/`，使用相对地址加载资源。禁止将本机专用路由映射到公网、局域网或不受信任的同源页面。共享部署需要另行实现身份认证、权限和保留策略。

## 1. 初始化独立表

新专库由 [local.sh](../../deploy/mysql/local.sh) 自动初始化。已有专库由管理员核对实例、数据库和应用账号后执行[诊断表定义](../../deploy/mysql/diagnostics.sql)。该脚本新建 `atd_call_trace`，对默认本机应用账号授予该表的查询、插入和更新权。自定义账号时须按实际部署调整授权对象。保留原计费账本和配置。

```bash
mysql --defaults-file="$ADMIN_CNF" --database=voice_gateway < deploy/mysql/diagnostics.sql
```

主键为内部通话 UUID，`ledger_id` 唯一，`started_ms` 为呼叫开始毫秒时间戳，`payload` 记录已遮盖的事件。查询只合并 `mjsip_daily_gpt` 配置下已发送的模型账单，按实际结算状态聚合。未明确批准的长期保存、归档和删除策略应先在部署方确定。默认没有自动清除历史的任务。

## 2. 启用日常诊断

在受管日常 Java 进程中启用 `MJSIP_ATD_DIAGNOSTICS=on`，并设置 `MJSIP_DIAGNOSTIC_RELEASE` 为正在启动的发布清单标识。启动器必须显式设置 `MJSIP_ATD_CONTROL=java`、`MJSIP_ATD_DB_PROFILE=mjsip_daily_gpt`，HTTP、SIP 和 RTP 的绑定 IP 均为 `127.0.0.1`，且没有独立评测绑定 `MJSIP_ATD_TEST_PIN`。任一前提不符合，采集和接口关闭。模型、预算和拨号配置沿用[受管部署](experience.md)。

受管合成自检可以在通过席位通道、发布号、邀请时间、唯一活动自检和原实收校验后，由现有自检客户端将双轨 WAV、元信息写至本机电话目录下的 `diagnostic-checks`。只有关联的自检 ID 可以读取。Java 在读取录音时核对摘要。未部署该适配器时仍能用事件表定位。不要用真实来电补录。

### 管理页如何核对运行策略

日常模式首次建立追踪后，Java 在 `127.0.0.1:19792/v1/diagnostics/runtime` 提供不含通话内容的进程号、发布号、最近一次装配的策略、开关、待写状态与漏记计数。沿用诊断的本机和请求头限制。未启用返回 404，未装配返回 503。管理页同时核对当前安装指针和监督进程记录的 Java PID。任一不符只显示安装版，不能用它代替实际启动的版本。诊断不可用不阻断接听。

每个开关分别列出请求值和阻塞原因。开启首问准备或打断后聚焦时，同时核对低延迟、预取和问句准备条件。每轮安排提示时，`ack_query` 附带 `afterMs` 与 `quietMs`，记录本轮采用的阈值及已经静音的时长。分段证据可直接定位本次设置和取消事件。旧通话没有相关字段时，不根据当前设置推测。关掉预取时，依赖预取的首段预合成、动态判轮和末音复核不会列为生效。承接语装配取决于本机素材可用性，进程健康另行展示。每通快照保留本通策略和开关，避免用当前开关解释历史。切回旧版时保留缺证状态，不回填新配置。

## 3. 安装静态文件

在仓库根目录执行下列命令。`SITE` 为仓库外专用新目录，`SEAT` 为受管电话生成的本机只读状态文件，`CONF` 为暂存配置路径。各路径使用绝对路径，父目录须已存在。服务进程须能以部署用户身份读取这些文件。

```bash
node console/tools/stage-site.mjs "$SITE" "$SEAT" "$CONF"
```

本机已有经核准的合成语料时，用固定清单归档到全新的 `archive` 子目录。输入不匹配会拒绝导入，不允许传入真实通话。独立部署没有合成语料时可以提供空的 `archive/calls.json`，内容为 `{"calls":[]}`。更新站点文件不覆盖现有归档。

```bash
node console/tools/import-replays.mjs --source "$SYNTHETIC_ROOT" --output "$SITE/archive"
```

核对生成的 [Nginx 片段](../../deploy/voice-center.conf.in)，放入现有 8080 服务的独立子配置，执行 `nginx -t` 通过后再执行 `nginx -s reload`。仅转发受控的 GET 路由。外部不可见 Java 控制、账本管理、录音目录或安装脚本。界面不触发电话启动、停机和真实模型请求。

## 站内指南

站点的 `#deployment` 和 `#architecture` 使用独立的静态模块。日常、独立和兼容路径的核对标记分别存入本浏览器，不表示已安装。按步骤复制到相应终端，不在网页执行部署。架构页可按组件查看输入、输出、异常边界和对应部署步骤，场景与选中节点可用页面链接复现。仓库文档链接需要相应读取权限。

架构页默认打开[并行调用链](http://127.0.0.1:8080/voice-center/#architecture)。同一通来电中，主识别、短段识别和 Fish 判轮各自回传。可选的 VAD、声纹、受话人和 TEN 走各自的触发路径。图中展示软件能够采用的路径，实际进程和启用状态需到运行状态核对。

- 点击组件可查看输入、判定条件、失效处理、相邻调用方与源码。查找组件支持模型名、类名和端口。
- 例如[短段 ASR 与打断](http://127.0.0.1:8080/voice-center/#architecture/parallel/short?scene=interrupt)和[声纹与旁话](http://127.0.0.1:8080/voice-center/#architecture/parallel/speaker?scene=aside)。通话时序按阶段列出并行工作，行距不表示实际耗时。
- 用媒体与时钟核对采样及帧长，用生成与播放核对授权及回执，用追踪与数据区分 SDK 事件、通话历史及费用账本。故障与恢复单列继续原通和关闭排空的条件。

从 `/voice-center/#deployment/standalone/ten` 与 `/voice-center/#architecture/turn/ten?scene=pause` 可直接核对 TEN 的两侧说明。停机时两页不调用实时诊断接口；通话列表仍显示已加载记录和合成归档。更新时一起发布 `guides`、样式和入口文件。

## 4. 核对实际入口

在本机从总导航进入「语音中控」，确认 9989 状态、发布号、实际模型、承接语、最近回环时间和相应通话的时间轴。API 仅接受本机请求，须带 `X-Voice-Console: 1`。浏览器提供来源时必须匹配本机 8080。接口不返回原始 SIP 地址和认证信息。

| GET 相对站点路径 | 数据 | 失效条件 |
|---|---|---|
| `seat.json` | 受管电话心跳、组件和最近回环 | 活跃状态时间超过 15 秒即待核对。停止和失败保留终态 |
| `api/live` | 发布标识、已启用开关、在途或待写快照、累计写入数与缺失计数 | 诊断未启用时不可用 |
| `api/calls?limit=50&offset=0` | 最近的追踪与仅账本记录，每批不超过 50 通 | 参数无效为 400，查询繁忙为 429，库不可用为 503 |
| `api/calls/{id}` | 按内部 UUID 查找单通，兼容 `ledger-` 前缀的旧账本链接 | 无记录为 404 |
| `api/recording/{id}.wav` | 由受管自检生成并通过校验的合成双轨 | 日常电话与无证据的自检不提供音频 |

页面每 6 秒在前台核对心跳。打开网页默认查询最近 50 条库记录并合并已导入合成归档，旧账本通过来源筛选查看。搜索、对比、统计和导出均以已加载的记录为范围，点「加载更早记录」扩大范围。服务停止时仅能查看已加载资料和本机合成归档。没有证据时不得把未测量的阶段写成零。

```bash
./scripts/mvnw verify
node --test console/tests/*.test.mjs console/tools/*.test.mjs
python3 -B docs/check_docs.py
```

整批回放核对需额外设置 `ATD_REPLAY_SOURCE` 和 `ATD_CONSOLE_ARCHIVE`，分别指向合成根目录及生成的 `calls.json`。独立播放器验收脚本为 [player-browser.mjs](../../console/tests/player-browser.mjs)，需已有可用的 Playwright 与本机 Chromium。

## 回退和排查

先核实没有在途通话，再按受管入口恢复前一个已验收发布，或移除日常诊断开关并重启该实例。网站可独立撤下本机路由，校验 Nginx 后重载。不需要回滚数据库、改写既有账本、切换评测发布号或删除历史。历史库异常时先查授权、专库状态、`writePending` 与 `missed`，不要为排查重拨真实电话。
