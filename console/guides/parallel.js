import {node,call,turn} from './maps.js'
import {answer} from './pipeline.js'

// 一通 9989 电话内的判断关系。并行代表证据可独立推进，不承诺硬件同时执行。
const take=(map,id)=>map.nodes.find(n=>n.id===id)
export const parallel={
 name:'并行调用链',title:'一通电话，多路证据并行返回',focus:'loop',
 lead:'各路按自己的节拍工作。Java 收到一条结果就核对一次当前窗口和播放状态，无需等所有模型返回。',
 nodes:[
  take(call,'phone'),take(call,'media'),
  node('split','filters','回声过滤与分流','8 / 16 kHz','AtdSpeechCall / TelephoneEcho','每 20 ms 用 8 kHz 参考检测本通已经播放的回声。收到可用的宽带帧时，同时保留 16 kHz 原音。','WebRTC VAD 使用滤波后的 8 kHz 帧。TinySilero 在 16 kHz 分支估计人声，均衡模式的 AGC2 只调整识别副本。补偿帧不提供起声证据。','同一次近端起声会影响旧答、切窗与末音复核。单个 VAD 标记不会直接触发正式提交。','standalone/caller'),
  take(turn,'vad'),take(turn,'fish'),
  node('main','bubble','主 ASR','Qwen3-ASR','RecognitionWindow / Qwen3-ASR-0.6B','16 kHz 的主识别窗口，按 from 与 through 取音。主窗口最多 90 秒，另留 3.2 秒判轮余量。','按需刷新部分稿和定稿。只保留最新待刷位置。完全相同的音频可复用结果，定稿可提升相同在途任务的优先级。','末音覆盖不足或否定、数字被修订时重新复核。主识别和正式 TTS 共用设备调度，短段识别走独立 CPU 队列。','standalone/audio'),
  take(turn,'ten'),
  node('short','time','短段 ASR','SenseVoice','InferenceScheduler / SenseVoiceSmall','较短的近期语音片段，按窗口进度或重叠发声触发。独立的 short-inference 单线程处理短识别。','优先发现“等一下”、否定、改口等信号，也可复听主稿歧义。短稿与新鲜 ATD、近端持续发声一起支持临时暂停。','复核限时含排队。超时、窗口更换、覆盖过旧或主短稿有冲突时不能仅凭旧短稿清队。','standalone/audio'),
  take(turn,'target'),
  node('speaker','person','主讲人识别','CAM++','SpeakerWindow / SpeakerVerifier','同通首轮无回声与播报竞争、有效声至少 1.6 秒才留参考。后续窗口有效声满 800 ms 首查，再累积至少 600 ms 可复查。','余弦相似度低于 0.20 提示疑似他人，达到 0.55 提示相似，中间未知。最多一个在途请求。疑似他人只辅助受话人判断。','350 ms 超时，媒体已落后超过 360 ms 的结果丢弃。交接后冻结参考，挂断销毁。阈值尚未做真实电话标定，不能用于认证。','standalone/caller','optional'),
  node('loop','stack','Java 通话循环','串行复核','AtdSpeechCall / JavaSpeechController','音频帧、主稿与短稿、声学事件、可选意见及发送回执。以本通的窗口、音频终点、稿件版本和播放代次核对。','网络与模型任务可以并行。回调回到本通队列，分别判断“这句话是否完整”和“能否撤下正在播的回答”。','迟到或过期的意见丢弃。Fish 退出时双路模式继续独立识别。TEN、声纹和 VAD 缺失都不能卡住主路径。','standalone/java','core'),
  node('judge','check','句末提交','AtdTurns','AtdTurns / AsrEndpoint','ASR 末端与 Fish 事件分别推进，共用当前话轮。取得可用定稿后仍核对续说、弱尾音和当前发言权。','原条件已经满足时，TEN guard 才能用同轮同稿 unfinished 增加一次静音等待。正式授权后才可使用回答。','没有意见就沿原路走。客户再开口则撤销旧终点、旧稿和失效的预合成。','standalone/java'),
  node('play','head','播报中让话','OverlapFloor','OverlapFloor / OverlapSignals','持续近音、新鲜 ATD、短段转写、主稿及原答已播内容。受话人和声纹只在相应选项启用时辅助。','可能追问时暂缓投递，保留队列。明确叫停或确认改口时尝试撤销当前代次。附和和旁话优先保护原答。','暂停误判可以恢复。正式切代后，迟到的旧语音或旧回执不再拥有播放权。','standalone/java'),
  node('cue','time','本机承接语','19382 · 独立选词','WaitingCue / CuePlayback','正式回答仍在等待，已启用本机承接语时并行准备候选。起播不早于最近近端发声加配置阈值，也不早于正式提交加 450 ms。','文字进度与获批分句会撤下未发提示。正文准备好后不必等待选词或提醒计时器结束。','提示首声单独统计，不重置正文失败次数。承接语播出时若客户开始改口，按正文尚未开始处理。','daily/managed','optional'),
  take(call,'reply'),take(answer,'permit'),take(call,'tts'),take(call,'receipt')
 ],
 note:'两路 ASR 直接回传。TEN 只复核符合条件的中间稿，受话人规则结合原问题、已播内容和声纹。'
}

export const parallelSources={
 cue:'ack/WaitingCue',phone:'/sip/SipUdpServer',media:'/media/MediaCoreSession',split:'AtdSpeechCall',
 vad:'audio/SpeechActivity',fish:'control/DetectorEvents',main:'control/RecognitionWindow',
 ten:'TenEvidence',short:'control/InferenceScheduler',target:'Addressee',speaker:'SpeakerWindow',
 loop:'AtdSpeechCall',judge:'AtdTurns',play:'OverlapFloor',reply:'control/MeteredModel',
 permit:'policy/ReplyAuthorization',tts:'inference/LoopbackInference',receipt:'PlaybackEvidence'
}
export const parallelLinks=[
 ['phone','media','SIP / SDP'],['media','split','20 ms / 帧'],
 ['split','vad','8 kHz',true],['split','fish','16 kHz'],['split','main','主窗口'],['split','short','短窗口'],['split','speaker','有效声',true],
 ['vad','loop','起声 / 停声',true],['fish','loop','标签 / 概率'],['main','loop','部分稿 / 定稿'],['short','loop','叫停 / 改口'],
 ['main','ten','稳定稿',true],['ten','loop','句末意见',true],
 ['short','target','短稿',true],['speaker','target','疑似他人',true],['target','loop','现场旁话',true],
 ['loop','judge','句末复核'],['loop','play','抢话确认'],['judge','reply','已提交'],['play','receipt','暂停或切代'],
 ['judge','cue','等待正文',true],['cue','receipt','提示音',true],['reply','permit','候选分句'],['permit','tts','授权文本'],['tts','receipt','PCM'],['receipt','loop','回执']
]
