# 合并与日常发布检查

## 执行范围

- 普通贡献者安装网页依赖后运行 `python3.12 -B -m scripts.quality portable`。在内存生成两通四轮双轨数据，核对实收、同题延迟、导出和输入异常，不需要本机归档、数据库、模型或原生制品。
- 开发定位用 `./scripts/mvnw -o -Dtest=SessionLifecycleTest test`。支持选跑。`verify`、`install` 和 `deploy` 不接受跳过测试或选跑参数。
- 公开 PR 的[质量工作流](../../.github/workflows/quality.yml)在 GitHub 托管环境执行网页、文档、Python 和验收器测试。维护者在独立 macOS 环境运行 `python3.12 -B -m scripts.quality pr`，覆盖两套 Java 构建、JaCoCo、Rust 检查、推理替身、真实 SIP/RTP、剧本、故障恢复和无头浏览器回环。公开检查通过后仍需对发布候选执行完整回归。
- 正式验收在**干净的独立构建目录**执行 `python3.12 -B -m scripts.quality release`，会做 clean。生成 `target/quality/verified.json` 后可运行 `python3.12 -B -m scripts.quality verify` 只读核对。构建或验收命令本身不切换服务、不拨打日常分机、不使用真实模型。

## 准备环境

先按[离线构建](../deployment/reproduce.md)与[原生媒体](../deployment/optional-media.md)准备 JDK 21、Maven 3.9、Rust 2024 工具链、Clippy、rustfmt、固定源码和本地依赖。使用 Python 3.12、Node 24。为静态检查创建独立虚拟环境，避免改动推理环境。以下联网准备只需执行一次，相同缓存可离线复用。

```bash
source scripts/toolchain.sh
python3.12 -m venv .local/quality
source .local/quality/bin/activate
python -m pip install -r scripts/quality/requirements.txt
npm --prefix console ci --ignore-scripts --no-fund --no-audit
for tool in org.jacoco:org.jacoco.agent:0.8.13:jar:runtime org.jacoco:org.jacoco.cli:0.8.13:jar:nodeps
do
  ./scripts/mvnw -N -Dtransitive=false "-Dartifact=$tool" org.apache.maven.plugins:maven-dependency-plugin:3.8.1:get
done
python -B -m scripts.quality static
```

| 变量 | 来源和作用 |
|---|---|
| `MAVEN_REPO_LOCAL` | 可选的依赖缓存绝对路径。默认为检出中的 `.m2/repository`，包含两个 JaCoCo 工具 |
| `LIBFVAD_SOURCE`、`MJSIP_TINY_VAD_DIR`、`TINY_VAD_DIR` | 后两项指向同一份带权重的 VAD 源目录。前者用于 C 构建。Rust 独立测试使用 `TINY_VAD_DIR` |
| `CARGO_HOME`、`CARGO_TARGET_DIR` | 使用预置的离线依赖和本次构建独占的输出目录 |
| `VOICE_MODEL_PYTHON` | [本机推理 Python](../../inference/README.md) 可执行文件。回环测试只使用模拟模型 |
| `ATD_CONSOLE_ARCHIVE`、`ATD_REPLAY_SOURCE` | 见[诊断部署](../deployment/diagnostics.md)。只能指向合成数据。完整检查缺任一项立即失败，普通检查不读取外部语料 |
| `nginx`、`openssl` | 命令需在 PATH 中。临时站点只监听回环高端口，使用自己的配置文件、临时目录和空库 |
| `MYSQL_HOME` | MySQL 8.4 安装目录。夹具创建独立临时库，不接收现有数据库的连接信息 |
| `CALL_TEST_ROOT` | 配套网页拨测项目根目录，含 `site`。独立网关和测试站只监听本机回环 |
| `PW`、`PLAYWRIGHT_MODULE` | 两项指向同一份 Playwright 模块目录 |
| `BROWSER_BIN`、`PLAYWRIGHT_EXECUTABLE_PATH` | 两项指向同一个无头 Chromium 可执行文件 |

公开工作流只自动运行通用检查。对选定的版本，先在一次性隔离环境准备依赖、环境变量和合成夹具，然后执行完整回归。请勿将公开 PR 接到日常电话主机，或让测试读取持久化登录信息和生产数据。

## 判定与维护

