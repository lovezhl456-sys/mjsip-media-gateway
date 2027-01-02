# 业务剧本 · 在 9988 试拨查单和预约

在[语音中控的业务剧本页](http://127.0.0.1:8080/voice-center/#playbooks)选择「售后与预约演练」，先点「模拟对话」。使用 Java 同一套场景、收号、预约和回执规则。演练不启用麦克风，不接通电话、不扣模型额度，也不向业务服务或坐席发请求。电话与管理页共用本机 Java 服务，停机后请从[电话管理](http://127.0.0.1:8790/#telephone)按需启动。

默认测试分机 **9988** 使用本机模拟业务。**9989** 保留普通语音对话。受管环境使用一个共享接听席位，浏览器和原生 SIP 都要通过已有的准入检查。普通分机没有剧本引用时不创建流程、定时器或业务请求。原生 9904 的专用查单协议独立运行，与剧本共用数字窗口。

## 四个实际操作

| 操作 | 如何试 | 判断依据 |
|---|---|---|
| 查订单 | 按 `1` 或说“查订单”。听到收号提示后，按 `12#`，再按 `907042#`，也可直接说“九零七零四二” | 短号只重问一次。订单只查一次。发货提示发完才回菜单。`0` 在收号期间是数字，`*` 返回，`#` 结束 |
| 换单 | 模拟对话里点「换单后旧结果晚到」。第一笔在等待中时说“不对，查另一个” | 第一笔的回执显示为「迟到回执已隔离」。只有当前查询可以触发后续播报 |
| 改约 | 按 `2`，说“周三下午三点两个人”“改到周五”“改成四个人”“撤回刚才的人数修改” | 最终核对周五下午三点两个人。听完后说“确认提交”。中途抢答、单独“嗯”和带疑问的确认均不能递交。收到成功回执后本通不重复提交 |
| 转人工 | 菜单按 `0` 或说“转人工”，收号时用语音请求人工。排队按 `*` 退出 | 无坐席能力时播出替代提示。启用直连坐席后核对排队、忙线、拒接、桥接及恢复。接通后 AI 不接收坐席通话中的音频。挂断坐席可回原输入场景，收号从头开始 |

本机模拟订单还可用 `001020`（已发货）、`888888`（多笔匹配）、`403403`（无权查询）、`503503`（服务不可用）。其余六位数字返回未匹配。不得用真实订单、个人信息或付款数据试拨。真实服务仅凭尾号无法确认访问权与唯一性，业务端必须另行核验。

## 编辑、模拟、发布、回退

1. 在「流程设计」选择场景，编辑话术、输入、时限和去向。「全流程」可平移、缩放，选择节点回到当前分支。重命名会同步更新入口和指向这个场景的连线。先移除引用，再删除场景。允许撤销与重做。
2. 从 YAML 页导入、校验、导出。使用 [完整演练](../src/main/resources/playbooks/service.yaml) 或 [只读查单](../src/main/resources/playbooks/orders.yaml) 做模板。图形编辑重新排版，注释不保证保留。剧本标识相同的草稿共享一个保存位置。
3. 「模拟对话」按输入和选择的业务结果重演。点「已播完」模拟最后一帧送出，点「中途打断」撤销，点「等到超时」推进模拟时钟。「退一步」只影响模拟，不会撤销已提交的实际业务。快捷演练按随包菜单编写，自定义流程可以逐步输入。
4. 校验并保存草稿。保存不会改变来电。发布时选定分机，确认使用已保存的内容。服务端自动递增版本并计算 SHA-256。其他窗口先保存、启用、回退或停用后，过期操作返回 409。可先导出改动，再重新读取合并。
5. 到「发布与回退」查看号码、当前绑定、只读快照和历史。可把旧版加载为草稿，或直接切换生效版本。停用会拒绝这个测试分机的新呼叫，防止意外进入普通对话。回退和停用均不改变已经建立的通话。
6. 选择「试拨 9988」再点拨打，浏览器才会申请麦克风。接通后可使用语音、通话键盘或键盘数字。原生电话拨 `sip:9988@127.0.0.1:15089`，协商 G.711 和 `telephone-event/8000`。挂机后到「运行记录」选取两通对照，或从单通诊断进入剧本轨迹。

## 通用收号和分机目录

新建时选择「四位分机目录」。输入 `0066` 进入咨询菜单，`0088` 进入服务菜单，其他分机重试后回前台。可替换登记号码和跳转场景。使用 `field: extension` 和 `on.match_0066` 这样的显式去向，最多 32 条。只有受控的坐席动作可转人工，输入数字不直接成为外呼号码。

- 通用校验可用 `field: code`。匹配后走 `valid`，只传递校验结果。查单动作仅允许从 `order_suffix` 的有效分支进入。
- 主位数由 `pattern` 指定。井号模式下可用 `also_digits: "13"` 为六位增加十三位，不接受中间长度。`star: back` 返回，`star: clear` 清空。原生 9904 保留六位或十三位、星号清空、空井号忽略与口述规则。
- [数字窗口](../src/main/java/com/remond/speechgateway/digits/DigitCollector.java)保留前导零和重复数字，过长输入整次无效。下层按 RTP 事件或网页序号去重。场景独立控制输入通道、总时限、位间时限、重试、目标和晚到事件。人工接管时清空未完成输入并撤销旧核对，回切重新提示。

## 运行边界

```mermaid
flowchart LR
  route["分机 · 固定版本"] --> flow["单通 CallFlow"]
  input["正式语音 / 按键 / 定时器"] --> flow
  flow -->|"场景、请求编号"| request["有界业务线程"]
  request -->|"结果与原编号"| flow
  flow -->|"受控坐席请求"| seat["CallControl"]
  seat -->|"桥接与回切"| flow
  flow -->|"获准的本地话术"| voice["Java 回答控制 · 合成 · 媒体"]
  voice -->|"完整送出或撤销"| flow
  flow -.-> report["后台归档 · 可选摘要重投"]
```

- [编译器](../src/main/java/com/remond/speechgateway/playbook/PlaybookCompiler.java)只接受具名场景和已登记业务。拒绝重复名称、不可达场景、未知分支、缺少失败去向、纯自动循环、绕过收号、绕过确认或把排队当成接通。文档最多 49152 字符，1–64 个场景，字段标识以小写英文字母开头，至多 48 位。使用普通 YAML 键值表、文本和列表，不支持脚本、锚点、合并键或自定义类型。
- [执行器](../src/main/java/com/remond/speechgateway/playbook/CallFlow.java)只消费正式业务事件。准备识别和声学候选没有迁移权限。菜单可用 `key_0` 至 `key_9`、`intent_query_order`、`intent_booking`、`intent_human`。中文意图、口述数字及确认语使用受限本机规则，不训练开放域分类器。识别未匹配时重问，绝不由模型推测返回结果。
- `field: order_suffix` 的 `pattern` 只接受形如 `^[0-9]{6}$` 的 1–18 位数字合同，不执行任意正则。`accept` 可选 `keypad`、`spoken_digits` 或二者。按键收号可用 `keypad_finish: "#"` 或满位自动完成的 `full`。按键开始后忽略重叠口述数字，收到按键时撤销未正式采纳的旧识别窗口。
- 等待默认 `total_timeout_ms: 15000`（500–120000），收号位间默认 `inter_digit_timeout_ms: 5000`（200 到总时限，默认值受总时限截断）。`retries` 默认为 1，可取 0–3。总时限由发完提示或提前开始输入触发，不随每位按键重置。可用 `retry_say` 和变量 `{{digits}}`（收号位数）、`{{remaining}}`（含本次在内还可输入几次）。连续失败上限 6，单通最多 128 次场景迁移。
- `say` 是至多 140 字的纯文本提示。`after_sent` 只由所有分句的最后一帧发送成功推进。打断后旧音频、迟到结果和旧计时器不会复活。Java 的发送回执不能证明听筒端已经听到。`end_call` 在可选告别语结束后请求原有呼叫控制挂断。
- 预约由 [PlaybookBooking](../src/main/java/com/remond/speechgateway/provider/atd/PlaybookBooking.java) 复用原有 `AtdDialogue` 与 `TaskState`。日期、时间、人数及可选座位在本通内生效。说“停一下”保留条件，明确取消才清除。只有最新核对完整发完、确认开口时版本仍有效才接受“确认提交”“确认预约”或“确认办理”。已送出的业务在撤回发言资格后仍独立记账。实际履约和冲销由有权的业务系统完成。
- 坐席动作 `request_after_sales_seat` 只经[直连呼控](direct-local.md)选择允许的本机目标。`bridged` 进入人工服务，`returned_to_ai: resume_previous` 重新进入上个输入场景，或指定固定去向。未开启直连扩展走 `unavailable`。普通 SIP 中继、外部工单、真实改约与退款不是随包服务。


## 部署和业务回执

详细默认值见[参数表](deployment/configuration.md)。Java 控制要求、网关、MySQL 与本机推理服务沿用 [Java 控制部署](deployment/java-control.md)。脚本首次装配示例在这些前提全部满足后执行。

```bash
export MJSIP_PLAYBOOK_DIR="$HOME/.local/share/voice-playbooks"
export MJSIP_PLAYBOOK_FILE="$PWD/src/main/resources/playbooks/service.yaml"
bash deploy/java-atd.sh
```

不设置 `MJSIP_PLAYBOOK_FILE` 时，启动脚本首次使用随包演练。裸 JAR 另行显式设置 `gateway.routing.routes[9988].mode=atd-cascade`、`gateway.routing.routes[9988].playbook=true`、`gateway.playbooks.directory` 和可选的 `gateway.playbooks.seed-number=9988`。正式发布只更新目录中的不可变快照和绑定。关闭启动开关并重启可移除额外分机。不要覆盖正在使用的目录。

- 数据目录只允许一个写进程，使用应用私有目录，保持在仓库、网站和发布目录之外。`catalog.json` 含最多 32 份草稿、各版本、分机绑定和操作历史，文件上限 32 MiB。先编译校验，写入同目录临时文件并落盘，再原子替换。来电只读已切换的内存快照。目录锁冲突、已有文件损坏或无法加载时，剧本分机和管理操作停用，不能以空文件覆盖旧数据，也不能改走普通对话。先恢复并核对原目录，再重启。
- `runs/` 每通一个随机编号，记录剧本版本、场景、触发事件、动作编号、耗时、撤销原因和送达事实。每通最多 1024 条，超出数量可见。`receipts/` 单独记录提交通知及业务结果。网页显示最近 100 通和 100 次变更，磁盘历史不会自动清空。录音、原始表单、订单尾号、预约条件和鉴权资料不写入这些运行记录。停机维护时管理员应按本机保留要求处理历史。
- 站点按[诊断部署](deployment/diagnostics.md)更新。只有 `/voice-center/api/playbooks/` 下的固定路径转发到回环 Java。`GET workspace` 读取草稿、发布元数据、号码、最近执行状态和本进程操作票。`POST validate / simulate / draft / publish / restore / disable / version / report / retry` 执行相应操作。请求需有 `X-Voice-Console: 1`，POST 还需匹配的 Origin、`X-Voice-Playbook` 操作票及 JSON。每次最多 256 KiB，同时最多 3 个操作。仅用于可信的单用户回环环境，不提供跨用户隔离。
- `business-port=0` 是本机模拟适配器，不外发或修改已有订单。显式启用后，适配器仅向配置的 `127.0.0.1` 端口发固定的 POST 请求，不允许重定向或剧本自定 URL。请求以 `Idempotency-Key` 和 JSON 的 `eventId` 使用相同稳定编号，参数放入 `data`。只接受 HTTP 200、同一 `eventId` 及已知 `outcome`，响应体上限 4096 字节。接收端须按事件号幂等处理。当前接口用于回环集成，不能当作生产用户身份验证。
- `/playbook/order` 接收 `order_suffix`。结果 `shipped / missing / ambiguous / unauthorized / unavailable`。401 或 403 按未授权处理，超时、无效响应和其它 HTTP 错误均走不可用，不能当成查无记录。
- `/playbook/booking` 只接收 `day / time / party` 和选填 `seat`。发出前记录请求，结果 `accepted / rejected / unknown`，确实未发出才是 `unavailable`。语音等待到期后再保留一个窗口接收迟到写回执，允许补记事实，禁止复播旧答。程序不会自动重提未知结果。中途断电、永久超时或结果写盘失败需按请求号在业务系统核对。
- `/playbook/summary` 只接收通话时长、剧本、分机、结束场景、实际送达的提示编号及动作结果。挂机不等待远端。收到 `received` 才记送达。失败后在 2、4、8、16、32 秒后重试，六次用尽后可手动重投同一编号。已落盘的待投递记录可在重启后继续。挂机到后台写盘之间发生崩溃仍可能丢失，不能据此宣称恰好投递一次。

## 回归入口

```bash
./scripts/mvnw verify
node --test console/tests/*.test.mjs console/tools/*.test.mjs
python3 -B docs/check_docs.py
# 使用预先安装的 JDK 21 与 MySQL 8.4，只初始化独立临时库。
: "${MYSQL_HOME:?请先指定 MySQL 安装根目录}"
(cd tests/media && python3.12 -B -m atd.playbook)
```

电话回环使用独立 MySQL、本机模型替身、业务替身、PCMA 和 PCMU、原生 SIP/RTP、本机注册坐席。浏览器集成用 `console/tests/playbooks-browser.mjs --isolated-writes`，仅允许配置 `PLAYBOOK_TEST_SITE` 为独立测试端口上的演练站点，使用现有 Playwright。浏览器的演练轨迹不能替代电话最终送音证据，实拨频率标志也不能替代真人听感。
