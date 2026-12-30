import {stages,eventMeta,when,num,stamp,timeLabel,bad} from '../domain/events.js'
import {factsView} from './facts.js'
import {esc,icon} from '../app/view.js'

export function bounds(c,t,whole){
 const events=whole?c.events:t.events
 let start=whole?0:Math.min(...[t.startAt,events[0]?.at,t.endAt,t.issue.at].filter(num))
 if(!Number.isFinite(start))start=0
 const end=Math.max(start+300,...[whole?c.durationMs:null,events.at(-1)?.at,t.endAt,t.replyEndAt,t.receivedEndAt,t.deliveredAt,t.issue.at].filter(num))
 return {from:Math.max(0,start-(whole?0:150)),to:end+80}
}
// 仅将同一轮内可证实的起止点连成区间。点事件单独可选，实时重叠不累计。
export function spans(t){
 const ranges=[]
 const es=t.events
 function add(stage,a,b,label){
   if(num(a)&&num(b)&&b>a)ranges.push({stage,a,b,label,turn:t.turn})
 }
 add('input',t.startAt,t.endAt,t.questionSource==='script'?'主叫发声':'识别窗口至末声')
 add('atd',t.endAt,t.commitAt,'句末至正式提交')
 add('asr',when(es,'asr_request'),when(es,'asr_final'),'最终转写')
 for (const e of es.filter(e=>e.kind==='model_request'||e.kind==='fixture_request')){
   const found=es.find(v=>v.at>=e.at&&['llm_first','fixture_write'].includes(v.kind)&&(!e.data?.request||e.data.request===v.data?.request))
   add('llm',e.at,found?.at,e.kind==='fixture_request'?'固定回复等待':'请求至首批文字')
 }
 add('tts',when(es,'tts_request'),t.audioAt,'合成请求至音频就绪')
 add('cue',t.ackAt??t.ackSentAt,t.ackEndAt??when(es,'ack_end','ack_cut'),'承接语')
 add('play',t.replyAt??t.sentAt,t.replyEndAt??when(es,'reply_done','utt_end'),'正文区间')
 add('end',t.startAt,t.oldStopAt,'打断后的旧声')
 return ranges
}
export function closeEvent(events,at,stage){
 const options=stage?events.filter(e=>eventMeta(e.kind).stage===stage):events
 return options.reduce((prev,e)=>!prev||Math.abs(e.at-at)<Math.abs(prev.at-at)?e:prev,null)
}
function lane(info,events,spans,x,active) {
 const [code,label,color]=info
 const points=events.filter(e=>eventMeta(e.kind).stage===code)
 const ranges=spans.filter(s=>s.stage===code)
 if(!points.length&&!ranges.length)return ''
 return `<div class="lane" style="--lane:${color}">
   <button data-stage="${code}" class="lane-label"><i></i>${label}</button>
   <div class="rail">${ranges.map(r=>{
     const hint=(r.turn?'第 '+r.turn+' 轮 · ':'')+r.label+' · '+timeLabel(r.b-r.a)
     const width=x(r.b)-x(r.a)
     return `<button class="span-bar" data-at="${r.a}" data-lane="${code}" style="left:${x(r.a)}%;width:${width}%" title="${esc(hint)}" aria-label="${esc(hint)}">${width>11?timeLabel(r.b-r.a):''}</button>`
   }).join('')}
   ${points.map((e,i)=>{
    const name=eventMeta(e.kind).name
    const tip=stamp(e.at)+' · '+name
    return `<button class="event-pin ${bad(e)?'anomaly':''} ${e.index===active?'chosen':''}" data-event="${e.index}" title="${esc(tip)}" aria-label="${esc(tip)}" style="left:${x(e.at)}%;--depth:${i%3}"></button>`
   }).join('')}</div></div>`
}
// VAD 经常先于识别窗口建立。按整通配对后裁切，不能把未闭合区间补成一次完整发言。
export function voiceSpans(events,from,to) {
 const ranges=[]
 let start=null
 for(const e of events) {
   if(e.kind==='vad_start') start=e
   if(e.kind!=='vad_end'||!start)continue
   const begin=start.at-(start.data?.lagMs??0), end=e.at-(e.data?.lagMs??0)
   const a=Math.max(from,begin),b=Math.min(to,end)
   if(b>a)ranges.push({stage:'vad',a,b,label:'上行人声',turn:start.turn||e.turn||0})
   start=null
 }
 return ranges
}
export function timeline(c,t,whole,active){
 const {from,to}=bounds(c,t,whole)
 const x=ms=>Math.max(0,Math.min(100,100*(ms-from)/(to-from)))
 const events=whole?c.events:t.events
 const ranges=(whole?c.turns:[t]).flatMap(spans)
 ranges.push(...voiceSpans(c.events,from,to))
 const axis=Array.from({length:6},(_,i)=>((from+(to-from)*i/5)/1000).toFixed(2)+'s')
 return `<div class="water-head"><div class="flex"><h2>全链路时序</h2><span class="subtle">${events.length} 个事件${events.some(e=>e.data?.source==='check_capture')?' · 含 '+events.filter(e=>e.data?.source==='check_capture').length+' 个自检音轨标记':''}</span></div>
  <div class="segment"><button data-zoom="turn" class="${whole?'':'active'}">本轮</button><button data-zoom="whole" class="${whole?'active':''}">全通</button></div></div>
  <div class="water" data-from="${from}" data-to="${to}">
   <div class="axis">${axis.map(v=>`<span>${v}</span>`).join('')}</div>
   ${stages.map(item=>lane(item,events,ranges,x,active)).join('')}
   <div class="hairgrid"><b id="playhead" style="left:${x(t.issue.at)}%"></b></div>
  </div>
  <div class="water-foot">${icon('info',14)} 横条显示实际区间，点位可查看事件，重叠时间不相加。</div>${factsView(c,t)}`
}

