import {call,turn,node as service} from './maps.js'
import {media,answer} from './pipeline.js'
import {trace,recovery} from './operations.js'
import {parallel} from './parallel.js'
import {links} from './connections.js'

const topology={
 name:'进程与端口',title:'日常 9989 的本机拓扑',lead:'箭头从访问方指向服务。所有本机端口绑定回环地址，图中不显示实时运行状态。',focus:'java',
 nodes:[
  service('web','eye','语音测试与追踪','HTTP / WS · 8080','Nginx / VoiceTestSocket','浏览器访问本机静态资源、受管状态文件及合成归档。','诊断只读。剧本与通话控制使用各自的同源操作票。/voice-center/voice-test/ws 接入 Java 19792，voice-test.v1 传送 SIP、RTP 和 9988 剧本按键，和 UDP 共享一席。','静态资源缺失查发布清单，403 查同源与请求头，502 查 Java 接口。','daily/site'),
  service('api','chart','诊断接口','GET · 19792','Java / diagnostics','读取日常通话、待写入事件和已授权合成自检信息。与控制器同一进程。','按通话 ID 和轮次返回已遮盖的事件，历史由后台任务写入专库。','诊断关闭时核对发布号、日常配置、回环绑定和是否含测试通道。','daily/site'),
  service('client','calls','电话终端','SIP / RTP','本机 SIP 客户端','在终端拨 sip:9989@127.0.0.1:15089。','按 SDP 选择音频编码。自动协商保留 G.711 优先顺序，启用扩展后可选 Opus、G.722 和 G.729。','未接入外部 PBX。无法接通时先确认分机、端口与席位。','daily/verify'),
  service('db','database','独立专库','MySQL · JDBC','MySQL 8.4 / voice_gateway','接收模型配置、预算预占、用量和诊断写入。手动部署示例端口 33393，实际以 DB URL 为准。','在配置行锁内完成额度检查。诊断表与费用凭据分开管理。','账本不可用时不能绕过预占。保留待核对用量，按权限恢复原实例。','daily/db'),
  service('java','stack','Java 中控','JDK 21 · 19792','Java / mjsip-media-gateway','接听许可、媒体帧、声学输出、文字结果、播放回执。','控制单通生命周期与播放。/healthz 和 /v1/sessions 在本机管理端访问。','先看会话数和生效版本。日常接听与独立评测使用不同的指针和配置。','daily/managed','core'),
  service('rtp','wave','信令与媒体','UDP · 15089','MjSIP / Media Core','SIP 信令使用 15089，RTP 与 RTCP 在 46200–46219 协商。','Java 建立通话腿时选缓冲，按转接尝试关联 SIP 事务，桥接两端分别记录首帧与回切。','查 SDP、包长、方向和换端记录。「音频质量」可单独检查 WebRTC 媒体回环与实际 ICE 路径。','daily/host'),
  service('atd','activity','声学判轮','WS · 19300','Python / Fish ATD','Java 持有判轮会话，通过工作流或独立回环连接模型进程。','按拍返回标签与概率。独立 Java 默认端口同为 19300。','启用策略和预热结果决定可用性。9300 属于旧协议，不能互换。','standalone/audio'),
  service('gateway','network','模型网关','HTTP / WS · 8790','受管工作流 / mjsip.reply','按工作流分派判轮、转写、合成和文字请求。外部文字服务凭据由网关持有。','语音留在本机。获准的文字和必要上下文发往 GPT，日常与评测共享额度。','绑定或额度错误时停止外发。独立部署可按专库绑定另选 HTTPS 出口。','daily/managed'),
  service('speech','head','识别与合成','HTTP · 19372','Python / 本机声音服务','Qwen3-ASR 做主识别，SenseVoice 做短段识别，Kokoro 做合成。','工作流返回文本或语音。独立 Java 可直接按相同端口访问。','分开核对主识别、短段和非静音合成。单项成功不能代表全链路可用。','standalone/audio')
 ],
 note:'网页拨测与 SIP 电话复用同一 Java 进程。网页无需额外媒体端口或 FreeSWITCH。独立模式可直接连 19300 与 19372。另有按需进程 19382 承接语、19383 CAM++、19384 TEN。'
}
export const maps={parallel,call,turn,media,answer,topology,trace,recovery}
for(const [id,map] of Object.entries(maps))map.edges=links[id]

export const examples={
 complete:{label:'正常接话'},pause:{label:'停顿后续说'},interrupt:{label:'主动打断'},
 aside:{label:'旁话与追问'},failure:{label:'故障与释放'}
}
