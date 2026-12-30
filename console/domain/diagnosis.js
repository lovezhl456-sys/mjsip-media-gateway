import {delta,first,when,num,timeLabel,quantile} from './events.js'
import {playbookMarkers} from './playbook.js'
import {elapsedEvidence} from './explanation.js'

export const defaultSlow=2000
export const slowLimits=[1000,1500,2000,2500,3000,4000,5000]
const title={
 unknown:'待核实',failure:'流程失败',empty:'空回答',silence:'无有效声',withheld:'未获正文',cue:'仅承接语',
 ack:'附和误触发',interrupted:'已让话',slow:'等待较长',live:'通话中',ok:'已回答',short:'附和',billing:'仅费用',unheard:'已发出',lateFail:'答后异常'
}
export const severity={lateFail:91,failure:120,empty:118,silence:117,ack:113,withheld:108,cue:105,slow:85,interrupted:76,live:68,unknown:57,unheard:36,ok:32,short:12,billing:0}
export const noReplyTypes=new Set(['empty','silence','failure','cue','withheld'])
export const tone=type=>noReplyTypes.has(type)?'red':type==='slow'||type==='ack'||type==='lateFail'?'amber':type==='ok'||type==='unheard'?'green':type==='interrupted'||type==='live'?'blue':'gray'
export const statusTitle=type=>title[type]??title.unknown
export const phaseColor={confirm:'#6872e8',prepare:'#9e6cd8',synth:'#e4a44e',send:'#2ca793',receive:'#59a1c9',unknown:'#9aa7bb'}
export const phaseName={confirm:'句末与定稿',prepare:'首段准备',synth:'合成等待',send:'播放等候',receive:'发出到实收',unknown:'未分段'}
export const failureNames={
  atd_disconnected:'判轮连接中断',atd_protocol:'判轮或控制协议异常',atd_stalled:'判轮停滞',atd_reply_timeout:'正式回答超时',
  speech_disconnected:'语音服务中断',atd_setup_timeout:'建立会话超时',speech_provider_failed:'模型服务失败',
  atd_uplink_backlog:'上行队列积压',atd_audio_backlog:'下行队列积压',atd_output_rejected:'下行发送被拒绝',
  configuration:'配置不可用',insufficient_budget:'额度不足',sip_answer_timeout:'接听超时'
}

// 不把上游预取、识别、合成等并发区间相加。这里只切分停声后到第一段正文的实历等待。
export function parts(t) {
 const from=t.endAt,to=t.deliveredAt
 if(!num(from)||!num(to)||from>to)return []
 const es=t.events
 const points=[
  ['confirm',t.commitAt,'正式提交'],
  ['prepare',when(es,'tts_request'),'请求合成'],
  ['synth',when(es,'tts_audio'),'音频就绪'],
  ['send',t.sentAt,'首帧发出'],
  ['receive',t.replyAt,'实收正文']
 ]
 let cursor=from, prior=true
 const result=[]
 for (const [key,at,label]of points){
   if(!num(at)){prior=false;continue}
   if(at<cursor){if(at<from)prior=true;continue}
   if(at>to)continue
   if(at>cursor)result.push({key:prior?key:'unknown',at:cursor,to:at,ms:at-cursor,label:prior?label:'截至'+label})
   cursor=at;prior=true
 }
 if(cursor<to)result.push({key:t.measure==='sent'&&num(t.sentAt)?'send':'unknown',at:cursor,to,ms:to-cursor,label:'可核对的终点'})
 return result
}
function fromMarkers(call,sorted){
 const ids=[...new Set(sorted.filter(e=>e.turn>0&&['listen','commit','turn_end','failed','empty','empty_asr','first_sent','asr_final','wait_for_user','silent'].includes(e.kind)).map(e=>e.turn))]
 if(!ids.length && call.source!=='ledger')ids.push(0)
 return ids.map(turn=>{
   const es=sorted.filter(e=>e.turn===turn)
   const last=first(es,'last_voice')
   const c=first(es,'commit')
   const sent=when(es,'first_sent')
   const capture=ids.length===1 ? call.capture:null
   const body=es.filter(e=>e.kind==='sentence_sent'&&e.text).map(e=>e.text).join('')
   return {turn,startAt:capture?.startAt??when(es,'listen','turn_start'),
     endAt:capture?.endAt??last?.data?.speechEndAt??null,
     question:c?.text||'',answer:body,questionSource:'asr',answerSource:body?'sent':null,
     commitAt:c?.at??null,ackAt:capture?.ackAt??null,replyAt:capture?.replyAt??null,
     receivedAt:capture?.receivedAt??null,receivedEndAt:capture?.receivedEndAt??null,
     heardText:capture?.heardText??'',replyEndAt:capture?.replyAt!=null?capture.receivedEndAt:null,
     outcome:num(sent)?'sent':null,
     backchannel:!c&&!!first(es,'keep_speaking','atd_backchannel','closing_ack','pending_address')}
 })
}

