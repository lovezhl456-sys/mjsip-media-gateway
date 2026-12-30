import {icon,esc} from '../app/view.js'
import {num,timeLabel} from '../domain/events.js'
import {summarize} from '../domain/diagnosis.js'

function spark(values,mode,title){
 if(!values.length)return ''
 const data=values.slice(-18)
 const max=Math.max(...data,1)
 const coords=data.map((v,i)=>[3+i*110/Math.max(1,data.length-1),33-28*v/max])
 const dots=coords.map(x=>x.map(Math.round).join(','))
 const line='M'+dots.join(' L')
 const end=coords.at(-1)
 return `<svg viewBox="0 0 116 40" aria-label="${esc(title)}" role="img"><title>${esc(title)}</title>
  ${mode==='line'?`<path d="${line} L${end[0]} 37 H3Z" opacity=".1" fill="currentColor"/><path d="${line}" fill="none" stroke="currentColor" stroke-linejoin="round" stroke-width="2"/><circle cx="${end[0]}" cy="${end[1]}" r="2.7" fill="currentColor"/>`:
  coords.map(([x,y],i)=>`<rect x="${x-2.2}" y="${data[i]?y:34}" width="4.4" height="${data[i]?36-y:2}" opacity="${data[i]?(.48+.52*data[i]/max):.17}" rx="1.8" fill="currentColor"/>`).join('')}
 </svg>`
}
function card([action,ico,label,value,note,unit,color,chart,hint]){
 return `<button class="metric ${color}" data-action="${action}" title="${esc(hint)}">
  <span class="metric-name"><span>${icon(ico,16)}</span>${label}</span>
  <span class="metric-value">${esc(value)} <small>${esc(unit)}</small></span>
  <span class="metric-note">${esc(note)}</span>${chart}</button>`
}
export function metrics(calls,limit,ledger=false){
 const stats=summarize(calls)
 const asc=calls.slice().reverse()
 if(ledger){
  const req=calls.reduce((n,c)=>n+(c.billing?.requests||0),0)
  return `<aside class="notice">${icon('info')}<div><b>仅有 ${calls.length} 通的计费记录</b>　${req} 次请求，已结算 $${stats.actual.toFixed(6)}，${stats.unknown} 笔费用待核。时间为首次申请时间，账本无法还原对话、实际接听或等待。</div></aside>`
 }
 const daily=calls.filter(c=>c.source==='daily').length
 const checks=calls.filter(c=>c.source==='check').length
 const received=stats.waits.length>0||!stats.sent.length
 const n=received?stats.waits.length:stats.sent.length
 const med=received?stats.median:stats.sentMedian
 const unit=num(med)?med>=1000?'秒':'毫秒':''
 const matching=(received?stats.waits:stats.sent).slice().reverse()
 const ratio=val=>calls.length?(100*val/calls.length).toFixed(1)+'%':'—'
 return `<section class="metrics">${[
 ['subset-all','calls','追踪通话',stats.calls,`日常 ${daily} · 自检 ${checks} · 合成 ${calls.length-daily-checks}`,'通','indigo',spark(asc.map(c=>c.turns.length),'bar','最近 18 通的轮次数'),'按所选时间和来源统计，点击显示全部'],
 ['analysis','time',received?'正文等待 P50':'发出等待 P50',num(med)?(med>=1000?(med/1000).toFixed(2):Math.round(med)):'—',received?`实收 ${n} 轮 · P90 ${timeLabel(stats.p90)}`:`发出 ${n} 轮 · 无实收样本`,unit,'aqua',spark(matching,'line','最近 18 个可测量轮次的等待时间'),'停声到正文，承接语独立计时。点击查看分布'],
 ['subset-slow','stopwatch','慢回答',stats.slow,'超过 '+timeLabel(limit)+' · '+ratio(stats.slow),'通','orange',spark(asc.map(c=>c.turns.filter(t=>t.slow).length),'bar','最近 18 通各自的慢回答轮数'),'按发出或实收分别计时，任一轮超出即纳入'],
 ['subset-missing','bubble','未获正文',stats.missing,'占所选通话 '+ratio(stats.missing),'通','rose',spark(asc.map(c=>c.missing?1:0),'bar','最近 18 通是否出现未获正文'),'包括空答、明确失败及缺正文证据，主动让话单列']
 ].map(card).join('')}</section>`
}
