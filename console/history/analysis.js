import {quantile,timeLabel} from '../domain/events.js'
import {summarize,phaseName,phaseColor,noReplyTypes,statusTitle} from '../domain/diagnosis.js'
import {tool,chooser,flag,esc,icon,callLink,empty,waitLabel,dateTime,sourceTag} from '../app/view.js'
import {filtered,sources,dates} from './filter.js'
import {alerts} from './table.js'

function percentile(items){
 return `<dl class="percentiles">${[.5,.9,.95].map(q=>`<div><dt>P${100*q}</dt><dd>${timeLabel(quantile(items,q))}</dd></div>`).join('')}</dl>`
}
function distribution(array,label){
 const edges=[0,1000,1500,2000,2500,3000,4000,Infinity]
 const buckets=edges.slice(0,-1).map((v,i)=>array.filter(x=>x>=v&&x<edges[i+1]).length)
 return `<section class="panel pad">
  <div class="panel-title"><h2>停声至${label}</h2><span>${array.length} 轮 · 秒</span></div>
  ${array.length?percentile(array)+`<div class="histogram">${buckets.map((n,i)=>`<div><b>${n}</b><i style="height:${n/Math.max(1,...buckets)*95}px"></i><small>${['<1','1–1.5','1.5–2','2–2.5','2.5–3','3–4','≥4'][i]}</small></div>`).join('')}</div>`:
  empty('没有可测数据','仅在起点和终点均可核对时计算。')}
 </section>`
}
function bars(rows,label,total,attr){
 return `<section class="panel pad"><div class="panel-title"><h2>${label}</h2><span>${total} 轮 · 点选查看通话</span></div>
   ${total?rows.filter(r=>r.n).sort((a,b)=>b.n-a.n).map(r=>`<button class="stat-row" data-drill="${attr}" data-key="${r.id}">
     <span>${r.label}</span><i><b style="width:${100*r.n/total}%;background:${r.color}"></b></i><strong>${r.n}</strong>${icon('next',13)}</button>`).join(''):
    '<p class="muted">当前范围没有匹配的轮次。</p>'}</section>`
}
export function analysisView(s,f){
 const {base}=filtered(s,f)
 const stats=summarize(base)
 const turns=base.flatMap(c=>c.turns)
 const slow=turns.filter(t=>t.slow)
 const issues=turns.filter(t=>noReplyTypes.has(t.issue.type))
 const phase=Object.entries(phaseName).map(([id,label])=>({id,label,n:slow.filter(t=>t.dominant?.key===id).length,color:phaseColor[id]}))
 const types=[...noReplyTypes].map(id=>({id,label:statusTitle(id),n:issues.filter(t=>t.issue.type===id).length,color:'var(--rose)'}))
 const focus=base.flatMap(c=>c.turns.map(t=>({c,t}))).filter(({t})=>noReplyTypes.has(t.issue.type)||t.slow||t.issue.type==='ack').sort((a,b)=>b.t.priority-a.t.priority||b.t.wait-a.t.wait).slice(0,8)
 return `<div class="heading">
  <div><h1>诊断分析</h1><p>${base.length} 通 · ${turns.length} 轮 · 慢回答筛查线 ${timeLabel(s.threshold)} · 分位数按非附和轮次计算</p></div>
  <div class="actions">${chooser('source',sources.filter(([k])=>k!=='ledger'),f.source,'通话来源')}
  ${chooser('date',dates,f.date,'通话日期','calendar')}
  ${tool('refresh','refresh','刷新记录')}
  <button class="btn" data-action="reset">清空筛选</button></div></div>
  ${alerts(s)}
  <div class="columns">
   ${distribution(stats.waits,'实收正文')}
   ${distribution(stats.sent,'Java 首帧发出')}
   ${bars(phase,'慢回答中耗时最长的环节',slow.length,'phase')}
   ${bars(types,'未获正文的原因',issues.length,'kind')}
  </div>
  <section class="panel pad focus-panel"><div class="panel-title"><h2>优先复核</h2><span>按异常类型、等待时长排序 · 最多显示 8 轮</span></div>
   ${focus.map(({c,t})=>`<a class="focus-row" href="${callLink(c,t.turn)}"><span>${dateTime(c.startedAt)}</span>${sourceTag(c)}
    <strong>${esc(t.question||c.subject)}</strong>${flag(t.issue.type)}<span>${esc(t.issue.headline)}</span><span>${waitLabel(t)}</span>${icon('next')}</a>`).join('')||'<p class="muted">暂无需要优先复核的轮次。</p>'}
  </section>
  <footer class="table-footer">同一轮同时有发出和实收证据时，各计入对应分布一次。两张图样本可能不同，分位数之差不能代表网络延迟。点选诊断柱条可回到对应历史记录。</footer>`
}
