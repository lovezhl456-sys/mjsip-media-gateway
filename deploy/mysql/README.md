# Java 语音中控的独立 MySQL 存储

Java 从 MySQL 读取文字模型配置，并在发送模型请求前预占预算。模型、价格、可用额度和用量按配置隔离。Python 推理服务不连接这个数据库。语音评测数据库、旧版 SQLite 和 JSONL 账本均不参与这一条线路的读写。

日常电话可启用独立的 [atd_call_trace](diagnostics.sql) 记录历史。新专库由本目录初始化脚本创建，老库在已有管理员会话中选择 `voice_gateway` 后单独应用该脚本。该表只授予中控账号 SELECT、INSERT 和 UPDATE。读取页面按内部标识合并日常账本，诊断没有账本写权限。详见[部署和回退](../../docs/deployment/diagnostics.md)。

## 库与权限

在独立 MySQL 8.4 数据库中执行 [schema.sql](schema.sql)。由管理员预先创建数据库、账号和配置行。脚本不建库、不创建用户，也不修改其他库。应用账号只需要以下权限。

| 表 | 运行账号权限 | 配置管理员负责 |
|---|---|---|
| `atd_model_profile` | SELECT、UPDATE（仅 `allocated_usd`） | 新增配置、更新版本和费率、设置预算或停用 |
| `atd_model_request` | SELECT、INSERT、UPDATE | 审核异常和对账 |

`profile_name` 标识一份独立的预算记录。`profile_version` 标识当前配置版本。配置名和请求编号均区分大小写。每次更换模型、地址、费率或开关时递增版本，不重置累计量。配置停用或版本改变后，旧快照不能再发起预占，已经发出的请求仍按预占时留存的费率结算。

[example.sql](example.sql) 提供默认停用的回环示例。外部模型请按实际部署另建配置。只存 HTTPS 地址、模型名和凭据环境变量的名称，不将真实凭据写入 SQL、仓库或连接串。仅支持以 `/chat/completions` 结尾的接口地址，不允许 URL 内的用户名、查询参数及片段。

## 连接设置

| 环境变量 | 作用 |
|---|---|
| `MJSIP_ATD_DB_URL` | 单库 JDBC 地址，格式如 `jdbc:mysql://127.0.0.1:3306/voice_gateway`。不得附带驱动参数。远程数据库连接使用服务身份校验和加密 |
| `MJSIP_ATD_DB_USER`、`MJSIP_ATD_DB_PASSWORD` | 仅限本库的应用账号和非空密码 |
| `MJSIP_ATD_DB_PROFILE` | 要加载的 `profile_name` |
| `MJSIP_ATD_LLM_HOST` | 外部模型域名，不带协议和端口。须与配置地址的主机完全匹配。仅允许 HTTPS 默认端口 443 |
| `MJSIP_ATD_LLM_KEY_ENV` | 获准读取的环境变量名称，须与配置的 `key_env` 一致。密钥本身由部署系统注入该名称指向的变量 |
| `MJSIP_ATD_ALLOW_LOCAL_LLM` | 显式设置为 `true` 才允许 HTTP 回环模型。地址须使用 `127.0.0.1` 或 `[::1]` 并带端口。此时 `key_env` 必须为空且不读取模型密钥 |

地址和变量名由库外部署参数约束。即使配置数据被误改，Java 也不会按库中任意指定的变量名取出密钥交给新主机。回环模型只用于受控本机。Java 外部调用期间不持有数据库行锁。

## 预算、用量与并发

- `budget_usd` 通常为配置累计上限。`mjsip_daily_gpt` 和 `mjsip_eval_gpt` 保留累计记录，按请求创建时间在北京时间每天零点换日。两者还要经过统一模型网关的跨入口额度检查。`call_limit_usd` 设为 0 表示不另设单通上限。两者按美元精确到小数点后 12 位。不同配置不会自动共享限额。
- `input_usd_per_million` 和 `output_usd_per_million` 分别为每百万输入、输出 token 的美元单价。外部模型两项都必须为正，最多六位小数。按模型实际约定维护。计量按这两个线性费率估算，不代表供应商最终账单。
- `timeout_ms` 为模型请求时限，取 1 至 120000。`max_output_tokens` 为请求输出上限，取 1 至 1048576，仍需符合实际模型限制。`disable_thinking` 指示文字后端是否应显式关闭思考。仅 `enabled=1` 的配置可用于发起请求。
- 同一配置的所有 JVM 先锁配置行，再核对版本、累计额度与可选的单通额度。预占额为输入 token 上界乘输入价，再加最大输出 token 乘输出价，最后除以一百万。预占与请求登记在同一事务中提交。数据库不可用或额度不足时不放行新请求。
- `allocated_usd` 包括已确认用量和未释放的预占，应与同一配置的 `charged_usd` 合计一致。应用管理这两个字段，不能因重启、切价或停用而清零。并发预占按配置串行。若实际用量超过预估，按实际记录并限制后续请求。
- 使用内部生成且不含业务数据的 `call_id` 与 `request_id`。同一配置下的请求编号必须唯一。费用表不存提示词、转写、录音、电话号码和密钥。

