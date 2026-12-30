import {num,first,delta,timeLabel,stamp} from '../domain/events.js'
import {esc,icon} from '../app/view.js'

function timing(e,start,finish){
 const elapsed=delta(e?.data?.[finish],e?.data?.[start])
 return num(elapsed)?elapsed/1000:null
}
export function facts(c,t){
 const raw=[]
 const add=(label,value,event,note='')=>{
   if(event&&value!=null)raw.push({label,value,at:event.at,event:event.index,track:!event.turn&&!!t.turn,note})
 }
 const pick=(...keys)=>first(t.events,...keys)
 const between=(label,a,b,note='')=>{
    const ms=delta(b?.at,a?.at)
    if(num(ms))add(label,timeLabel(ms),b,note)
 }
 const part=(label,from,b,note='')=>between(label,{at:from},b,note)
 between('建立通话',first(c.events,'sip_invite'),first(c.events,'sip_answer'),'从收到来电到发送接听响应')
 const turnEnd=pick('turn_end'),commit=pick('commit')
 part('停声至判句末',t.endAt,turnEnd,'包含上行传输和判轮，不能视为纯模型计算')
 between('判句末至定稿',turnEnd,commit)
 const final=t.events.find(e=>e.kind==='asr_timing'&&e.data?.phase==='final')
 if(num(final?.data?.run_us))add('末次识别调用',timeLabel(final.data.run_us/1000),final,'本地调用含传输，可能与判轮重叠')
 const timer=t.events.find(e=>e.kind==='model_timing'&&!e.data?.cancelled)
 const modelMs=timer?.data?.firstMs??timing(timer,'http_at_us','first_at_us')
 if(num(modelMs))add('文字首批',timeLabel(modelMs),timer,timer.data.firstMs?'网关记录的首批输出间隔':'发起 HTTP 请求到首批文字，不含入队和预占')
 if(num(timer?.data?.upstream_reused))add('上游连接',timer.data.upstream_reused?'复用':'新建',timer,'复用仅说明本次连接状态')
 if(c.fixture)between('固定回复',pick('fixture_request'),pick('fixture_write'),'本机固定回复时序')
 const preview=pick('draft_audio_hit','draft_audio_join','draft_audio_miss')??pick('preview')
 if(preview){
   const key=preview.data?.result??preview.data?.reason??preview.kind.slice(12)
   add('预合成',({hit:'命中',join:'接续',miss:'未命中',running:'正在合成',ready:'就绪',queued:'排队中',unauthorized:'未获准',failed:'失败',text_changed:'定稿不同',no_clause:'未成句',cancelled:'已取消'})[key]||'见事件',preview)
 }
 const tts=pick('tts_timing')
 if(num(tts?.data?.queue_us))add('合成排队',timeLabel(tts.data.queue_us/1000),tts,'仅第一条合成计时，含任务调度开销')
 const query=pick('ack_query'),threshold=query?.data?.afterMs
 if(Number.isInteger(threshold)&&threshold>0&&threshold<=18000){
   add('承接语阈值',threshold+' ms',query,'本轮实际设置，从近端最后一次发声起算。需要等到正式提交后才能提示')
 }
 const cue=pick('received_ack')??pick('ack_sent')
 if(!cue){
   const skip=pick('ack_skip','ack_none','ack_late','ack_unavailable')
   const reason={ack_skip:'已取消',ack_none:'未选出可播提示',ack_late:'超过播放时限',ack_unavailable:'选择不可用'}
   if(skip)add('待播承接语',reason[skip.kind],skip,'这些事件没有产生接听端正式回答的实收证据')
 }
 part(cue?.kind==='received_ack'?'承接语实收':'承接语发出',t.endAt,cue,'从来电停声起计算，承接语与正式回答分别计时')
 const trim=pick('trim')
 if(num(trim?.data?.durationMs))add('前导静音裁剪',timeLabel(trim.data.durationMs),trim)
 if(num(t.oldTailMs))add('打断后旧声',timeLabel(t.oldTailMs),pick('old_stop'))
 between('发出到实收',pick('first_sent'),pick('received_content'),'包括音频自身前导静音和接收过程')
 return raw
}
export function factsView(c,t){
 const rows=facts(c,t)
 if(!rows.length)return ''
 return `<div class="facts"><div class="fact-heading">分段证据 <small>时间可能重叠，点选查看原始事件</small></div>
  <div>${rows.map(r=>`<button data-evidence="${r.event}" title="${esc(r.note||stamp(r.at))}"><span>${r.label}</span><strong>${esc(r.value)}</strong>${icon('next',12)}</button>`).join('')}</div>
 </div>`
}
