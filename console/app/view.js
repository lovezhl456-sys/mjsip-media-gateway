import {icon} from './icons.js'
import {sourceName,num,timeLabel,stamp} from '../domain/events.js'
import {phaseName,phaseColor,tone,statusTitle} from '../domain/diagnosis.js'
export {icon}
export const esc=s=>String(s??'').replace(/[&<>"']/g,k=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[k]))
export const pad=i=>String(i).padStart(2,'0')
export const localDate=v=>{const d=new Date(v);return `${d.getFullYear()}-${pad(d.getMonth()+1)}-${pad(d.getDate())}`}
export const clock=v=>{const d=new Date(v);return num(v)?[d.getHours(),d.getMinutes(),d.getSeconds()].map(pad).join(':'):'—'}
export const dateTime=(v,year=false)=>num(v)?localDate(v).slice(year?0:5)+' '+clock(v):'—'
export const duration=v=>num(v)?stamp(v).slice(0,-4):'—'
export const shortId=c=>c.source==='archive'?c.scenario+' · '+c.arm:c.id.replace(/^ledger-/,'').slice(0,8)
export const callLink=(c,t=c.focus)=>'#call/'+encodeURIComponent(c.id)+(t?'?turn='+t:'')
export const sourceTag=c=>`<span class="source ${c.fixture?'fixture':c.source}">${c.playbook?'业务剧本':sourceName(c)}</span>`
export const flag=(type,txt='')=>`<span class="tag ${tone(type)}"><i></i>${esc(txt||statusTitle(type))}</span>`
export const tool=(act,name,label,more='',txt='',cls='')=>`<button type="button" class="btn ${txt?'':'square'} ${cls}" data-action="${act}" title="${esc(label)}" aria-label="${esc(label)}" ${more}>${icon(name)}${esc(txt)}</button>`
export const options=(choices,active)=>choices.map(x=>{const [v,name]=Array.isArray(x)?x:[x,x];return `<option value="${esc(v)}" ${String(v)===String(active)?'selected':''}>${esc(name)}</option>`}).join('')
export const chooser=(name,choices,active,label,ico='')=>`<label class="select">${ico?icon(ico,16):''}<select aria-label="${label}" name="${name}">${options(choices,active)}</select>${icon('down',14)}</label>`
export const empty=(title,note,extra='')=>`<div class="empty">${icon('search',26)}<h3>${esc(title)}</h3><p>${esc(note)}</p>${extra}</div>`
export function stack(parts,scale,interactive=false){
 const all=parts.reduce((s,v)=>s+v.ms,0)
 if(!all)return '<span class="unmeasured">—</span>'
 return `<span class="stack">${parts.map(v=>{
   const el=interactive?'button':'i',label=phaseName[v.key]+' '+timeLabel(v.ms)
   return `<${el} style="background:${phaseColor[v.key]};width:${(100*v.ms/Math.max(all,scale||0)).toFixed(4)}%" title="${label}" ${interactive?'data-at="'+v.at+'" aria-label="'+label+'"':''}></${el}>`
 }).join('')}</span>`
}
export const legend=(includeUnknown=false)=>`<div class="legend">${Object.entries(phaseName).filter(([k])=>includeUnknown||k!=='unknown').map(([k,v])=>`<span><i style="background:${phaseColor[k]}"></i>${v}</span>`).join('')}</div>`
export const waitName=t=>t?.measure==='heard'?'实收':t?.measure==='sent'?'发出':'未测得'
export const waitLabel=t=>t?.early?'停声前':timeLabel(t?.wait)
export const blankAnswer=t=>!t?'没有对话内容':t.issue.type==='short'?'无需新回答':num(t.ackAt)||num(t.ackSentAt)?'仅有承接语记录':t.measure==='sent'?'已发音频，缺完整分句':t.measure==='heard'?'实收有声，缺辅助转写':'未记录正文'
export function division(label,value,more=''){return `<div class="kv"><span>${esc(label)}</span><strong>${esc(value??'—')}</strong>${more}</div>`}
export function mark(text,query=''){
 const key=query.trim()
 if(!key||!text)return esc(text)
 const index=text.toLowerCase().indexOf(key.toLowerCase())
 return index<0?esc(text):esc(text.slice(0,index))+'<mark>'+esc(text.slice(index,index+key.length))+'</mark>'+esc(text.slice(index+key.length))
}