| 请求状态 | 当前计入额度 | 允许的变化 |
|---|---|---|
| `RESERVED` | 预占全额 | 收到确实未发送、已确认用量或可能已发出但缺失用量的结果 |
| `UNSENT` | 零 | 只有能确认请求未发出时允许释放。重复相同通知不再次扣减 |
| `UNKNOWN` | 预占全额 | 有确切用量后可补记为 `ACTUAL`。不能仅凭超时或取消释放 |
| `ACTUAL` | 按预占时费率及确认的输入、输出 token 计量 | 相同用量重复通知不再扣费，冲突值被拒绝 |

日常 [GPT 型号与单价](../docs/deployment/java-control.md)同时受配置名和费率约束。`gpt-6-luna` 的输入费率填普通输入价，预占按缓存写入上限计算。`prompt_tokens_details` 中的 `cached_tokens` 和 `cache_write_tokens` 已包含在输入总数内，先扣除再按各自费率计入。切换型号时保留旧请求的预占金额及原始输入、输出费率。

账本更新在事务中完成。若请求发出后进程退出，可能遗留 `RESERVED`。这部分继续占用额度，不因超时自动释放。可按配置查当前计量情况。

```sql
SELECT profile_name, state, COUNT(*) AS requests, SUM(charged_usd) AS allocated_usd
FROM atd_model_request
GROUP BY profile_name, state;
```

## 可选的独立本机实例

[local.sh](local.sh) 使用已有的 MySQL 8.4 安装创建专属实例。由普通用户从 Java 工程根目录执行。需要 Bash、Git 和 OpenSSL。安装目录只提供程序和依赖。本实例的端口、数据目录、凭据、服务端 UUID 和管理 socket 均独立。脚本不查找其他实例，也不会自动启用真实模型。

```bash
export MYSQL_HOME="/path/to/mysql-installation"
export ATD_MYSQL_DIR="$HOME/.local/share/voice-gateway-mysql"
export ATD_MYSQL_PORT=39480
bash deploy/mysql/local.sh init
bash deploy/mysql/local.sh start
source "$(bash deploy/mysql/local.sh env)"
```

- `MYSQL_HOME` 下应有 `bin/mysqld` 和 `bin/mysql`。父目录须已存在。选择空闲的回环端口和较短的新绝对路径。根目录不得已存在，Git 工作区内只接受 `.local` 下的专用新目录。后续管理命令沿用这三个变量。
- `init` 仅通过私有 socket 引导，设置随机密码、库 `voice_gateway`、业务用户 `atd_gateway` 和两张表。默认配置 `atd` 未启用。引导完成即关闭。无需另跑本文前面的建表 SQL。
- `start` 只监听 `127.0.0.1`。目录权限为 0700，管理员客户端文件 `admin.cnf` 和业务凭据 `gateway.env` 均为 0600。`env` 只输出业务文件路径。仅将其载入 Java 启动环境，不传入模型推理进程。禁止打印该文件的内容或打开 Shell 命令跟踪。
- `admin` 只通过经核对的私有 Unix socket 连接。仅在能匹配目录、安装路径、端口、UUID、进程和 socket 时允许管理。若存在不明 PID 文件或 socket，脚本拒绝直接覆盖。不会自动接管其他服务。
- `stop` 通过经核对的 socket 发送 `SHUTDOWN`。退出后仍保留配置、账本和数据。再次启动只运行 `start`，不要重复 `init`。

### 配置模型连接

管理员可用 `bash deploy/mysql/local.sh admin` 进入本实例。下例把停用的 `atd` 配置指向示例域名。操作前应替换域名、模型名及两项费率和总预算，以实际服务协议和授权为准。下例保持关闭，不会触发模型请求。

```bash
bash deploy/mysql/local.sh admin <<'SQL'
UPDATE atd_model_profile
   SET profile_version = profile_version + 1,
       endpoint = 'https://model.example/v1/chat/completions',
       model = 'model-name',
       key_env = 'MJSIP_ATD_LLM_API_KEY',
       timeout_ms = 15000,
       max_output_tokens = 256,
       input_usd_per_million = 0,
       output_usd_per_million = 0,
       budget_usd = 0,
       call_limit_usd = 0,
       disable_thinking = FALSE,
       enabled = FALSE
 WHERE profile_name = 'atd';
SQL
export MJSIP_ATD_LLM_HOST=model.example
export MJSIP_ATD_LLM_KEY_ENV=MJSIP_ATD_LLM_API_KEY
```

`key_env` 存环境变量名称。把实际密钥由密钥管理工具注入同名变量，再启动 Java。需同时确认外部模型域名、模型名、费率、已授权总预算、累计使用量和是否支持关闭思考参数。只有两项费率为正、剩余额度足够且模型已获准调用时才启用。管理员应在同一条更新中将 `enabled` 改为 `TRUE` 并递增版本。添加不同用途的配置时可参照 [example.sql](example.sql) 新增独立的 `profile_name`，在 Java 启动环境选择 `MJSIP_ATD_DB_PROFILE`，避免覆盖正在使用的配置。

```bash
bash deploy/mysql/local.sh admin <<'SQL'
SELECT profile_name, profile_version, model, enabled,
       budget_usd, allocated_usd, budget_usd - allocated_usd AS available_usd
FROM atd_model_profile;
SQL
```
