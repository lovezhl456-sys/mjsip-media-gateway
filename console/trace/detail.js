import {num,timeLabel,modelName,costLabel,stamp,stages,first} from '../domain/events.js'
import {tone,phaseColor,phaseName} from '../domain/diagnosis.js'
import {esc,icon,flag,chooser,tool,sourceTag,stack,division,waitName,waitLabel,blankAnswer,dateTime,duration,shortId} from '../app/view.js'
import {baselineFor} from '../domain/explanation.js'
import {retestView} from './retest.js'
import {eventList,timeline} from './timeline.js'

export function breakdown(t,interactive=true){
 if(!t.parts.length){
   const facts=[['来电人停声',t.endAt],['正式提交',t.commitAt],['承接语',t.ackAt??t.ackSentAt],['合成就绪',t.audioAt],['正文发出',t.sentAt],['实收正文',t.replyAt]]
   return `<div class="milestones">${facts.map(([label,at])=>`<button ${interactive&&num(at)?'data-at="'+at+'"':'disabled'}>${label}<b>${stamp(at)}</b></button>`).join('')}</div>`
 }
 return `<div class="breakdown">${stack(t.parts,null,interactive)}<div class="components">${t.parts.map(p=>`<button ${interactive?'data-at="'+p.at+'"':'disabled'} title="${esc(p.label)} · ${stamp(p.at)} 到 ${stamp(p.to)}"><i class="dot" style="color:${phaseColor[p.key]}"></i>${phaseName[p.key]} <strong>${timeLabel(p.ms)}</strong></button>`).join('')}</div></div>`
}
export function verdict(c,t,s){
 const pair=baselineFor(s,c,t)
 const i=t.issue
 const where=t.measure==='heard'?'实收正文':t.measure==='sent'?'Java 发出':'未测得正文等待'
 const note=c.source==='daily'?'Java 近端计时 · 无对端录音':t.measure==='heard'?'来电末声 → 正文实收':t.measure==='sent'?'来电末声 → Java 发出':'按已记录的事件排查'
 return `<section class="panel verdict ${tone(i.type)}">
  <div class="verdict-inner">
    <div class="why"><div class="diagnosis-heading">${flag(i.type)}<h2>${esc(i.headline)}</h2>
    <button class="text" data-action="locate">${icon('target',15)}定位证据</button></div>
    <p>${t.turn?'第 '+t.turn+' 轮 · ':''}${esc(i.detail)}</p></div>
    <div class="total-wait"><strong>${waitLabel(t)}</strong><span title="${where}">${note}</span></div>
    ${c.audio?tool('play-issue','play','从问题处复听','', '从问题处复听','primary'):''}
  </div>
  ${breakdown(t)}
  ${pair?`<a class="baseline" href="#compare/${pair.first}/${pair.second}?turn=${t.turn}">${icon('compare',15)}<b>与同题基线相比</b><span>${esc(pair.text)}</span>查看对比 ${icon('next',14)}</a>`:''}
 </section>`
}
function speaker(name,ico,text,sub,answer=false){
 return `<div class="speaker ${answer?'reply':''}"><div class="avatar">${icon(ico,15)}</div>
  <div><div class="who">${esc(name)}<small>${esc(sub)}</small></div>
  <p>${esc(text)}</p></div></div>`
}
function turnCard(t,selected){
 const extra=num(t.ackAt)||num(t.ackSentAt)
 const heardOnly=extra&&num(t.ackAt)&&!num(t.replyAt)&&!t.answer
 const heard=t.answerSource==='asr'
 const caller=t.questionSource==='scene'?'场景':t.questionSource==='script'?'合成脚本':'正式转写'
 const bot=t.answerSource==='receipt'?'发送回执':heard?(t.includesAck?'辅助转写 · 含承接语':'实收辅助转写'):t.answerSource==='sent'?'已发完整分句':t.answer?'参考文字':''
 const line=extra?`<div class="cue">${icon('wave',13)} 承接语 · ${num(t.ackAt)?'实收':'发出'} ${stamp(t.ackAt??t.ackSentAt)}${heardOnly&&t.heardText?'　'+esc(t.heardText):''}</div>`:''
 return `<button class="turn ${selected?'current':''}" data-turn-choice="${t.turn}" aria-pressed="${selected}">
   <div class="turn-head"><b>${t.turn?'第 '+t.turn+' 轮':'本通电话'}</b>${flag(t.issue.type)}<span class="grow"></span><small>${waitName(t)} ${waitLabel(t)}</small></div>
   ${speaker(t.questionSource==='scene'?'剧本':'来电人','person',t.question||'无正式转写',t.question?caller:'')}
   ${line}
   ${speaker('语音助手','bot',t.answer||blankAnswer(t),bot,true)}
   ${t.truncated?'<div class="warning-text">录音结束时仍有声音，尾句可能不完整</div>':''}
   ${t.cut&&num(t.oldTailMs)?`<div class="warning-text">来电开口后旧声持续 ${timeLabel(t.oldTailMs)}</div>`:''}
 </button>`
}
export const transcript=(c,t)=>c.turns.map(item=>turnCard(item,item===t)).join('')
export function bill(c){
 const b=c.billing
 return b?`${division('模型请求',b.requests+' 次')}${division('输入 / 输出令牌',(b.inputTokens??'—')+' / '+(b.outputTokens??'—'))}
  ${division('实际结算',costLabel(b.actualUsd))}${division('未结算占额',costLabel(b.heldUsd))}
  ${b.unknown?`<p class="warning-text">${b.unknown} 笔用量待确认，未算入实付。</p>`:''}`:'<p class="muted">未关联计费记录</p>'
}
function metadata(c,s){
 const media=first(c.events,'media_summary')?.data
 return `<section class="panel pad metadata"><div class="panel-title"><h2>通话信息</h2>${sourceTag(c)}</div>
  ${division(c.source==='ledger'?'首次申请':'来电时间',dateTime(c.startedAt,true))}
  ${division('通话 ID',c.id)}
  ${c.source==='daily'||c.source==='check'||c.status==='live'?`<a class="text" href="#control?call=${encodeURIComponent(c.id)}">转接与信令 ${icon('arrow',15)}</a>`:''}
  ${division('回答模型',modelName(c))}
  ${division('版本',c.release||'—')}
  ${c.codec?division('编码',c.codec):''}
  ${c.batch?division('批次',c.batch):''}
  ${c.source!=='ledger'?division('通话时长',duration(c.durationMs)):''}
  ${division('录音证据',c.audio?'双轨 · 合成':'无录音')}
  ${num(c.capture?.rtpPackets)?division('自检接收包',c.capture.rtpPackets):''}
  ${num(c.capture?.rtpGap??c.evidence?.rtpGap)?division('接收序号缺口',c.capture?.rtpGap??c.evidence?.rtpGap):''}
  ${media?Object.entries(media).map(([key,value])=>division(({rtpReceived:'上行 RTP 收包',uplinkFrames:'上行帧数',uplinkRejected:'上行拒收帧',modelFramesQueued:'下行入队帧',modelFramesRejected:'下行拒收帧'})[key]||key,value)).join(''):''}
  <div class="divider"></div>${bill(c)}${retestView(c)}
  ${s.notes[c.id]?.note?`<div class="divider"></div><h3>本机复核备注</h3><div class="note-text">${esc(s.notes[c.id].note)}</div>`:''}
 </section>`
}
export function toolbar(c,s,near,t=c.peek){
 const tag=s.notes[c.id]
 const pair=c.matchKey&&s.calls.some(row=>row.matchKey===c.matchKey&&row.id!==c.id)
 const base=pair&&baselineFor(s,c,t)
 return `<div class="heading detail-head">
   <div class="flex">${tool('back','back','返回记录')}<h1>单通诊断</h1>${sourceTag(c)}<span class="detail-stamp">${dateTime(c.startedAt,true)} · ${esc(shortId(c))}</span></div>
   <div class="actions">
   ${pair?`<a class="btn" href="#compare/${base?base.first+'/'+base.second:esc(c.id)}?turn=${t.turn}">${icon('compare')}同题对比</a>`:''}
   ${tool('star','star',tag?.star?'取消标记':'标记通话',`data-id="${c.id}" aria-pressed="${!!tag?.star}"`,'','star')}
   ${tool('note','note','复核备注','', '备注',tag?.note?'selected':'')}
   ${tool('copy','link','复制本轮链接')}
   ${tool('export','export','导出脱敏诊断')}
   ${tool('prev-call','prev','上一通',near[0]?'':'disabled')}
   ${tool('next-call','next','下一通',near[1]?'':'disabled')}
   </div></div>`
}
export function detailView(c,t,s,opt,near){
 const link=c.playbook?.run?`<aside class="notice">剧本 ${esc(c.playbook.book)} · v${c.playbook.version}　仅显示场景和发送凭据。
   ${c.status==='live'?'挂机后可查看运行记录。':`<a class="text" href="#playbooks?run=${esc(c.playbook.run)}">查看剧本轨迹 ${icon('arrow',15)}</a>`}</aside>`:''
 const header=`<div id="detail-bar">${toolbar(c,s,near,t)}</div>${link}`
 if(!t)return header+`<div class="ledger-layout">${metadata(c,s)}<div class="panel pad"><h2>${esc(c.issue.headline)}</h2><p>${esc(c.issue.detail)}</p></div></div>`
 const hint=c.dropped?`<aside class="notice warn">${icon('alert')} 本通有 ${c.dropped} 个事件未能保存，缺失证据请谨慎判读。</aside>`:c.status==='live'?'<aside class="notice">通话进行中，挂断后将自动补齐。<button class="text" data-action="refresh">刷新</button></aside>':''
 return header+hint+`<div id="verdict">${verdict(c,t,s)}</div>
 <div class="trace-layout">
  <div class="trace-left">
   <section class="panel conversation"><div class="panel-title"><h2>${c.playbook?'剧本播报':'历史对话'} <small>${c.turns.length} 轮</small></h2>
    <span>选择轮次查看链路</span></div>
    <div id="turns">${transcript(c,t)}</div>
   </section>
   <div id="metadata">${metadata(c,s)}</div>
  </div>
  <div class="trace-right">
   ${c.audio?'<section id="player" aria-label="双轨录音"></section>':
   '<div class="notice">'+icon('info')+(c.source==='daily'?'日常通话不录音。':'本通未关联录音。')+'以下按 Java 事件计时，发出后对端是否收到无法核实。</div>'}
   ${c.source==='check'&&c.capture?.heardText?`<div class="check-heard"><div><b>实收辅助转写</b> ${esc(c.capture.heardText)}</div>
    ${num(c.capture.ackAt)&&!num(c.capture.replyAt)?'<p>先收到承接语，未单独定位正文起点。上方按 Java 发出首帧计时。辅助转写可能包含未发完的分句。</p>':''}</div>`:''}
   <section class="panel pad waterfall" id="timeline">${timeline(c,t,opt.whole,opt.active)}</section>
   <section class="panel pad events" id="evidence">
    <div class="panel-title"><h2>事件明细</h2>${chooser('stage',[['','全部环节'],['bad','仅异常'],...stages],opt.stage,'筛选事件')}</div>
    <div class="event-body" id="events">${eventList(c,t,opt)}</div>
   </section>
  </div>
 </div>`
}
