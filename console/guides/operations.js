import {node} from './maps.js'

export const trace={
 name:'追踪与数据',title:'同一通电话留下三种记录',focus:'history',
 lead:'从上到下依次是 SDK 耗时、通话诊断和模型用量。三条路径各自写入，失败影响也不同。',
 nodes:[
 node('timing','time','阶段计时','媒体 · 信令 · 清理','SessionManager / GatewaySession','会话 ID、路由、当前 generation 和本机单调时钟。','标记 sip.ack、media.open、rtp.tx.queue 和 call.closed 等节点。区分处理耗时、排队耗时与整通生命周期。','缺少计时配置时使用关闭路径。不能把事件缺口解释成该环节耗时为零。','daily/site'),
 node('sdk','activity','Voice Trace SDK','异步批量 · Java 17','VoiceTrace / 0.1.2','VOICE_TRACE_URL 启用上报。每条事件带 trace_id、phase、generation、start_us 和 duration_us。','默认队列 8,192 条，每批最多 128 条。后台发送 JSON，标签只放匿名标识。','队列饱和或上报失败计入 dropped，后续批次报告数量。失败事件本身不重放，不控制电话。','daily/build','optional'),
 node('collector','network','独立采集端','HTTP POST · JSON','外接事件接收端','接收 dropped 与 events。上报目的地由环境指定，SDK 仓只提供客户端和自检接收端。','以 trace_id 关联事件，用 generation 区分旧答和新答。start_us 与 duration_us 单位均为微秒。','接收端不可用时先看丢弃计数。诊断站点有历史记录也不能证明外部采集成功。','daily/site','optional'),
 node('journal','list','诊断事件','通话 · 轮次 · 事件','CallJournal / Registry','通话循环已决定的事件、遮盖后的正式文本和已发分句。','在本机内存登记，后台写入。诊断层观察结果，不参与播放、判轮或账本决策。','日常入口不录音。没有接听端音频或可验证回执时，保留缺失状态。','daily/site'),
 node('history','database','通话历史','atd_call_trace','DiagnosticStore / TraceRepository','按通话归集诊断记录，后台任务从 Registry 取待写内容。','独立写入诊断表，避免媒体线程等待数据库。后台任务初次延迟 250 ms，后续按 900 ms 固定间隔调度。','写入尚未完成时先核对运行中或待写记录，再查专库。调度间隔不能当作数据可见性承诺。','daily/db','core'),
 node('read','eye','只读诊断','8080 → 19792','DiagnosticController / Nginx','浏览器访问同源的受限诊断接口，合成归档由静态站单独读取。','展示当前通话、历史和轮次证据。接听端缺证时单独标记发送口径。','停机时保留可用归档。静态页可访问不代表 Java 正在接听；切勿对外暴露本机接口。','daily/site'),
 node('reserve','stack','请求预占','RESERVED','MeteredModel / VoiceStore','建呼只读检查只覆盖最低金额。发出真实请求时以输入上界、输出限制和费率快照核验。','在事务内锁定配置行并预占，通过后才允许这次请求外发。草稿也可能进入此路径。','并发请求可能耗尽余额，建呼通过后仍会拒绝新请求。不能跳过预占改投其他供应商。','daily/db'),
 node('usage','bubble','用量回执','请求标识 · token','MeteredModel / Usage','请求是否实际发出、供应商返回的用量、原预占记录。','区分确定未发送、确认用量和已发但用量未知。取消生成后仍需处理已开始的结算。','流式输出中断时不可凭已有文字推算实际扣费。缺乏用量证据时保留预占。','daily/db'),
 node('settle','check','账本结算','ACTUAL · UNKNOWN','MysqlVoiceStore','按原费率和确认的 token 数结算。确认未发送的请求登记为 UNSENT。','ACTUAL 按确认用量入账，UNSENT 释放预占。UNKNOWN 保留预占，待有可靠证据再核对。','结算写入失败可能仍为 RESERVED，并阻止本通后续请求。挂断或超时不能自动退款。','daily/db')
 ],
 note:'查“为什么慢”看阶段时钟，查“为什么接话”看轮次事件，查“是否已计费”看请求账本。三个结论各有证据来源。'
}