function explain(t,c,next,threshold) {
 const es=t.events,find=(...ks)=>first(es,...ks)
 const outcome=t.outcome, inFlight=c.status==='live'&&!next
 const fail=find('failed','reply_timeout')||(!next&&c.events.find(e=>e.kind==='failed'&&!e.turn))
 const cue=num(t.ackAt)||num(t.ackSentAt)
 const aborted=find('queue_cleared','ack_cut')||first(next?.events||[],'floor_taken','barge')
 const cancelled=t.cancelled>0||es.some(e=>e.data?.cancelled||e.data?.status===499)
 const endLabel=t.measure==='heard'?'实收正文':'正文发出'
 const checked=num(t.replyAt)
 const describe=(type,headline,detail,at,clue='')=>({type,headline,detail,at:num(at)?at:(t.endAt??t.startAt??0),clue})
 if(c.playbook&&!fail){
   if(num(t.delivered))return describe('unheard','剧本提示已发完','已核对整段提示的发送回执。对端是否实际听到仍需接收侧证据。',t.delivered)
   if(num(t.revoked))return describe('interrupted','剧本提示已撤销','旧提示不再具备播放或确认资格。请在剧本轨迹里核对后续分支。',t.revoked)
   return describe(inFlight?'live':'unknown','尚无完整播报回执','这一步可能在等待输入、等待业务结果或已经挂机。',t.startAt)
 }
 if(outcome==='unexpected_commit')return describe('ack','一声附和触发了新回答','脚本将这句标为附和，但出现了新的正式提交。核对前一轮是否尚未发声，以及让话时的转写是否完整。',t.commitAt,'附和与正式提交并存')
 if(fail||(!next&&c.status==='failed')){
   const code=fail?.data?.reason
   if(num(t.deliveredAt))return describe('lateFail','正文起声后会话异常','本轮已有'+endLabel+'证据。核对故障和终止事件是否影响后续分句。',fail?.at)
   return describe('failure',failureNames[code]||'会话报告了失败',code?'失败信号为 '+code+'。请查看该事件之前最后一个成功环节和恢复动作。':'先核对接听、判轮和语音服务的最后成功事件。',fail?.at,'中控故障信号')
 }
 if(outcome==='empty'||find('empty','empty_reply')){
   const recovered=next&&(num(next.replyAt)||num(next.sentAt))
   return describe('empty','正文返回为空'+(cue?'，只播了承接语':''),'已记录空答事件。'+(cue?'承接语只用于等待，不能算作回答。':'没有可交给合成的正文。')+(recovered?'下一问已恢复回答。':'请核对模型结束原因和文字授权。'),find('empty','empty_reply')?.at,'空答事件')
 }
 if(find('silent')||outcome==='silent')return describe('silence','正文没有产生有效声音','核对合成返回的电平、首帧回执和故障提示。有音频数据也可能是静音。',find('silent')?.at)
 if(!num(t.deliveredAt)&&find('synthesis_failed','tts_failed','asr_failed','empty_asr')){
  const asr=find('asr_failed','empty_asr')
  return describe('failure',asr?'未得到有效转写':'首段语音合成失败',asr?'核对上行声音、识别窗口和转写返回。':'检查合成排队、服务回包和重问提示。',(asr||find('synthesis_failed','tts_failed'))?.at)
 }
 if(!num(t.deliveredAt)&&find('reply_failed')&&find('reply_failed').data?.reason!=='draft_failed'){
   const e=find('reply_failed')
   return describe('failure','正文生成失败',e.data?.reason==='length'?'回答到达长度约束，未形成可播放的正文。':'中控记录了正文失败。核对模型请求、输出结束原因和故障提示。',e.at)
 }
 if(find('pending_address')&&!num(t.commitAt))return describe('short','首答前收到简短回应','中控把这段话判为短回应，没有重新提交。是否播出请查看上一轮的正文和实收记录。',find('pending_address').at)
 if(find('closing_ack')&&!num(t.commitAt))return describe('short','已答完，识别到简短回应','上一轮已播完，本轮没有提交新问题。',find('closing_ack').at)
 if(outcome==='backchannel'||(t.backchannel&&!num(t.commitAt)))return describe('short','附和未触发新回答','该轮用于确认对方在听。应继续原答，避免重复请求。',t.startAt)
 if(inFlight&&!num(t.deliveredAt))return describe('live','本轮还在进行','当前只显示已经发生的动作。挂断后会更新最终证据。',es.at(-1)?.at)
 if(!num(t.deliveredAt)){
  if(aborted||cancelled){
   return describe('interrupted',cue?'承接后让话，原答未播':cancelled?'请求已撤回，原答未播':'用户再开口，原答未播',
     (cancelled?'模型请求发生撤销。':'中控已记录让话。')+'这和模型返回空内容不同。'+(next?'可切到下一轮核对是否接上了新问题。':'请核对实际打断点。'),aborted?.at??next?.startAt)
  }
  if(find('wait_for_user'))return describe('short','等待用户继续','本轮保留话权给来电人，没有新正文。',find('wait_for_user').at)
  if(c.dropped)return describe('unknown','追踪缺失，无法确认是否回答','存在未保存的事件，不能根据缺少回执判断为空回答。',es.at(-1)?.at)
  if(cue)return describe('cue','只找到等待提示','有承接语但未取得正文交付证据。核对是否提前挂断、撤单或超出了采集窗口。',t.ackAt??t.ackSentAt)
  if(next&&num(t.commitAt)){
    if(num(t.audioAt)&&num(next.startAt)&&t.audioAt>next.startAt)
      return describe('withheld','下一问开始时，上一答还没合成好','首段音频在下一问开口后 '+timeLabel(t.audioAt-next.startAt)+' 才就绪。未发现上一答发出或实收的证据。',t.audioAt)
    return describe('withheld','下一问开始前未确认正文','在这一问提交和下一问之间未确认有效正文。'+(find('tts_audio')?'已有合成音频，核对播放保护或用户再次开口。':'需核对生成和合成是否及时完成。'),next.startAt)
  }
  if(find('tts_audio')||find('tts_request')||num(t.commitAt)){
    const last=find('tts_audio')?'音频已就绪，缺少播放回执':find('tts_request')?'请求合成后未见有效音频':'提交后未见正式正文'
    return describe('withheld',last,(c.dropped?'有事件丢失，':'')+'缺少完整的交付证据，不能据此断定用户听到静音。核对挂断点和最后成功的事件。',es.at(-1)?.at)
  }
  return describe('unknown','没有足够的答复证据','未观察到正式提交，可能是尚未说完、窗口被撤回或来电太短。',es.at(-1)?.at)
 }
 if(t.early)return describe('interrupted','来电人停声前已开始回答','检查话轮边界和是否发生抢答。负等待不计入响应时间。',t.deliveredAt)
 if(t.slow){
  const max=t.dominant,k=max?.key
  const blocking=num(t.ackEndAt)&&num(t.audioAt)&&t.ackEndAt>t.audioAt&&t.ackEndAt<=t.deliveredAt+60
  const copy={
   confirm:['等待主要在句末确认与定稿','这段从来电人停声到正式提交，包含判轮、末音复核和转写定稿。核对低置信复核或续说保护。'],
   prepare:['正式提交后，首段准备耗时最长','查看首批文字、首个获准分句和合成请求。这个区间还可能包含策略检查和分句等待。'],
   synth:['首段合成等待最长','核对首段是否复用、排队和推理耗时。预合成可能与文字生成同时进行。'],
   send:[blocking?'承接语占用了播放时段':'音频就绪后等待播放最久','查看承接语、近端再开口和播放暂停。音频准备好后仍需等待放音许可。'],
   receive:['发帧后到实收正文间隔最长','核对前导静音和接收侧录音。该区间不能全部归因于网络。'],
   unknown:['部分等待缺少分段证据','相邻时间点缺失，无法精确拆分这段等待。']
  }[k||'unknown']
  return describe('slow',copy[0],elapsedEvidence(t,k)||((max?'其中 '+timeLabel(max.ms)+' 位于「'+phaseName[k]+'」。':'')+copy[1]),max?.at,'停声至'+endLabel+'超过 '+timeLabel(threshold))
 }
 if(t.cut)return describe('interrupted','旧答遇到插话',num(t.oldTailMs)?'接听侧旧声在用户开口后继续了 '+timeLabel(t.oldTailMs)+'。':'已记录暂停、让话或清队，请区分它们与实际停声。',when(es,'barge','floor_taken','queue_cleared','playback_paused'))
 if(!checked)return describe('unheard','中控已发出正文','有发送回执，接听端没有对应的实收证据。'+(num(t.wait)?'这里按近端停声到正文发出计时。':'缺少同一时钟上的近端停声，等待不统计。'),t.sentAt)
 return describe('ok',t.truncated?'已收到正文，录音尾部仍有声':'已确认正文起声',t.truncated?'观察窗口结束时仍有声音，无法确认整句是否完整送达。':'可以对照转写和双轨音频检查回答内容。起声时间不能代表回答质量。',t.replyAt)
}

