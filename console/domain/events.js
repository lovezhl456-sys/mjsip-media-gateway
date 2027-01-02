// 事件时间为本通毫秒。带 _us 的字段保留原始单位，不能直接相加。
export const stages = [
  ['input','接入与来电','#7c86ac'],['vad','上行人声','#168475'],['atd','话轮判断','#5968e5'],['asr','语音识别','#328dc6'],
  ['llm','文字回答','#9557d6'],['tts','语音合成','#cc8732'],['cue','承接语','#cc6399'],
  ['play','播放与实收','#009c86'],['end','中断与结束','#d25c50']
]
const labels = {
 vad:{vad_start:'人声开始',vad_end:'人声结束',vad_limit:'人声区间达到记录上限',vad_unavailable:'人声检测不可用'},
 input: {audio_quality:'收包与播放质量',acoustic_quality:'人声与回声处理',playbook:'业务剧本事件',ws_first_rtp:'网页首个上行包',ws_media:'网页媒体统计',sip_invite:'收到来电',sip_setup:'建立会话',media_open:'媒体就绪',sip_answer:'接听响应',sip_ack:'接听确认',listen:'建立识别窗口',caller_start:'来电人开口',caller_end:'上行末声',ready:'中控就绪',near_candidate:'近端起音',media_summary:'媒体统计',last_voice:'Java 近端末声'},
 atd:{
  ten_request:'TEN 复核句末',ten_finished:'TEN 判断已说完',ten_unfinished:'TEN 判断未说完',
  ten_wait:'TEN 提示等待，仅记录',ten_pending:'TEN 尚未返回，沿用原判断',ten_no_match:'TEN 无匹配转写',
  ten_late:'TEN 超时',ten_unavailable:'TEN 判轮不可用',ten_hold:'延后提交等待续说',
  ten_release:'续说复核结束',ten_shadow_hold:'TEN 对照建议再听',ten_resumed:'复核期间继续说话',
  address_ai:'向助手说话',address_other:'疑似对旁人说话',address_unknown:'受话人未确定',early_command:'明确插话提前暂停',
  speaker_reference:'已选通内主讲人参考',speaker_match:'与主讲人相似',speaker_other:'疑似其他说话人',
  speaker_unknown:'说话人不确定',speaker_unavailable:'声纹比较不可用',speaker_handoff:'交接后停用原参考',
  detector_ready:'检测协议已核实',detector_warming:'判轮首拍追赶中',detector_current:'判轮已追上进度',
  dual_turn:'双路判轮',asr_only:'独立识别判轮',asr_fallback:'本通切为独立识别',
  atd_rejected:'检测协议不符',atd_stalled:'检测进度滞后',atd_disconnected:'检测连接中断',atd_protocol:'检测帧序异常',detector_late:'检测标签迟到',
  asr_open:'识别确认开口',asr_no_takeover:'已听完，接话依据不足，保留原答',asr_end_stable:'稳定问句触发定稿',asr_end_safe:'连续停顿后请求定稿',asr_confirm:'稳定转写结束附加等待',
  goal_normal:'延续当前问题',goal_switch:'切换问题',goal_retract:'撤回问题',goal_change:'修订问题',commit_draft:'提交并复用草稿',commit_final:'按定稿作答',eot_dynamic_guarded:'动态确认保护',breath_hold:'等待弱声续说',breath_resume:'弱声后继续',shadow_resume:'复核后继续',shadow_voice:'复核发现人声',voiced_after_breath:'换气后续说',turn_start:'确认开口',first_tick:'ATD 首拍',turn_end:'检测到句末',eager:'预判句末',resume:'续说',resumed:'恢复聆听',tail_check:'检查尾音',low_end:'低置信句末',eot_low:'低置信句末',eot_hold:'等待句末复核',eot_release:'解除句末等待',eot_measured:'静音时长确认',eot_guarded:'保留确认',eot_dynamic:'动态确认',eot_dynamic_low:'动态低置信确认',dynamic_low:'动态低置信确认',dynamic:'动态确认',hold_release:'解除句末等待',speech_vote:'检测发声',take_vote:'检测让话',atd_speak:'检测发声',atd_taken:'检测让话',atd_third_party:'检测旁话',atd_backchannel:'检测附和',commit:'正式提交',weak_candidate:'弱声候选',continuation_wait:'等待续说',wait_for_user:'等待来电人',shadow_hold:'二次确认',backchannel_overlap:'附和与旧声重叠'},
 asr:{stale_asr:'旧识别结果已丢弃',asr_request:'请求转写',asr_timing:'识别耗时',asr_first:'首次识别',short_text:'短句识别',overlap_short:'插话短句识别',asr_partial:'增量转写',asr_stable:'转写稳定',asr_final:'最终转写',asr_failed:'识别失败',empty_asr:'转写为空',asr_decoding:'解码中',asr_superseded:'已由新窗口接替',asr_cached:'使用缓存转写'},
 llm:{reply_failed:'正文生成失败',draft:'开始起草',draft_reuse:'沿用草稿',draft_miss:'放弃草稿',draft_failed:'草稿失败',draft_first:'草稿首次输出',draft_revised:'草稿已修订',model_request:'文字模型请求',llm_first:'首批文字',first_clause:'首个获准分句',reply_local:'本地规则回答',local_draft_reuse:'沿用本地草稿',response_complete:'生成结束',response_limited:'达到长度限制',model_timing:'模型耗时',usage:'模型用量',fixture_request:'请求固定回复',fixture_write:'返回固定文字',warm_ready:'连接已准备',warm_start:'开始预连接'},
 tts:{preview:'首段预合成',tts_request:'提交合成请求',tts_audio:'合成音频就绪',tts_timing:'合成耗时',trim:'裁剪前导静音',draft_audio_hit:'命中预合成',draft_audio_miss:'未命中预合成',draft_audio_join:'接续预合成',draft_audio_unavailable:'预合成不可用',draft_audio_fallback:'回到正常合成',synthesis_failed:'合成失败',tts_failed:'合成失败'},
 cue:{ack_query:'安排等待提示',ack_none:'未选出可播提示',ack_late:'提示超过播放时限',ack_unavailable:'提示选择不可用',ack_skip:'已取消待播提示',ack_begin:'承接语入队',ack_sent:'承接语首帧已发',ack_end:'承接语结束',ack_cut:'撤回承接语',received_ack:'实收承接语'},
 play:{ws_rendered:'浏览器渲染回执',ws_cleared:'浏览器清除旧代次',pending_ready:'短回应后允许继续原答',release:'允许播放',first_sent:'正文首帧已发',first_content:'正文出现有效声',sentence_sent:'完整分句已发',reply_done:'本轮播放完毕',received_content:'实收正文起声',notice_requested:'申请故障提示',notice_first_sent:'故障提示开始',notice_done:'故障提示结束',playback_resumed:'恢复旧答',keep_speaking:'继续原答',closing_ack:'答完后的简短回应',pending_address:'首答前的短促回应',release_held:'暂缓放音',utterance_end:'本轮结束',utt_end:'本轮结束',echo_filtered:'回声抑制'},
 end:{withdraw:'撤回草稿',failed:'处理失败',barge:'插话时有旧声',old_stop:'旧声停止',floor_taken:'正式让话',floor_requested:'请求让话',playback_paused:'暂时停播',queue_cleared:'清除旧答',pause_words:'识别支持暂停',pause_voice:'发声支持暂停',responsive_atd:'判轮支持暂停',responsive_asr:'识别支持暂停',empty:'回答为空',silent:'无有效声音',reply_timeout:'回答超时',recovery_needed:'等待恢复',recording_cut:'观察窗结束仍有声',sip_end:'信令结束',close:'会话结束',notice_failed:'提示失败',notice_timeout:'提示超时',detector_late:'判轮滞后',measurement_conflict:'计量字段冲突',stale_output:'过期回答丢弃'}
}
const index=new Map(Object.entries(labels).flatMap(([stage,group])=>Object.entries(group).map(([key,name])=>[key,{name,stage}])))
export function eventMeta(key) {
 const item=index.get(key)
 return item??{name:key,stage:key.startsWith('asr')?'asr':key.startsWith('tts')?'tts':key.startsWith('draft')?'llm':'atd'}
}
export const sourceName=c=>({daily:'日常电话',check:'中控自检',ledger:'仅账本',archive:c.fixture?'固定回放':'合成实拨'})[c.source]||'未知来源'
export const modelName=c=>c.fixture?'固定文字':c.model||'未记录'
export const num=v=>typeof v==='number' && Number.isFinite(v)
export const first=(list,...kinds)=>list.find(e=>kinds.includes(e.kind))
export const when=(list,...kinds)=>first(list,...kinds)?.at??null
export const delta=(end,start)=>num(start)&&num(end)&&end>=start?end-start:null
export const quantile=(values,q=.5)=>{
 const all=values.filter(num).sort((a,b)=>a-b)
 if(!all.length)return null
 const at=(all.length-1)*q,left=Math.floor(at)
 return all[left]+(all[Math.ceil(at)]-all[left])*(at-left)
}
export const bad=e=>/failed|timeout|silent|empty|_cut|withdraw|cleared|recovery|conflict|rejected|_late/.test(e.kind)||e.data?.cancelled===true
export const stageById=id=>stages.find(x=>x[0]===id)||stages[0]
export const timeLabel=v=>!num(v)?'—':v>=1000?(v/1000).toFixed(2)+' s':v>0&&v<1?(v<.01?'<0.01':v.toFixed(2))+' ms':Math.round(v)+' ms'
export const stamp=v=>{if(!num(v))return '—';const t=Math.round(v);return Math.floor(t/60000).toString().padStart(2,'0')+':'+String(Math.floor(t%60000/1000)).padStart(2,'0')+'.'+String(t%1000).padStart(3,'0')}
export const costLabel=v=>num(v)?'＄'+v.toFixed(7).replace(/0+$/,'').replace(/\.$/,''):'—'
export const statusName=key=>({ready:'可以接听',busy:'正在通话',stopping:'正在排空',starting:'启动中',recovering:'恢复中',testing:'隔离评测中',checking:'合成自检中',stopped:'已停止',failed:'启动失败',unknown:'状态未知',absent:'未安装'})[key]||'状态未知'
