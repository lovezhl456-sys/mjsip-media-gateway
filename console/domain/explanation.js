import {num,timeLabel,delta,when} from './events.js'

// 直接用观察到的时间分界解释关键等待。不能把异步生成、计费和音频队列简单相加。
export function elapsedEvidence(t,part){
 const es=t.events
 const eot=when(es,'turn_end'),request=when(es,'tts_request')
 const output=when(es,'llm_first','fixture_write')
 const phrase=when(es,'first_clause')
 const start=t.commitAt
 if(part==='prepare'&&num(start)&&num(output)&&num(request)){
   if(output<start)return '提交时已拿到首批文字。此后 '+timeLabel(request-start)+' 才请求合成，可核对分句和草稿授权。'
   if(output<=request){
     const after=delta(output,start),rest=delta(request,output)
     const fixed=es.some(e=>e.kind==='fixture_write')
     const prep=when(es,'model_request','fixture_request')
     const early=num(prep)&&prep<start?'请求比定稿早 '+timeLabel(start-prep)+' 发起。':''
     const tail=num(phrase)&&phrase>output+100&&phrase<=request?'其中等到首个获准分句用了 '+timeLabel(phrase-output)+'。':''
     return early+'定稿后 '+timeLabel(after)+(fixed?' 收到固定回复':' 收到首批文字')+'，再过 '+timeLabel(rest)+' 请求合成。'+tail
   }
 }
 if(part==='confirm'&&num(eot)&&eot>=t.endAt&&eot<=t.commitAt){
   return '停声到判句末 '+timeLabel(eot-t.endAt)+'，判句末到正式提交 '+timeLabel(t.commitAt-eot)+'。'
 }
 if(part==='send'&&num(t.ackEndAt)&&num(t.audioAt)&&t.ackEndAt>t.audioAt&&t.ackEndAt<=t.deliveredAt){
   return '音频就绪后承接语仍持续 '+timeLabel(t.ackEndAt-t.audioAt)+'，可核对播放许可和排队。'
 }
 if(part==='synth'){
   const job=es.find(e=>e.kind==='tts_timing'&&e.at<=t.audioAt+20)
   if(num(job?.data?.queue_us)&&num(job?.data?.run_us)){
      return '第一条合成记录显示排队 '+timeLabel(job.data.queue_us/1000)+'，本机调用 '+timeLabel(job.data.run_us/1000)+'。预合成可能与文字生成重叠。'
   }
 }
 return ''
}
export function pairedText(a,b){
 if(!a||!b||a.measure!==b.measure||!num(a.wait)||!num(b.wait))return ''
 const diff=b.wait-a.wait
 const signed=(v,before,after)=>Math.round(v)===0?'持平':(v<0?before:after)+timeLabel(Math.abs(v))
 const first=delta(a.commitAt,a.endAt),second=delta(b.commitAt,b.endAt)
 const intro=(a.measure==='heard'?'实收正文':'Java 发出')+signed(diff,'早 ','晚 ')
 if(!num(first)||!num(second))return intro+'，缺少一致的提交时间。'
 return intro+'。停声到提交'+signed(second-first,'缩短 ','增加 ')+'，提交到正文'+signed(diff-(second-first),'缩短 ','增加 ')+'。'
}
export function baselineFor(s,c,t){
 if(!c.matchKey||c.variant==='baseline')return null
 const base=s.calls.find(o=>o.id!==c.id&&o.matchKey===c.matchKey&&o.variant==='baseline')
 if(!base)return null
 const first=base.turns.find(i=>i.turn===t.turn)
 const text=pairedText(first,t)
 return text?{first:base.id,second:c.id,turn:t.turn,text}:null
}