- 网页递归发现 `*.test.mjs`、`*.test.js`、`*.test.cjs`，Python 从 `tests` 和 `inference` 递归发现 `test*.py`。验收按[网页文件和名称](../../console/tests/required.tsv)及[Python 模块、类和方法](../../tests/quality/python-cases.tsv)核对。常规 PR 不执行带 `[归档]` 前缀的四项完整语料测试，独立环境两类全部必跑。新增、移动或删除场景后在完整环境运行 `python3.12 -B -m scripts.quality test-inventory`，审查清单差异。新文件会自动执行，未登记、空文件、跳过和失败都会阻止对应的完整检查。
- 执行 `(cd tests/media && python3.12 -B -m control control --jar "$JAR")` 验证双腿互听与播放，替换第二个 `control` 为 `transfer`、`mute` 或 `plugin-controls` 验证三次接续、静音顺序和插件故障。`(cd tests/media && python3.12 -B -m atd.playbook.browser "$JAR")` 只向临时站点写入，验证草稿重开、多窗口冲突和版本回退。

1. Java 编译对未检查转换、原始类型、覆写、分支贯穿和空语句启用警告即失败。Rust 对两个包要求格式正确、测试非空且 Clippy 无警告。控制台执行 ESLint 和 TypeScript 的 checkJs，另对[呼控与拨测协议模块](../../console/tsconfig.contracts.json)开启严格检查。Python 运行 Ruff 与 mypy。
2. [Java 清单](../../tests/quality/java-cases.tsv)逐项匹配测试类、方法与参数化编号。`both` 两套均需执行，`media-engine` 仅原生。新增或改名时，运行 `python3.12 -B -m scripts.quality inventory`，审查新增、删除和配置差异后再提交。该操作不会产生交付凭据。剧本与故障用例按[剧本](../../tests/quality/playbooks.txt)和[故障](../../tests/quality/faults.txt)核对编码、场景及释放结果。
3. 默认 Java 的 JaCoCo 行覆盖率至少 70%，分支至少 60%。两者独立判定，百分比不能代替关键断言。实时时延以没有行探针的原生制品做回环核对。不要根据一次采样结果调低阈值。
4. 记录绑定源树、测试清单、两套用例标识摘要、覆盖率、逐项通过状态、原生报告摘要和最终 JAR。控制台单独打包，版本清单含源码树、JAR、接口说明和每个静态文件的 SHA-256。[站点恢复说明](../releases/README.md#网站版本与回退)列出只读核验和解包方式。重跑改变报告、漏套件、原生依赖缺失、浏览器失败或构建后代码变动都要重新验收。记录用于发现错误复用，不提供第三方制品签名能力。
5. 日常交付沿用[受管流程](../deployment/experience.md)。发布器会在停机前再次验证，已有通话先排空。不要手工改指针、覆盖已发布目录或将评测制品混入日常交付。

## 结构、回环和扩展

每次完整检查都从三个 Maven 模块的真实字节码生成依赖关系。`jdeps` 只统计本工程产出的顶层类型，排除嵌套声明、第三方库和 JDK。跨包循环一律失败。同包的互引组需与[说明清单](../../tests/quality/cycles.tsv)一致，新增、扩大或过期均失败。这个检查不识别反射、Spring 运行时 Bean 关系或线程锁。控制台使用 TypeScript 解析交付 JS 的静态导入、再导出和字面量动态导入，缺失模块和环均失败。

`./scripts/quickstart` 和 `./scripts/quickstart --plugin` 使用相同的候选制品。前者在本机临时 9901 上完成 SIP、RTP、REST 切代和释放，后者另外编译独立示例 JAR 并在临时 9907 上验证接听、两段不同音调、一次打断、一次关闭。两项都需要双向媒体证据，不能用健康检查替代。

## 接口与文档一致性

改动 REST、WebSocket 入口、JSON 记录或动作时，在处理方法旁同步更新 Javadoc，并运行下列命令。核对字段和兼容性，尤其是 `JsonNode`、动态 Map 和自定义序列化。生成器只按声明提取，完整的运行时行为由真实回环和回执测试补充。

```bash
python3.12 -B -m scripts.contracts.reference --write
python3.12 -B -m scripts.contracts.changelog --write
python3.12 -B docs/check_docs.py
python3.12 -B -m unittest discover -s tests/quality
```

[接口索引](../reference/api.md)来自 JDK 21 的抽象语法树。路径漂移或缺少说明会阻止检查。开发文档页面按需加载，验证浅深两种外观、八个桌面宽度、搜索、键盘展开、地址重载与复制。发布范围和草稿维护见[版本说明](../releases/README.md)。

真实 HTTP 合同检查包含 6 个同参并发请求、5 种协商冲突、非法采样率、失效代次与释放后再创建。可单独运行 `(cd tests/media && python3.12 -B -m extended.session_contract --jar "$JAR")`，`JAR` 为当前制品的绝对路径。