export function analyze(raw,threshold=defaultSlow){
 const events=(raw.events||[]).filter(e=>num(e.at)&&e.at>=0&&typeof e.kind==='string').map((e,index)=>({...e,index,observedAt:e.at,
   at:e.kind==='last_voice'&&num(e.data?.speechEndAt)?e.data.speechEndAt:e.at})).sort((a,b)=>a.at-b.at)
 const capture=raw.capture
 if(raw.source==='check'&&capture){
  const turn=first(events,'commit')?.turn||1
  for(const [kind,at] of [['caller_start',capture.startAt],['caller_end',capture.endAt],['received_content',capture.replyAt],['received_ack',capture.ackAt]]){
   if(num(at))events.push({kind,turn,at,index:events.length,data:{source:'check_capture'}})
  }
  events.sort((a,b)=>a.at-b.at)
 }
 const c={...raw,events}
 const flow=playbookMarkers(events)
 if(flow){
   c.playbook=flow
   c.subject='剧本 '+flow.book+' v'+flow.version
 }
 const bases=flow?.turns.length?flow.turns:raw.turns?.length?raw.turns:fromMarkers(c,events)
 c.turns=bases.map(item=>{
  const es=events.filter(e=>e.turn===item.turn)
  const sentAt=when(es,'first_sent'),audioAt=when(es,'tts_audio')
  const deliveredAt=item.replyAt??(first(es,'silent')?null:sentAt??when(es,'first_content'))
  const measure=num(item.replyAt)?'heard':num(deliveredAt)?'sent':'none'
  const wait=delta(deliveredAt,item.endAt)
  const cut=item.overlap===true||!!first(es,'barge','floor_taken','queue_cleared','ack_cut')
  const t={...item,events:es,sentAt,audioAt,deliveredAt,measure,wait,cut,ackSentAt:when(es,'ack_sent'),
   slow:num(wait)&&wait>threshold&&!item.backchannel,early:num(deliveredAt)&&num(item.endAt)&&deliveredAt<item.endAt}
  t.parts=parts(t)
  t.dominant=t.parts.reduce((a,v)=>!a||v.ms>a.ms?v:a,null)
  return t
 })
 c.turns.forEach((t,i)=>{t.issue=explain(t,c,c.turns[i+1],threshold);t.priority=severity[t.issue.type]||0})
 const pick=[...c.turns].sort((a,b)=>b.priority-a.priority|| (b.wait??-1)-(a.wait??-1))[0]
 c.focus=pick?.turn??0
 c.issue=pick?.issue??{type:'billing',headline:'只有模型用量记录',detail:'这通电话发生在链路采集之前或未保存追踪。费用结算无法证明是否回答，不能据此计算通话时长或用户等待。',at:0}
 c.slow=c.turns.some(t=>t.slow)
 c.missing=c.turns.some(t=>noReplyTypes.has(t.issue.type))
 c.cut=c.turns.some(t=>t.cut||t.issue.type==='interrupted')
 c.wait=pick?.wait??null
 c.peek=pick
 c.subject=c.subject||c.turns.find(t=>t.question)?.question|| (c.source==='ledger'?'历史模型请求':'未记录有效转写')
 c.transcript=c.turns.flatMap(t=>[t.question,t.answer,t.heardText]).filter(Boolean).join(' ')
 c.search=[c.id,c.model,c.release,c.batch,c.scenario,c.subject,c.transcript,c.issue.headline,c.issue.detail,statusTitle(c.issue.type)].filter(Boolean).join(' ').toLowerCase()
 return c
}

export function summarize(calls){
 const turns=calls.flatMap(c=>c.turns).filter(t=>!t.backchannel)
 const waits=turns.filter(t=>t.measure==='heard'&&num(t.wait)).map(t=>t.wait)
 const sent=turns.filter(t=>t.issue.type!=='silence').map(t=>delta(t.sentAt,t.endAt)).filter(num)
 return {calls:calls.length,turns:turns.length,waits,sent,median:quantile(waits),p90:quantile(waits,.9),sentMedian:quantile(sent),
  missing:calls.filter(c=>c.missing).length,slow:calls.filter(c=>c.slow).length,cut:calls.filter(c=>c.cut).length,
  actual:calls.reduce((n,c)=>n+(c.billing?.actualUsd||0),0),unknown:calls.reduce((n,c)=>n+(c.billing?.unknown||0),0)}
}
