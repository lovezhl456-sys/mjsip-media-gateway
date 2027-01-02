# 第一次接通本机回环

本页使用同一次检出的源码和脚本。临时分机 9901 在独立进程监听随机回环端口，只接收脚本生成的音调。不需要云端模型、密钥、MySQL、浏览器、麦克风或日常 9989。

## 有配套 JAR

在项目根目录执行一条命令。`--jar` 接受当前目录的相对路径或绝对路径。省略它时使用根目录 `target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar`。

```bash
./scripts/quickstart --jar target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar
```

需要 JDK 21、Bash 和 Python 3.10 以上，建议 Python 3.12。可使用 `PYTHON=python3.12 ./scripts/quickstart` 选择解释器。JAR 必须包含本次示例依赖的网关功能。旧版公开源码和旧版 JAR 不一定包含这些接口。

## 没有原工作区或私有缓存

先取得含 [first-call](../../scripts/first-call) 的源码检出。使用独立目录，准备 Git、tar、Bash、JDK 21、Maven 3.9 与 Python 3.12。把 JDK 的 `bin` 放进 PATH，或显式设置 `JAVA_HOME`。在根目录运行以下命令。

```bash
./scripts/mvnw -v
PYTHON=python3.12 ./scripts/first-call
```

脚本依次从公开源码构建 [Voice Trace SDK 0.1.2](https://github.com/lovezhl456-sys/voice-trace-sdk/tree/12e0cf4741abd58eff9984d96b0ae69123888d04)、[MjSIP](https://github.com/haumacher/mjSIP/tree/1d69f38e00b486411108700dcc96716fd4ff35ca) 和 [Media Core](https://github.com/RestComm/media-core/tree/07b8703343708599f60af66bae62aded77ee81b5)。由 [bootstrap-media-core.sh](../../scripts/bootstrap-media-core.sh) 应用随仓补丁。临时检出随命令结束清理，Maven 仓默认在当前检出 `.m2/repository`，JAR 在 `target/`。首次需要访问 GitHub、Maven Central 和上游 POM 声明的公共仓库。已有离线依赖可按[分步构建](../deployment/reproduce.md)跳过下载。

## 怎样确认成功

```json
{"route":"9901","codec":"PCMU","echo500":8,"echo1000":8,"generation":[1,2],"remaining":0}
```

1. 收到 SIP 200 后脚本发送 ACK，向对端协商的 RTP 端口送出 500 Hz 音调。`echo500` 为收到的匹配帧数。
2. 用 [POST interrupt](../reference/api.md) 打断，核对响应和原会话 ID，再发送 1000 Hz 音调。每个音调至少识别 8 帧。统计达到阈值即停止，不能用它计算丢包率。
3. 发送 BYE，检查会话清零。脚本关闭子进程并删除临时目录。退出码为零且两种音调都被识别，才算回环成功。

## 在哪一步排查

| 现象 | 先做什么 |
| --- | --- |
| 找不到 Java 或 Maven | 核对 `./scripts/mvnw -v`，保证 Maven 也使用 JDK 21。插件另需 `jar` 和 `javac` |
| 拉取失败或 Maven 下载中断 | 按错误中的仓库核对网络和代理。保留已下载缓存后重试。双栈网络出现 `No route to host` 时可仅对本次命令使用 `MAVEN_OPTS="-Djava.net.preferIPv4Stack=true -Daether.transport.http.retryHandler.count=6" ./scripts/first-call` |
| 依赖版本相同却缺少类或方法 | 执行 `java scripts/CheckGatewayBuild.java --dependencies` 并核对[补丁和 SDK](../deployment/reproduce.md)。原生扩展和普通回环分开验证 |
| 没有就绪、SIP 超时 | 查看失败时输出的临时网关日志末尾，核对回环 UDP、TCP 可用性和 JAR 版本。不要指向日常端口重试 |
| 收不到两段音调 | 先跑默认 9901，确认双向 PCMU。再跑插件 9907，检查代次、8 kHz PCM 帧和输出回调 |
| 关闭未清零 | 核对 BYE、回调退出和媒体资源释放。参见[会话生命周期用例](../../src/test/java/com/remond/speechgateway/service/SessionLifecycleTest.java) |

下一步可以[编写语音提供方](provider.md)、[对照接口与字段](../reference/api.md)或进入[剧本演练](../playbooks.md)。
