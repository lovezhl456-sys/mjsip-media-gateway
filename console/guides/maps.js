// 方位对应三列节点，边只表示当前视图的主关系；并行条件和旁路单独标明。
export const node=(id,icon,title,subtitle,owner,input,output,fault,step,kind='main')=>
 ({id,icon,title,subtitle,owner,input,output,fault,step,kind})
const call={
 name:'通话全链路',title:'从来电到听见回答',lead:'按箭头读一通电话的主路径。预连接、转写和判轮可以并行。',focus:'control',
 nodes:[
  node('phone','calls','来电接入','SIP · 9989','本机 SIP 终端 / 网页语音测试','电话用 SIP/UDP。网页使用 voice-test.v1，一条 WebSocket 交错发送完整 SIP 和二进制 RTP。','中控核对分机、席位、模型配置和额度。9989 进入普通对话，启用剧本的 9988 固定接通时版本。','席位已占用时第二通返回 486。先查活动通话和评测互斥。','daily/verify'),
  node('media','wave','媒体收发','RTP · 20 ms','Media Core / WsRtpMediaSession','UDP 电话按 SDP 选择编码。网页拨测由 WsRtpMediaSession 解封 G.711 RTP。两条路径均以 20 ms 为一帧。','电话按每条腿的时钟交付，分别保留 8 kHz 参考和可用的宽带原音。播放代次与发送回执随帧传递。','网页查麦克风、收发包数和播放队列。电话查 SDP、编解码和 RTP 地址。','daily/host'),
  node('window','filters','上行处理','回声处理 · 切窗','Java / 通内音频窗口','上行采样、已播放音频和语音活动。','声学帧持续进入判轮，独立窗口交给短段与主识别。可选 VAD 标记真实采样位置。','回声不能当成新指令。弱声、尾音和静音边界要结合原始时序检查。','standalone/caller'),
  node('reply','bubble','生成正文','voice-llm · GPT','Java / MeteredModel','通过校验的当前问题、必要上下文和专库配置。受保护的明确答复可在 Java 本地生成。','外部生成需先预占，按流式分句返回内容并核对用量。受管入口只向文字模型提供所需文字。','用量不明保留预占。生成失败不换模型，按通内规则重问或给出独立提示。','daily/db'),
  node('control','stack','话轮控制','Java · 提交与撤销','AtdSpeechCall / AtdTurns','Fish 标签、识别稿、近端语音、当前播放状态和选配证据。','Java 决定继续听、暂停、提交或撤销。9988 的 CallFlow 只接收正式输入和有效的业务回执，按键与语音共用场景。','续说、改口或换轮后撤销旧候选。迟到的判断没有播放权。','standalone/java','core'),
  node('models','activity','识别与判轮','ASR ∥ Fish ATD','本机模型进程','主识别读取当前较长窗口，短识别读取短窗，Fish 保留本通声学上下文。','Qwen3-ASR 与 SenseVoice 交回文字，Fish 返回标签与概率，由 Java 对齐时间。','判轮服务被设为必需时，启动异常阻止接入。允许独立识别时按配置继续。','standalone/audio'),
  node('review','check','分句审核','内容 · 代次 · 许可','Java / 回答与播放控制','本地答复或流式候选分句、业务回执、当前播放代次。','只放行获准的内容。开启预合成时可先生成音频，仍要单独获得播出许可。','未确认办理结果不得口头承诺成功。旧代次、未通过审核的分句不进入播放。','standalone/java'),
  node('tts','head','语音合成','Kokoro · 24 kHz','本机声音服务','指定分句、音色与速率。正式回答和可选本机承接语采用不同的触发规则。','音频返回 Java 后按电话采样与播放节拍下发。承接语与正文首音分开计时。','核对音色、非静音输出和首段裁剪。过期的预合成音频不得补播。','standalone/assets'),
  node('receipt','calls','电话下行','RTP · 发送回执','Java / 终端','有播放许可的音频和当前发送队列。','发送回执确认哪些分句能写入历史。接听端实收才可确认对方何时听见正文。','打断后清除旧代次未发内容。挂断后取消在途任务、释放模型槽并结算。','daily/verify')
 ],
 note:'分句只有在完整发出后才计入助手历史。日常电话不录音，无法用“已发出”证明对方听清。'
}
const turn={
 name:'判轮与打断',title:'什么时候应该让话',lead:'声学和识别并行。Java 同时看原始证据和可选意见，再决定是否让话。',focus:'judge',
 nodes:[
  node('vad','wave','人声起停','WebRTC VAD','通内 WebRTC VAD','8 kHz、20 ms 帧，位于回声处理之后。连续两帧阳性确认起声，三帧阴性确认停声。','以连续段第一帧为时间标记。vad_start 和 vad_end 帮助复核时间线，末音由其他证据共同确认。','缺少库时回到既有近端判定。VAD 停声不表示句意完整。','standalone/caller','optional'),
  node('fish','activity','声学判轮','Fish ATD','独立判轮进程','持续收到本通语音和必要前视。按 320 ms 一拍计算。','返回声学标签与概率。Java 结合近端音量和识别稿核对接话、续说和插话。','单个 taken 标签不能直接清队。按配置区分必需、可选和关闭。','standalone/audio'),
  node('asr','bubble','文字识别','短段 ∥ 主识别','SenseVoice / Qwen3-ASR','短窗口优先寻找明确叫停、改口。主窗口覆盖较长的业务问题。','按采样位置回送草稿、稳定稿和最终稿。有效的当前文本可另交 TEN。','尾音、否定、数字变化使旧稿失效。主稿与短稿冲突时由 Java 复核。','standalone/audio'),
  node('speaker','person','主讲人比对','CAM++ · 19383','本机声纹服务','首轮干净参考需有效人声至少 1.6 秒。后续片段累计 800 ms 后开始比较。','返回相似、疑似他人或未知。只在本通使用，明确交接后冻结原参考。','参考受污染、超时或得分居中时保留未知。声纹不能证明身份或替代授权。','standalone/caller','optional'),
  node('judge','stack','联合判断','轮次 · 时钟 · 版本','Java / AtdTurns','并行证据按通话、窗口、最后语音位置和文本版本对齐。','先执行原有提交条件。只有命中同轮同稿的有效 TEN 结果才可能追加等待。','继续说话或改稿会作废旧证据，模型缺失时沿用原决策。','standalone/java','core'),
  node('ten','time','句末复核','TEN Q4 · 19384','LocalTenModel / TenEvidence','输入当前中间稿，去掉末尾自动标点，单次预测 finished、unfinished 或 wait。','默认 off。shadow 只记录。guard 仅为未完句增加一次静音等待，最多 320 ms，且不越过末声后 1.6 秒。若已起声，另按近端规则复核。','未返回、超过 300 ms、无效标签或稿件变更时不额外等待。finished 不能提前放行，wait 仍由原有等待规则处理。','standalone/ten','optional'),
  node('target','target','受话人判断','短稿 · 对话上下文','Java / 受话人规则','短段文字、原问题、实际已播内容，必要时参考声纹。','区分对 AI 讲话、现场旁话和不确定。辅助判断是否需要暂停或保持原回答。','不能只因称呼、静音或声纹差异拒绝客户。多人叠说仍需独立复核。','standalone/caller','optional'),
  node('play','head','播放控制','可逆暂停 · 撤销','Java / 播放代次','当前回答、插话证据和受话人判断。','明确叫停可先暂停，确认后再撤销旧内容。旁话或证据不足时可恢复播放。','暂停不等于清队。真正撤销时要让旧回调和排队的旧音失效。','standalone/java'),
  node('resume','refresh','续说与交接','恢复 · 合并 · 重答','Java / 通内状态','新的语音、恢复许可或已确认的改口内容。','能继续则合并续说，需重答则推进代次。挂断时一起释放声纹和异步请求。','重问时只允许使用确认过的上下文，不能拿旧稿覆盖新要求。','daily/verify')
 ],
 note:'VoxLock 仅用于离线叠说对照。它需要独立的目标参考音，当前没有接入来电或自动覆盖转写。'
}
export {call,turn}