const fieldNames={
 afterMs:'承接语阈值',quietMs:'已静音',reason:'原因',durationMs:'时长',firstMs:'首批文字',callbackAt:'回调到达',speechEndAt:'末声',lagMs:'事件确认滞后',
 lag_ms:'回调延迟',endAt:'结束',cancelled:'请求已撤销',estimated:'估计值',source:'来源',stage:'阶段',request:'第几次请求',return_us:'回调等待',total_us:'整次调用',ok:'成功',warm:'预连接',warm_us:'预连接耗时',reserve_us:'费用预占',settle_us:'费用结算',
 http_at_us:'入队到发送',first_at_us:'入队到首批文字',upstream_reused:'复用上游连接',reused:'复用网关连接',
 rtpReceived:'RTP 收包',uplinkFrames:'上行帧',uplinkRejected:'上行拒收',modelFramesQueued:'下行入队',modelFramesRejected:'下行拒收',priorTurn:'上一轮',via:'方式',
 requestNo:'通内请求号',generation:'播放代次',contextVersion:'上下文版本',revision:'配置版本',result:'结果',textSource:'文字来源',confirmed:'已确认',status:'状态',queue_us:'排队',run_us:'计算',
 rtpPackets:'收包数',rejected:'拒收',backchannel:'附和',draft:'草稿',inputTokens:'输入令牌',outputTokens:'输出令牌'
}
function field([key,v]){
 const txt=key==='warm'&&num(v)?(['未预连','成功','未成功'][v]||'未知'):['reused','upstream_reused','draft'].includes(key)&&num(v)?(v?'是':'否'):v==null?'—':typeof v==='boolean'?(v?'是':'否'):num(v)&&key.endsWith('_us')?(v/1000).toFixed(2)+' ms':num(v)&&/(?:Ms|At|_ms)$/.test(key)?Math.round(v)+' ms':String(v)
 return `<div title="${esc(key)}"><dt>${esc(fieldNames[key]||key)}</dt><dd>${esc(txt)}</dd></div>`
}
export function inspector(e,t){
 if(!e)return '<div class="muted">没有符合条件的事件。</div>'
 const meta=eventMeta(e.kind)
 const relative=num(t.endAt)&&t.turn===e.turn?e.at-t.endAt:null
 const fields=Object.entries(e.data||{})
 if(num(e.position))fields.unshift(['媒体位置',e.position+' ms'])
 if(num(e.observedAt)&&e.at!==e.observedAt&&!e.data?.callbackAt)fields.push(['回调到达',stamp(e.observedAt)])
 return `<div class="inspector-title"><strong>${esc(meta.name)}</strong><code>${esc(e.kind)}</code></div>
   <p class="muted">${e.turn?'第 '+e.turn+' 轮':'通话级'} · ${stamp(e.at)}${num(relative)?' · 停声'+(relative<0?'前':'后')+' '+timeLabel(Math.abs(relative)):''}</p>
   ${e.text?`<p class="quote">${esc(e.text)}</p>`:''}
   ${fields.length?`<dl>${fields.map(field).join('')}</dl>`:'<p class="muted">该事件仅记录时间和发生顺序。</p>'}`
}
export function eventList(c,t,opt){
 const es=(opt.whole?c.events:t.events).filter(e=>opt.stage==='bad'?bad(e):!opt.stage||eventMeta(e.kind).stage===opt.stage)
 const current=es.find(e=>e.index===opt.active)??es[0]
 return `<div class="events-list">${es.map(e=>{
  const meta=eventMeta(e.kind)
  const [,,color]=stages.find(stage=>stage[0]===meta.stage)
  return `<button data-event="${e.index}" class="event-row ${e===current?'active':''}">
   <time>${stamp(e.at)}</time><i class="dot" style="color:${color}"></i>
   <span>${esc(meta.name)}</span>${bad(e)?icon('alert',13):''}</button>`
 }).join('')||'<p class="muted">此范围没有匹配的事件。</p>'}</div>
 <div class="inspector">${inspector(current,t)}</div>`
}
export const nearestIssue=t=>{
 const exact=t.events.find(e=>['empty','silent','failed','empty_asr','reply_timeout'].includes(e.kind))
 return exact||closeEvent(t.events,t.issue.at)
}
