# Java 语音中控构建复现与制品核验

第一次从源码接通，按[快速上手](../guides/quickstart.md)执行 `PYTHON=python3.12 ./scripts/first-call`。脚本使用[公开的固定提交](../../scripts/first-call)，不会读取原开发者工作区。需要诊断单个依赖时再按本页逐步执行。

[部署入口](java-control.md) · [控制架构](../architecture/java-control.md) · [电话验证](../verification/README.md)

从包含 `components/llm`、`components/voice-test-ws`、`src/pom.xml`、`patches/` 和 `scripts/` 的独立检出目录构建。根 POM 先编译文字模型和拨测组件，再编译网关。基础构建只需要 Java 依赖，不要求模型权重、数据库、外部模型密钥或运行中的电话服务。

**只在独立构建目录执行 `clean`。** 网关将制品和报告写入根目录的 `target/`，清理操作也会删除其中的 `target/direct/`。运行目录和回退版本应单独保留。

## 工具与版本

使用 Bash、Git、tar、JDK 21 和 Maven 3.9。以下命令从仓库根目录执行。[工具链脚本](../../scripts/toolchain.sh) 优先使用显式的 `JAVA_HOME`，其次使用工程同层的 `.local-tools/jdk-21`，最后查找 `PATH`。该目录直接包含 `bin/java`。构建前用 `./scripts/mvnw -v` 核对实际 JDK。重建补丁版 Media Core 时固定使用 JDK 21。

```bash
source scripts/toolchain.sh
java -version
mvn -version
export MAVEN_REPO_LOCAL="${MAVEN_REPO_LOCAL:-$PWD/.m2/repository}"
```

