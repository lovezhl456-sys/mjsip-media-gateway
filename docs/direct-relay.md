# 9989 的独立业务节点

[技术文档](README.md) · [本机直连](direct-local.md) · [部署说明](deployment/README.md)

**两个接入身份共用一个独立业务节点。** 同一通 9989 的用户语音只从一个接入送往业务端。原有浏览器、SIP 和模型服务仍各自绑定本机回环地址。跨节点只传内部配对和媒体所需的数据。业务节点本身仍有单点故障风险。

## 每一通由谁负责

~~~mermaid
flowchart TB
  U[浏览器主叫] <-->|WebRTC| A[接入甲]
  U <-->|WebRTC| B[接入乙]
  A <-->|双向 TLS| H[独立媒体接续]
  B <-->|双向 TLS| H
  H <-->|单条本机 SIP 和 PCMU| G[Java 9989]
  G <-->|本机 WebSocket| M[ATD 与级联服务]
~~~

1. 主接入用随机的通话标识、配对票据和角色请求创建。对应的业务服务只创建一条内线。第二个接入必须有独立的受信证书以及相同的通话标识和配对票据。相同身份不能同时占用两个位置。
2. 业务内线只生成一份下行，按 20 毫秒切帧分发给已就绪的接入。客户端按本地代次丢弃迟到媒体。接入间不共享本机租约目录，配对与所有权由中继串行仲裁。
3. 活动端满 120 毫秒没有有效输入时，备用端的 PCM 或有效 DTMF 可触发接管。心跳只维持连接，不能占用话权。接入退出可直接交给存活端。接入恢复不抢回通话。
4. 没有任何接入时，异常断开最多保留约 4 秒等待同一身份恢复。最后一端正常挂断会释放业务。中继最近退出的通话标识最多保留 2,048 条，最长约一分钟，避免迟到的首次邀请立即重建。呼叫数上限 40 仅为中继准入上限。单个本地 ATD 业务服务仍按自己的席位限制接听。

## 隔离运行

仅用于本机或已获准的专用网络。地址只接受回环或站点本地地址。证书应覆盖访问时所用主机名或地址。使用单独的进程身份和最小可读权限。身份文件置于私有目录，不能进入站点或仓库。浏览器不持有中继私钥。

| 进程 | 目录所需文件 |
|---|---|
| 中继 | `endpoint.properties`、`identity.p12`、`identity.pass`、`a.crt` 和 `b.crt` |
| 接入甲、乙 | 各自的 `endpoint.properties`、`identity.p12`、`identity.pass` 和 `hub.crt` |

`endpoint.properties` 仅含两行 `host=127.0.0.1` 和 `port=19987`，按隔离网络更换地址。中继和接入使用不同的私钥。每个进程只信任指定的对端证书，协商 TLS 1.3，接入侧检查服务端名称。参见 [JDK 21 JSSE](https://docs.oracle.com/en/java/javase/17/security/java-secure-socket-extension-jsse-reference-guide.html)。使用受控环境的独立证书身份。

在独立业务节点先准备本机 SIP 15980、HTTP 18280、RTP 47600–47679 的 9989 服务和授权的两个回环语音端口。检查 `/healthz`、`/actuator/health`、`/actuator/prometheus` 后，使用匹配的直连 JAR 启动中继。

~~~bash
java -Dloader.main=com.remond.speechgateway.sip.DirectRelay \
  -cp target/direct/mjsip-media-gateway-direct.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher "$HUB_DIR"
~~~

在相邻拨测项目下启动两个本地接入。`ACCESS_DIR` 下分别有 `a`、`b` 子目录。仍需两台接入 JVM 使用同批拨测配置。只能启用一条 9989 业务路径。不要同时使用 `--atd`、`--full`、`--java-routes`、`--local-downlink`、`--hot-audio`、`--guard-uplink` 或 `--recover-business`。

~~~bash
bash start.command direct --dual --rearm --protect-seat --relay-dir "$ACCESS_DIR"
~~~

每条连接使用有界队列。单帧为 8 kHz 单声道 PCM16，共 320 字节。待写队列最多 10 帧，过期 180 ms 或代次失效的帧会丢弃。故障端恢复后不补播旧语音。

## 连接生命周期与边界

- 上行是否切换由有效媒体和通话归属决定。心跳存活、HTTP 可访问和用户侧音频连续是三种独立状态。
- 配对失败或最后一个接入正常挂断时，不自动重拨业务。异常失联的保留窗口到期后，原通话不能凭新的随机标识继续使用。
- 中继只暴露所需的双向 TLS 监听。业务 HTTP、SIP 和媒体端口留在业务节点内部。中继不承担公网 SIP 边界、运营商互通或跨主机坐席目录同步。
- 退出专用接入与中继进程，撤去 `--relay-dir` 即回到原有接入模式。运行中的业务进程崩溃时，本机制无法还原此前的对话历史。