export const recovery={
 name:'故障与恢复',title:'一通电话在哪些条件下可以继续',focus:'error',
 lead:'接听前核对准入。接通后区分检测器退出、单次无声和持续故障，只有终止路径才进入释放。',
 nodes:[
 node('admit','calls','接听许可','配置 · 余额 · 席位','SessionManager / TelephoneSeat','新的 INVITE、媒体条件、线路配置、必要依赖及可用额度。','条件满足才接入。单席忙时第二通返回 486，不能挤占已接通的通话。','已知必要依赖不可用时拒接。区分启动时要求的检测器与允许独立识别的配置。','daily/host'),
 node('session','stack','本通控制','串行事件队列','AtdSpeechCall / AtdComponents','信令、媒体进度、识别回调和分句回执。','通内决策在同一队列执行。网络、数据库与设备推理在外部工作线程执行，完成后重新核对窗口和代次。','迟到回调不可以覆盖新答。用户叫停、主动取消和人工切代不增加服务失败次数。','standalone/java'),
 node('lag','time','检测器落后','序号 · 音频进度','DetectorProgress','已握手但首拍滞后时，最多允许在启动后 3,200 ms 音频内追赶，期间识别继续。','差距缩小至 640 ms 以内才重新用于判断。运行中落后超过 1,280 ms 时双路转为独立识别。','握手失败、断开或帧序错误也可能触发退出。追赶阶段不重放过期业务判断。','standalone/audio'),
 node('notice','alert','终止提示','本地合成 · 1 次','FailureNotice','连续两次已提交回答无声失败，或本通无法恢复的配置、授权、计量故障。','尝试一次本地提示。音频不超过 6 秒，合成与发送共用 8 秒时限。提示不入助手历史，不请求正式模型。','音频无效、超时或对端先挂机时放弃提示。不会自动改拨或转人工。','daily/verify'),
 node('error','refresh','无声失败复核','按正式回答计次','JavaSpeechController / CallFailure','正式回答在出声前失败，例如无有效正文、空 PCM，或无待播帧且 18 秒没有进展。','每个正式回答最多计一次。首次临时故障允许原通重问，正文首个非全零发送回执重置次数。','承接语不能清零。连续两次无声失败走提示。持续故障可直接终止，用户打断单独处理。','daily/verify','core'),
 node('asr','bubble','独立识别','asr_fallback','AsrEndpoint / AtdTurns','双路模式本通退出 Fish ATD，仍有可用的主识别与话轮状态。','保留原识别窗口、定稿和回答代次。原通还能继续对话和插话，检测器只在下一通重试。','记录退出原因。独立识别无法替代合成、授权或账本，后续正式回答的故障仍独立处理。','standalone/audio'),
 node('stop','close','结束通话','BYE · 取消','GatewaySession','本地终止、正常挂机或对端先挂。','终止代次，撤下未播帧、在途识别、候选回答和声纹引用。允许时发送 BYE。','已发包可能停留在终端缓冲。不能因业务已取消就中断已开始的账本清算。','daily/rollback'),
 node('drain','filters','独立排空','draining · 清算','SessionManager / 判轮工作线程','媒体端口、后台任务、判轮连接及未决用量。','分开归还网关会话、端口和检测器席位。判轮工作线程排空后才归还单席。','draining=true 时仍在释放。连接关闭不保证下一通已经能使用判轮服务。','daily/rollback'),
 node('verify','check','恢复检查','下一通合成回环','运行状态 / 本机自检','上通会话、端口、模型占用、待结算状态与下一通合成输入。','核对实际版本、能接听、首段正文可听、再次释放。启用判轮时另查连接和占用。','健康接口成功不能证明整通可用。独立识别配置下也不要求存在检测器连接。','daily/verify')
 ],
 note:'“继续原通”与“下一通可接”是两次判断。先确认当前能否继续送音，再核对会话、端口、推理席位和结算。'
}
