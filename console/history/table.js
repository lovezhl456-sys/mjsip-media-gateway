import {timeLabel,modelName,costLabel,num} from '../domain/events.js'
import {phaseName,statusTitle,slowLimits} from '../domain/diagnosis.js'
import {esc,dateTime,duration,flag,icon,shortId,sourceTag,tool,chooser,stack,legend,callLink,empty,waitName,waitLabel,mark,blankAnswer,clock} from '../app/view.js'
import {metrics} from './metrics.js'
import {summaryLine} from '../app/status-line.js'
import {filtered,subsets,sources,dates,sorters} from './filter.js'

function row(c,t,s,f,max){
 const tag=s.notes[c.id]
 const issue=t?.issue??c.issue
 const ledger=c.source==='ledger'
 const main=t?.question||c.subject
 const detail=t?.answer||blankAnswer(t)
 const id=esc(c.id)
 const voice=t?.turn?`第 ${t.turn} 轮`:''
 const problem=issue.type==='slow'?phaseName[t?.dominant?.key]||'待核实':issue.type==='ack'?'新回答':t?.truncated?'尾部截断':''
 const label=c.status==='live'?'通话中':num(c.durationMs)?duration(c.durationMs):'—'
 return `<tr data-open="${id}" data-turn="${t?.turn||0}">
  <td class="center">${tool('star','star',tag?.star?'取消标记':'标记通话',`data-id="${id}" aria-pressed="${!!tag?.star}"`,'','plain star')}</td>
  <td><a href="${callLink(c,t?.turn)}" class="dt" title="${esc(dateTime(c.startedAt,true))}">${dateTime(c.startedAt)}</a><div class="row-sub mono" title="${id}">${esc(shortId(c))}</div></td>
  <td>${sourceTag(c)}<div class="row-sub">${esc(c.codec||'—')}${c.audio?icon('head',13):''}</div></td>
  <td class="transcript">${ledger?`<b>${esc(modelName(c))}</b><div class="row-sub">${c.billing?.requests??0} 次请求 · ${costLabel(c.billing?.actualUsd)}</div>`:`
   <div class="utterance" title="${esc(main)}">${icon('person',14)}<span>${mark(main,f.query)}</span></div>
   <div class="utterance answer" title="${esc(detail)}">${icon('bot',14)}<span>${mark(detail,f.query)}</span></div>`}
  </td>
  <td>${label}<div class="row-sub">${c.turns.length?c.turns.length+' 轮':'—'}</div></td>
  <td class="wait">${num(t?.wait)?`<div><b>${waitLabel(t)}</b> <small>${waitName(t)} · ${voice}</small></div>${stack(t.parts,max)}`:`<span class="muted">${waitLabel(t)}</span>${voice?`<div class="row-sub">${voice}</div>`:''}`}</td>
  <td title="${esc(issue.headline)}">${flag(issue.type)}${problem?`<div class="row-sub">${problem}</div>`:''}</td>
  <td class="go">${tag?.note?icon('note',14):''}${icon('next',16)}</td></tr>`
}
function advancedCount(f){
 return ['codec','audio','model','release','kind','phase','scale'].filter(k=>f[k]).length
}
export function advanced(s,f){
 const values=fn=>[...new Set(s.calls.map(fn).filter(Boolean))].sort()
 return `<form id="filters" class="fields">
   <label>慢回答筛查线${chooser('threshold',slowLimits.map(ms=>[ms,timeLabel(ms)]),s.threshold,'慢回答筛查线')}</label>
   <label>录音证据${chooser('audio',[['','不限'],['yes','有录音'],['no','无录音']],f.audio,'录音证据')}</label>
   <label>诊断结果${chooser('kind',[['','不限'],...[...new Set(s.calls.flatMap(c=>c.turns.map(t=>t.issue.type)))].map(k=>[k,statusTitle(k)])],f.kind,'诊断结果')}</label>
   <label>等待最长的环节${chooser('phase',[['','不限'],...Object.entries(phaseName)],f.phase,'等待最长的环节')}</label>
   <label>计时终点${chooser('scale',[['','不限'],['heard','接收端实收'],['sent','Java 发出'],['none','无交付证据']],f.scale,'计时终点')}</label>
   <label>语音编码${chooser('codec',[['','全部编码'],...values(c=>c.codec)],f.codec,'语音编码')}</label>
   <label>回答模型${chooser('model',[['','全部模型'],...values(modelName)],f.model,'回答模型')}</label>
   <label>运行版本${chooser('release',[['','全部版本'],...values(c=>c.release)],f.release,'运行版本')}</label>
   <label>开始日期<input type="date" name="start" value="${esc(f.start)}"></label>
   <label>结束日期<input type="date" name="end" value="${esc(f.end)}"></label>
   <p class="span muted">筛查线仅用于在本浏览器定位慢回答，不影响电话参数或模型。任一轮超过筛查线就会入选。</p>
   <div class="actions span"><button class="btn" type="button" data-action="reset">清空筛选</button><button type="submit" class="btn primary">应用筛选</button></div></form>`
}
export function historyView(s,f){
 const {items,rows,base,groups,page,pages}=filtered(s,f)
 const ledger=f.source==='ledger'
 const max=Math.max(1000,...rows.map(r=>r.t?.wait??0))
 const filters=advancedCount(f)
 const more=s.total>s.offset
 const count=rows.length
 const noDaily=f.source==='daily'&&!s.calls.some(c=>c.source==='daily')
 const active=f.date==='custom'?[f.start||'起始',f.end||'至今'].join(' 至 '):''
 return `<div class="heading"><div><h1>通话记录</h1><p>${ledger?'9989 历史费用 · 仅展示已加载账本':'Java 语音中控 + ATD<span class="sep">/</span><span id="latest-seat">'+summaryLine(s)+'</span>'}<span class="sep">/</span>${clock(s.updated)} 更新${more?' · 库内已载入 '+s.offset+' / '+s.total:''}</p></div>
  <div class="actions">${chooser('date',dates.map(d=>d[0]==='custom'&&active?['custom',active]:d),f.date,'通话日期','calendar')}
   ${tool('refresh','refresh','刷新记录',s.busy?'disabled':'')}
   ${tool('export-list','export','导出当前结果','', '导出','primary')}</div></div>
  ${alerts(s)}
  ${metrics(base,s.threshold,ledger)}
  <section class="panel table-card">
   <div class="toolbar">
    <div class="tabs" aria-label="结果分类">${subsets.filter(([k])=>!ledger||['all','star'].includes(k)).map(([k,v])=>`<button data-action="subset-${k}" class="tab ${f.subset===k?'active':''}" aria-pressed="${f.subset===k}">${v} <small>${groups[k].length}</small></button>`).join('')}</div>
    <div class="actions filterline">
     <label class="search">${icon('search')}<input type="search" id="search" value="${esc(f.query)}" placeholder="搜索对话、通话 ID 或备注" aria-label="搜索对话、通话 ID 或备注" autocomplete="off"></label>
     ${chooser('source',sources,f.source,'通话来源')}
     ${tool('advanced','filters','更多筛选','', '筛选'+(filters?' '+filters:''),filters?'selected':'')}
    </div>
   </div>
   <div class="table-wrap">
   <table aria-label="历史通话"><colgroup><col class="star-column"><col style="width:13%"><col style="width:10%"><col><col style="width:8%"><col style="width:17%"><col style="width:11%"><col class="go-column"></colgroup>
    <thead><tr><th aria-label="标记"></th><th><button data-action="sort-time">${ledger?'首次申请':'来电时间'} ${icon('sort',13)}</button></th><th>来源</th><th>${ledger?'模型与费用':'对话摘要'}</th><th><button data-action="sort-duration">时长 ${icon('sort',13)}</button></th><th><button data-action="sort-wait">正文等待 ${icon('sort',13)}</button></th><th>单通诊断</th><th></th></tr></thead>
    <tbody>${items.map(({c,t})=>row(c,t,s,f,max)).join('')}</tbody>
   </table></div>
   ${count?'':empty(noDaily?'尚未载入日常电话':'没有符合条件的记录',more?'可加载更早的通话，或调整当前条件。':noDaily?'启用追踪后，新接入的 9989 来电会在这里显示。历史用量请切换到「仅账本」。':'请检查日期、来源和搜索内容。','<button class="btn" data-action="reset">清空筛选</button>')}
   <div class="pager"><div>共 ${count} 通　${chooser('size',[10,20,50].map(i=>[i,i+' 条 / 页']),f.size,'每页数量')} ${chooser('sort',sorters,f.sort,'排序方式')}${filters||f.query||f.date!=='all'||f.source!=='traces'?'<button class="text" data-action="reset">清空筛选</button>':''}</div>
    <div class="actions">${more?'<button class="btn" data-action="more">加载更早记录</button>':''}
    ${tool('previous','prev','上一页',page<=1?'disabled':'')}${Array.from({length:Math.min(5,pages)},(_,i)=>Math.max(1,Math.min(page-2,pages-4))+i).map(v=>`<button class="btn square ${v===page?'selected':''}" data-page="${v}" ${v===page?'aria-current="page"':''}>${v}</button>`).join('')}${tool('next','next','下一页',page>=pages?'disabled':'')}</div></div>
  </section>
  ${ledger?'':`<footer class="table-footer">${legend(true)}<span>点击一行定位重点轮次 · 等待按该轮的证据计时</span></footer>`}`
}
export function alerts(s){
 const errors=[...s.errors]
 if(s.live?.writePending)errors.push('有通话等待写入，已保留在内存中')
 if(s.live?.missed)errors.push('本次启动以来有 '+s.live.missed+' 通未完整保存')
 return errors.length?`<aside class="notice warn">${icon('alert')}<span>${esc(errors.join(' · '))}。仅展示已载入的资料。</span><button class="text" data-action="refresh">重试</button></aside>`:''
}
