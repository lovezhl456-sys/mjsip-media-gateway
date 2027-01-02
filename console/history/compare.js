import {num,timeLabel,delta,modelName} from '../domain/events.js'
import {phaseName} from '../domain/diagnosis.js'
import {esc,chooser,sourceTag,tool,icon,flag,callLink,empty,blankAnswer,waitName,waitLabel,dateTime} from '../app/view.js'
import {pairedText} from '../domain/explanation.js'
import {breakdown} from '../trace/detail.js'
export const policies={
 measuredEnd:'按静音时长确认',confirmedEnd:'句末确认',tailCheck:'尾音复核',dynamicEnd:'动态判轮',
 previewHead:'首段预合成',trimFirst:'前导静音处理',responsivePause:'打断预停播',bargeGuard:'打断保护',
 ten:'TEN 判轮',tenShadow:'TEN 对照',tenGuard:'TEN 未完句保护',
 dualTurn:'识别与 ATD 并行',asrOnly:'独立识别判轮',idleCatchUp:'上行积压恢复',firstQuestion:'首问准备',focusAfterAudio:'打断后聚焦',contextFocus:'新问题优先',localAck:'本地承接语',compactAnswer:'简短回答'
}
export const flagList=flags=>(flags||[]).map(k=>`<span>${esc(policies[k]||k)}</span>`).join('')||'未记录'
function score(group){
 const count=group.filter(c=>num(c.turns[0]?.wait)&&c.turns[0]?.measure==='heard').length
 return Number(group.some(c=>c.variant==='baseline'))*10+Number(count===group.length)*5+count
}
export function matched(calls){
 const groups=new Map()
 for (const c of calls){
   if(!c.matchKey||c.source!=='archive')continue
   if(!groups.has(c.matchKey))groups.set(c.matchKey,[])
   groups.get(c.matchKey).push(c)
 }
 return [...groups.values()].filter(group=>group.length>=2).map(group=>group.sort((a,b)=>a.startedAt-b.startedAt))
   .sort((a,b)=>score(b)-score(a))
}
export function comparison(calls,id,rightId,turn=1){
 const sets=matched(calls)
 const choices=sets.find(g=>g.some(c=>c.id===id))||sets[0]
 if(!choices)return null
 const left=choices.find(c=>c.id===id)??choices.find(c=>c.variant==='baseline')??choices[0]
 const right=choices.find(c=>c.id===rightId&&c!==left)??choices.findLast(c=>c!==left)
 const numbers=left.turns.map(t=>t.turn).filter(i=>right.turns.some(t=>t.turn===i))
 const which=numbers.includes(turn)?turn:numbers[0]
 const l=left.turns.find(t=>t.turn===which),r=right.turns.find(t=>t.turn===which)
 return {left,right,l,r,sets,choices,numbers,which}
}
export function difference(a,b) {
 if(!num(a)||!num(b))return '<span class="muted">不可比</span>'
 const ms=Math.round(b-a)
 return `<strong class="${ms<0?'green':ms>0?'amber':'muted'}">${ms<0?'减少 ':ms>0?'增加 ':''}${timeLabel(Math.abs(ms))}</strong>`
}
function side(name,c,t,items){
 const pick=chooser(name,items.map(it=>[it.id,(it.variant==='baseline'?'基线 · ':'')+it.batch+' / '+it.arm]),c.id,name==='left'?'左侧通话':'右侧通话')
 return `<section class="panel pad compare-side"><div class="panel-title"><div class="flex">${sourceTag(c)}${pick}</div><a href="${callLink(c,t.turn)}" class="text">查看链路 ${icon('next',15)}</a></div>
  <div class="meta-line">${dateTime(c.startedAt)} · ${esc(modelName(c))} · ${esc(c.codec)} · ${esc(c.release?.slice(0,10))}</div>
  <div class="compare-result"><div><h2>${waitLabel(t)} <small>${waitName(t)}</small></h2>${flag(t.issue.type)}</div><p>${esc(t.issue.headline)}</p></div>
  ${breakdown(t,false)}
  <div class="answer-box"><small>${t.answerSource==='asr'?'助手实收辅助转写':'助手回答'}${t.includesAck?' · 含承接语':''}</small><p>${esc(t.answer||blankAnswer(t))}</p></div>
  <div class="pills">${flagList(c.flags)}</div></section>`
}
function rows(l,r){
 const part=(t,k)=>t.parts.find(p=>p.key===k)?.ms
 const metrics=[
   {label:'停声至正文',read:t=>t.wait},
   {label:'停声至承接语',read:t=>delta(t.ackAt,t.endAt)},
   ...Object.entries(phaseName).map(([key,label])=>({label,read:t=>part(t,key)})),
   {label:'打断后旧声延续',read:t=>t.oldTailMs}
 ]
 return metrics.map(({label,read})=>{
   const a=read(l),b=read(r)
   if(!num(a)&&!num(b))return ''
   const comparable=l.measure===r.measure||['打断后旧声延续','停声至承接语'].includes(label)
   return `<div class="diff-row"><span>${label}</span><span>${timeLabel(a)}</span><span>${timeLabel(b)}</span>${difference(a,comparable?b:null)}</div>`
 }).join('')
}
export function compareView(pair){
 if(!pair)return empty('没有同条件通话','有相同输入、模型和回放条件的记录后才可比对。')
 const {sets,choices,left,right,l,r,numbers,which}=pair
 if(!l||!r)return empty('两通没有可对齐轮次','仅比较同一轮号。')
 return `<div class="heading"><div><h1>同题对比</h1><p>${sets.length} 组可对照的合成通话 · 同一输入、偏移、编码、模型与回放条件</p></div>
  <div class="actions">
  ${chooser('group',sets.map(g=>[g[0].id,g[0].scenario+' · '+g[0].subject.slice(0,18)+'　('+g.length+')']),choices[0].id,'选择同题组')}
  ${chooser('which',numbers.map(i=>[i,'第 '+i+' 轮']),which,'选择对比轮次')}
  ${tool('swap','compare','交换左右记录')}</div></div>
  <div class="panel pad compare-question">${icon('person',18)} <strong>${esc(l.question||left.subject)}</strong><span>右侧相对左侧　${difference(l.wait,l.measure===r.measure?r.wait:null)}</span></div>
  <div class="columns">${side('left',left,l,choices)}${side('right',right,r,choices.filter(c=>c!==left))}</div>
  <section class="panel pad diff"><div class="panel-title"><h2>分段差异</h2><span>${esc(pairedText(l,r)||'未观测环节保留空值，未达到同一终点时不计算差值。')}</span></div>
   <div class="diff-row"><span>指标</span><span>左侧</span><span>右侧</span><span>右侧变化</span></div>${rows(l,r)}</section>
  <footer class="table-footer">仅描述这两通的差异。模型波动与多个开关同时变化时，不能据此判断单项策略收益。</footer>`
}
