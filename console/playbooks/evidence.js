import {esc,icon,dateTime} from '../app/view.js'
import {label,title} from './model.js'

const good=new Set(['delivered','confirmation_accepted','accepted','shipped','bridged','seat_bridged'])
const warning=new Set(['late_result','revoked','prompt_revoked','timeout','unavailable','confirmation_denied','exhausted','unknown','seat_rejected','seat_unavailable','withdrawal_too_late'])
export function timeline(events,form,reverse=false){
 const list=reverse?[...events].reverse():events
 return `<ol class="pb-traces">${list.map(e=>{
  const move=e.scene!==e.target
  const detail=e.detail?label(e.detail):''
  const color=good.has(e.event)?'ok':warning.has(e.event)?'warn':''
  const name=id=>form&&form.scenes[id]?title(id,form.scenes[id]):id
  return `<li class="pb-${color}">
     <span class="pb-line-no">${String(e.sequence).padStart(2,'0')}</span>
     <div><b>${esc(label(e.event))}</b>${detail?`<em>${esc(detail)}</em>`:''}
       <small>${esc(e.scene?name(e.scene):'开始')}${move?' → '+esc(name(e.target)):''}${e.reference?' · #'+e.reference:''}${e.atMs>0?' · +'+(e.atMs/1000).toFixed(2)+'s':''}</small></div>
   </li>`
 }).join('')}</ol>`
}

function record(data,other){
 const {run:{report,state,attempts},receipts}=data
 const ev=report.events, delivered=ev.filter(e=>e.event==='delivered').length,cuts=ev.filter(e=>e.event==='prompt_revoked').length
 return `<article class="pb-report">
   <header>
    <div class="pb-spread"><b>${esc(report.number)} · ${esc(report.book)} v${report.version}</b>
     ${other?'<button class="text" data-pb="stop-compare">取消对照</button>':`<small>${esc(label(report.reason))}</small>`}</div>
    <p>${dateTime(report.start)} · ${((report.end-report.start)/1000).toFixed(1)} 秒 · ${esc(report.id.slice(0,8))}</p>
    <div class="pb-stats"><span>完整送达 <b>${delivered}</b></span><span>已中断 <b>${cuts}</b></span>
     <span>摘要 <b>${esc(label(state))}</b>${attempts?' × '+attempts:''}</span>
    ${state==='failed'?`<button class="text" data-retry="${report.id}">重投</button>`:''}</div>
    ${report.dropped?`<p class="pb-danger">有 ${report.dropped} 条事件超出记录上限</p>`:''}
    ${receipts.map(r=>`<small>预约 · ${esc(label(r.outcome))} · ${esc(label(r.reason))} · ${esc(r.eventId.slice(-9))}</small>`).join('')}
   </header>
   <div class="pb-log">${timeline(ev)}</div>
 </article>`
}

export function runs(s){
 const data=s.info.runs
 return `<section class="pb-runs">
   <div class="pb-run-list"><header class="pb-spread"><strong>最近通话 · ${data.length}</strong><button class="text" data-pb="refresh-runs">${icon('refresh',14)}刷新</button></header>
    <div>${data.map(r=>`<article class="${r.id===s.run?'pb-selected':''}">
      <button data-run="${r.id}" aria-pressed="${r.id===s.run}">
       <strong>${esc(r.number)} · v${r.version} · ${esc(r.book)}</strong><small>${dateTime(r.start)} · ${r.events} 条事件</small>
      </button>
      <button class="text" data-compare="${r.id}" ${r.id===s.run?'disabled':''}>${r.id===s.other?'移除':'对照'}</button>
     </article>`).join('')||'<p>暂无剧本通话</p>'}</div>
    <small>仅保留场景与回执信息，不含号码输入和预约原文。</small>
   </div>
   ${s.detail?record(s.detail,false):`<div class="empty">${icon('activity',26)}<h3>还没有运行记录</h3><p>试拨已启用的 9988，挂机后点刷新查看实际分支。模拟对话不会写到这里。</p></div>`}
   ${s.compared?record(s.compared,true):''}
 </section>`
}

export function release(s){
 const {info,number}=s,live=info.bindings[number],versions=info.releases
 const focused=s.version||live,chosen=versions.find(r=>r.id+'@'+r.version===focused)
 const current=versions.find(r=>r.id+'@'+r.version===live)
 const history=info.changes.filter(c=>c.number===number)
 return `<div class="pb-release">
   <div class="pb-version-list">
    <div class="pb-spread"><b>发布版本</b><small>只读快照</small></div>
    <div>${versions.map(r=>{
      const key=r.id+'@'+r.version
      return `<button data-version="${esc(key)}" aria-pressed="${key===focused}">
       <strong>${esc(r.name)} · v${r.version}</strong>
       <small>${dateTime(r.at)} ${key===live?' · 使用中':''}</small></button>`
     }).join('')||'<p>尚未发布剧本。</p>'}</div>
   </div>
   <article>
    <header><div class="pb-spread"><b>${chosen?esc(chosen.name)+' · v'+chosen.version:'选择版本'}</b>
     <div class="pb-row">${chosen?`<button class="btn" data-pb="copy-release">载入为草稿</button>
       <button class="btn" data-pb="release-export">导出</button>
       <button class="btn primary" data-pb="restore" ${focused===live?'disabled':''}>${focused===live?'使用中':current?'回退或切换':'启用版本'}</button>`:''}</div></div>
     ${chosen?`<small class="mono">SHA-256 · ${esc(chosen.digest.slice(0,20))}…</small>`:''}
    </header>
    <pre>${esc(s.versionData?.source||'尚无已发布的内容')}</pre>
   </article>
   <aside class="pb-bind">
     <h3>分机绑定</h3>
     <div class="pb-binding"><select data-number aria-label="绑定分机">${info.numbers.map(n=>`<option value="${n}" ${n===number?'selected':''}>分机 ${n}</option>`).join('')}</select>
      <strong>${current?esc(current.name)+' · v'+current.version:'已停用'}</strong>
      <small>仅影响后续新来电</small>
      ${current?'<button class="text pb-danger" data-pb="disable">停用该分机</button>':''}</div>
     <h3>变更记录</h3>
     <div class="pb-changes">${history.map(change=>`<div><b>${esc(({publish:'发布',restore:'切换版本',initialize:'初始化',disable:'停用'})[change.operation])}</b>
      <small>${dateTime(change.at)}</small><p>${esc(change.from||'未绑定')} → ${esc(change.to||'已停用')}</p></div>`).join('')||'<p>暂无变更</p>'}</div>
   </aside></div>`
}