| 构建输入 | 版本与来源 | 用途 |
|---|---|---|
| Spring Boot | 根 POM 的 3.5.16 | 管理公共依赖版本和打包插件，包括 MySQL Connector/J |
| MjSIP | `org.mjsip:mjsip-sip:2.0.6-SNAPSHOT`，提交 `1d69f38e00b486411108700dcc96716fd4ff35ca` | SIP 信令 |
| RestComm Media Core | `8.2.0-SNAPSHOT`，提交 `07b8703343708599f60af66bae62aded77ee81b5`，Media Parent `8.0.0-32` | RTP、G.711、播放代次、发送回执、节拍和缓冲控制 |
| Voice Trace SDK | `com.remond:voice-trace-sdk:0.1.2`，可由 [voice-trace-sdk v0.1.2](https://github.com/lovezhl456-sys/voice-trace-sdk/tree/v0.1.2) 或相同版本的配套工程构建 | 编译网关的媒体与观测接口。即使不启用运行时采集，也要提供 SDK |
| 网页拨测组件 | `com.remond:voice-test-ws`，版本跟随根 POM | Reactor 内部构建，不依赖模型或数据库 |
| 文字组件 | `com.remond:voice-llm`，版本跟随根 POM | Reactor 内部构建，无需预装旧版组件 |

[原生媒体扩展](optional-media.md#实时媒体扩展)使用独立构建选项和本机源码，要求带 `AudioPacketEngine` 与 `Frame.audioContext` 的 Media Core。切换源码树后先用 `--dependencies` 核对同一 Maven 仓库，接口不齐时重新执行 `scripts/bootstrap-media-core.sh`。新旧包不要并行写入同一输出目录。

## 已有依赖仓的离线构建

当本地仓已包含配套依赖、公共依赖和构建插件时，直接运行以下命令。第一步只检查外置依赖的关键 POM、类和补丁接口。完整离线构建才能验证所有传递依赖和插件均已缓存。

```bash
java scripts/CheckGatewayBuild.java --dependencies
./scripts/mvnw -o clean verify
java scripts/CheckGatewayBuild.java
java scripts/CheckSurefireReports.java components/llm/target/surefire-reports
java scripts/CheckSurefireReports.java components/voice-test-ws/target/surefire-reports
```

若复用已有依赖缓存，Maven 3.9.16 支持把它作为只读尾仓。将 `MAVEN_REPO_LOCAL` 指向当前检出的私有目录，`MAVEN_CACHE` 指向已有仓库的 `repository` 目录。以下命令替代上面的离线流程，无需复制整个依赖仓。

```bash
: "${MAVEN_CACHE:?请指定已有的 Maven 依赖缓存}"
java scripts/CheckGatewayBuild.java --dependencies "$MAVEN_REPO_LOCAL" "$MAVEN_CACHE"
./scripts/mvnw -o "-Dmaven.repo.local.tail=$MAVEN_CACHE" clean verify
java scripts/CheckGatewayBuild.java
java scripts/CheckSurefireReports.java components/llm/target/surefire-reports
java scripts/CheckSurefireReports.java components/voice-test-ws/target/surefire-reports
```

## 首次准备或更新依赖

仅在缺少本地组件、来源不明或补丁变更时重建对应依赖。两个 SNAPSHOT 版本号可保持不变，版本号本身无法确认补丁内容。准备一份固定提交、未修改、来源为 RestComm 官方仓库的 Media Core 源码。已安装 SDK 的环境可以跳过 SDK 安装命令。

```bash
export MEDIA_CORE_SOURCE="${MEDIA_CORE_SOURCE:-$PWD/../media-core}"
./scripts/bootstrap-media-core.sh --check-patches
./scripts/bootstrap-media-core.sh
./scripts/bootstrap-mjsip.sh
# 首次准备公开 SDK。已有 v0.1.2 检出时省略 clone。
git clone --branch v0.1.2 --depth 1 https://github.com/lovezhl456-sys/voice-trace-sdk.git ../voice-trace-sdk
bash ../voice-trace-sdk/build.sh "$MAVEN_REPO_LOCAL"
java scripts/CheckGatewayBuild.java --dependencies
./scripts/mvnw clean verify
java scripts/CheckGatewayBuild.java
java scripts/CheckSurefireReports.java components/llm/target/surefire-reports
java scripts/CheckSurefireReports.java components/voice-test-ws/target/surefire-reports
```

即使本地已有同名的 `8.2.0-SNAPSHOT`，调度补丁变化后也需在候选使用的本地仓运行 `./scripts/bootstrap-media-core.sh`。若 `CheckGatewayBuild.java` 报 `media-core-scheduler` 缺少 `mediaDeadline`，请先用脚本重新安装依赖，再重建网关。检查器会同时核对本地依赖和最终制品中的调度实现。

[Media Core 脚本](../../scripts/bootstrap-media-core.sh) 在临时目录导出固定提交，按脚本中的顺序应用 25 个补丁，包括上行数字静音读取接口 `pollIdleG711`、变长包批量读取和换端核对接口 `connectedTo`。`--check-patches` 只检查补丁能否应用，不安装依赖。完整安装会在本地缺少 Media Parent 时获取指定标签。[MjSIP 脚本](../../scripts/bootstrap-mjsip.sh) 获取固定提交。首次下载这些源码、公共依赖或插件需要网络。SDK 由配套工程安装到同一 Maven 仓库，勿将外部源码、依赖缓存或 JAR 提交到网关仓库。

## 制品与回退

日常发布还要求[两套完整回归和同一制品的验收记录](../verification/quality.md)。普通 verify 适合构建与开发核对，不生成发布记录。

- 单独验证拨测组件可执行 `./scripts/mvnw -pl components/voice-test-ws verify`。依赖与网关相同的 MjSIP 版本。完整 JAR 校验包含协议模块与本次构建结果的字节比对。
- 单独验证文字组件可执行 `./scripts/mvnw -pl components/llm clean verify`，产出 `components/llm/target/voice-llm-0.1.0-SNAPSHOT.jar`。单独重建后须重新整包，防止网关仍包含旧组件。
- 完整制品为 `target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar`。[检查器](../../scripts/CheckGatewayBuild.java) 核对启动入口、Java 控制类、兼容通道、MySQL 驱动、媒体依赖和独立组件。中控、文字和网页拨测组件的自有类均需为 Java 21 正式版字节码（主版本 65，次版本 0）。第三方依赖沿用上游的兼容版本。网关内只能有一个 `voice-llm` JAR，内容必须与本次独立组件逐字节一致。检查器不会启动网关或连接数据库。
- 网关测试报告位于 `target/surefire-reports/`，文字组件报告位于 `components/llm/target/surefire-reports/`。两者分别统计。网关在 `verify` 阶段检查报告，组件可用上面的报告命令检查。未配置原生降噪库时，默认构建排除对应原生用例。
- 进入[Java 模式部署](java-control.md)前显式设置 `ATD_GATEWAY_JAR` 指向已核验的网关 JAR。构建不会把制品复制到部署脚本默认的 `target/direct/` 目录。制品核验不覆盖电话接通、真实模型、音频质量或费用结算。
- 如需回退，停止向新入口分配来电，等现有会话结束后恢复上一份已核验制品及配套配置。恢复原 9300、9372 双 WebSocket 时，使用[兼容模式入口](README.md)并显式选择 `MJSIP_ATD_CONTROL=legacy`。Java 启动脚本固定选择 `java`。切换入口不重置费用账本。
