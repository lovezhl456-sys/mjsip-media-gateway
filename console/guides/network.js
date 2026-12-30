import {call,turn} from './maps.js'

const service=(id,icon,title,subtitle,owner,input,output,fault,step,kind='main')=>
 ({id,icon,title,subtitle,owner,input,output,fault,step,kind})
const topology={
 name:'进程与端口',title:'日常 9989 的本机拓扑',lead:'箭头从访问方指向服务。所有本机端口绑定回环地址，图中不显示实时运行状态。',focus:'java',
 edges:['0r','1d','2d','4l','5l','4d','7l','7r'],
 nodes:[
  service('web','eye','追踪站点','HTTP · 8080','Nginx / voice-center','浏览器访问本机静态资源、受管状态文件及合成归档。','仅转发获准的只读诊断请求。指南和架构可独立打开，不触发自检或拨号。','静态资源缺失查发布清单，403 查同源与请求头，502 查 Java 接口。','daily/site'),
  service('api','chart','诊断接口','GET · 19792','Java / diagnostics','读取日常通话、待写入事件和已授权合成自检信息。与控制器同一进程。','按通话 ID 和轮次返回已遮盖的事件，历史由后台任务写入专库。','诊断关闭时核对发布号、日常配置、回环绑定和是否含测试通道。','daily/site'),
  service('client','calls','电话终端','PCMA / PCMU','本机 SIP 客户端','在终端拨 sip:9989@127.0.0.1:15089。','发起本机信令协商，按 SDP 交换 G.711 音频。','未接入外部 PBX。无法接通时先确认分机、端口与席位。','daily/verify'),
  service('db','database','独立专库','MySQL · JDBC','MySQL 8.4 / voice_gateway','接收模型配置、预算预占、用量和诊断写入。手动部署示例端口 33393，实际以 DB URL 为准。','在配置行锁内完成额度检查。诊断表与费用凭据分开管理。','账本不可用时不能绕过预占。保留待核对用量，按权限恢复原实例。','daily/db'),
  service('java','stack','Java 中控','JDK 21 · 19792','Java / mjsip-media-gateway','接听许可、媒体帧、声学输出、文字结果、播放回执。','控制单通生命周期与播放。/healthz 和 /v1/sessions 在本机管理端访问。','先看会话数和生效版本。日常接听与独立评测使用不同的指针和配置。','daily/managed','core'),
  service('rtp','wave','信令与媒体','UDP · 15089','MjSIP / Media Core','SIP 信令使用 15089，RTP 与 RTCP 在 46200–46219 协商。','在 Java 进程内交付上下行采样并记录发送回执。','信令正常但无声时查 SDP、回环地址、RTP 端口和编解码。','daily/host'),
  service('atd','activity','声学判轮','WS · 19300','Python / Fish ATD','Java 持有判轮会话，通过工作流或独立回环连接模型进程。','按拍返回标签与概率。独立 Java 默认端口同为 19300。','启用策略和预热结果决定可用性。9300 属于旧协议，不能互换。','standalone/audio'),
  service('gateway','network','模型网关','HTTP / WS · 8790','受管工作流 / mjsip.reply','按工作流分派判轮、转写、合成和文字请求。外部文字服务凭据由网关持有。','语音留在本机。获准的文字和必要上下文发往 GPT，日常与评测共享额度。','绑定或额度错误时停止外发。独立部署可按专库绑定另选 HTTPS 出口。','daily/managed'),
  service('speech','head','识别与合成','HTTP · 19372','Python / 本机声音服务','Qwen3-ASR 做主识别，SenseVoice 做短段识别，Kokoro 做合成。','工作流返回文本或语音。独立 Java 可直接按相同端口访问。','分开核对主识别、短段和非静音合成。单项成功不能代表全链路可用。','standalone/audio')
 ],
 note:'同一 Java 进程内包含诊断接口和信令媒体。独立模式可直接连 19300 与 19372。另有按需进程 19382 承接语、19383 CAM++、19384 TEN。'
}
export const maps={call,turn,topology}

export const examples={
 complete:{label:'正常接话',events:[
  ['客户说话','上行帧进入声学判轮，识别窗口并行更新。'],['确认句末','Java 核对尾音、续说和稿件版本，决定是否提交。'],
  ['生成与合成','核对预算与内容。承接语只在满足条件时单独播放。'],['正文发出','核对首段实收，完整发出的分句才能写入历史。']
 ]},
 pause:{label:'停顿后续说',events:[
  ['说到一半','客户说“我打算在阳台上种”，随后停顿。'],['核对未完句','若 guard 收到匹配的 unfinished，原本可提交时短暂保留。'],
  ['客户又开口','当客户补充“薄荷”时撤销旧稿，重新确认问题。'],['超时也能答','没有继续说话时释放本次等待，原判轮可继续提交。']
 ]},
 interrupt:{label:'主动打断',events:[
  ['客户说“等一下”','识别近端起声，排除播放回声，短段转写寻找叫停意图。'],['先暂停','明确命令和新鲜声学证据满足策略时，允许提前冻结播放。'],
  ['核对意图','确认改口后撤销旧代次。若是旁人说话或误判，允许恢复。'],['重新回答','沿用已确认上下文，新答不拼入旧分句。']
 ]},
 failure:{label:'故障与释放',events:[
  ['可选服务无响应','识别或判轮旁路不可用时记录原因，原策略继续工作。'],['必要资源故障','若准入依赖或预算不满足则拒接，正式文字请求不自动换模型。'],
  ['释放本通资源','取消过期任务，关闭判轮会话，清除本通声纹与音频窗口。'],['核对恢复','检查槽位、用量和诊断证据，合成回环通过后再接入。']
 ]}
}
