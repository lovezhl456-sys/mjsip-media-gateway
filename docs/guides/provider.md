# 从回声示例接入一个语音后端

先跑通[默认回环](quickstart.md)。完整示例在 [examples/echo-provider](../../examples/echo-provider/src/main/java/example/echo/EchoProvider.java)。它可单独编译，不是主程序依赖。

```bash
PYTHON=python3.12 ./scripts/quickstart --plugin
```

这条命令从目标 JAR 中读取已编译的接口和第三方库，独立创建示例 JAR，把它加入临时进程的类路径。只有该进程声明了 9907。通过时看到 `route=9907`、`generation=[1,2]` 和 `providerClosed=1`。后者由真实关闭回调验证。退出时示例 JAR 和临时配置被回收。

## 实现与注册

1. 实现 [SpeechBackendProvider](../../src/main/java/com/remond/speechgateway/provider/SpeechBackendProvider.java)。`id()` 使用小写字母开头，后续只含小写字母、数字或连字符，总长 1 至 48。拒绝重复注册或与内置模式重名。
2. 在 `bind(Route)` 校验必需参数、未知选项和范围，返回绑定到该分机的工厂。入参只包含号码与不可修改的 `options`。一条号码在 `mode` 和 `backend` 中选一个。插件不接受内置 `profile` 或剧本开关。缺少提供方时启动失败。
3. 每次 `open(Call)` 创建独立 [SpeechBackend](../../src/main/java/com/remond/speechgateway/provider/SpeechBackend.java)。连接池由提供方管理，单通状态、取消和清理由后端管理。通过 `call.output()` 交还音频。阻塞操作必须移出实时回调并配置超时。
4. 按[自动配置清单](../../examples/echo-provider/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports)提供一个 Spring Bean。用与运行环境一致的 JDK、网关接口和库重新构建。仅在启动时装配可信本地插件，没有在线上传或热加载入口。

```bash
JAR="$PWD/target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
python3.12 examples/echo-provider/build.py "$JAR" "$PWD/target/echo-provider.jar"
jar tf target/echo-provider.jar
```

应看到 `example/echo/EchoProvider.class` 和 `AutoConfiguration.imports`。插件 JAR 不应自带网关、Spring 或其他运行库。启动器使用 `java -Dloader.path=插件绝对路径 -cp 网关绝对路径 org.springframework.boot.loader.launch.PropertiesLauncher`。完整临时端口与启动参数在 [gateway.py](../../tests/media/extended/gateway.py)。对应的 Spring 配置片段如下。

```yaml
gateway:
  routing:
    routes:
      "9907":
        backend: demo-echo
        options:
          profile: echo
```

## 打断、播放与关闭

- `accept` 和 `interrupt`、`discardTelephoneInputBefore`、`controlSuspended`、`resumedAfterHold` 都在发送或控制路径内。只更新本通状态或入有界队列。音频帧长 20 毫秒，不能在回调内等待网络、数据库或模型。`interruptExternally` 须同步、且仅调用一次传入的切代操作，不能保留回调供以后使用。
- 保持或恢复通知出错时，网关会用新代次尝试恢复一次。实现须接受新的打断和恢复通知，清理旧代次后再发声。第二次失败会结束本腿。`acousticMetrics` 与播放异步，可能与关闭并发。应返回不再改变的快照并响应取消，不能借采样推进业务。工作区最多等 40 毫秒，超时的任务不会重复排队。
- 关闭应幂等。每项资源单独尝试清理，保留首个错误和后续错误。已经交给文字模型的用量仍要结算，即使取消失败也要释放模型和执行器。
- 示例选 `usesTelephonePcm()`，以回调中的采样率和原始代次返送声音。使用模型 PCM 时按 `Call.sampleRate()` 处理，支持 8000 或 16000。不要把旧任务的结果重新标记为新代次。
- 需要确认听筒侧实际发送时使用 `offerModelAudio` 或 `admitModelAudio` 的发送回执。接受入队与发出 RTP 是两个时点。发生打断后取消旧任务并停止提交。若状态不允许外部打断，通过 `externalInterruptConflict()` 明确返回冲突。
- `TtsProvider` 目前仅有接口声明，单独注册不会接管播放。需要独立语音输出时，按示例提供完整后端，通过当前通话的 `output` 提交音频并等待发送回执。
- 只做识别或端点观测可实现 `AsrProvider`、`EouProvider` 或 `TenProvider`。每个观察者每通只积压 16 帧，拥堵时丢最早帧。关闭应响应中断，超时未退会暂时保留旧 ID。需要完整音频或播放回执的实现使用主后端。
- 去掉测试路由和插件 JAR，恢复原有启动命令即可停用。原来的 `mode`、`profile`、9988 和 9989 沿用原配置。回归样本见 [BackendRouterTest](../../src/test/java/com/remond/speechgateway/assembly/BackendRouterTest.java)、[InputObserversTest](../../src/test/java/com/remond/speechgateway/service/InputObserversTest.java) 和 [quickstart.py](../../tests/media/extended/quickstart.py)。
