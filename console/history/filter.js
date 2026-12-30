import {num,sourceName,modelName} from '../domain/events.js'
import {noReplyTypes} from '../domain/diagnosis.js'
import {localDate} from '../app/view.js'
export const defaultFilters=()=>({query:'',source:'traces',subset:'all',date:'all',start:'',end:'',codec:'',audio:'',model:'',release:'',kind:'',phase:'',scale:'',sort:'time',page:1,size:10})
export const subsets=[['all','全部'],['slow','慢回答'],['missing','未获正文'],['cut','打断'],['star','已标记']]
export const sources=[['traces','全部追踪'],['daily','日常电话'],['check','中控自检'],['archive','合成实拨'],['fixture','固定回放'],['ledger','仅账本']]
export const dates=[['all','全部时间'],['today','今天'],['7','近 7 天'],['30','近 30 天'],['custom','自选日期']]
export const sorters=[['time','时间最新'],['old','时间最早'],['wait','等待最长'],['duration','时长最长'],['cost','费用最高']]
export function startDay(period,now){
 const d=new Date(now);d.setDate(d.getDate()-(period==='today'?0:Number(period)-1));return localDate(d.getTime())
}
// 环节、计时口径和结果须命中同一轮，避免把第二轮的慢答算给第一轮。
export function matching(c,f){
 return c.turns.filter(t=>(!f.kind||t.issue.type===f.kind)&&(!f.phase||t.dominant?.key===f.phase)&&(!f.scale||t.measure===f.scale))
}
export function searchTurn(c,f){
 const key=f.query.trim().toLowerCase()
 const candidates=matching(c,f)
 const pool=candidates.filter(t=>f.subset==='slow'?t.slow:f.subset==='missing'?noReplyTypes.has(t.issue.type):f.subset==='cut'?t.cut||t.issue.type==='interrupted':true)
 const matches=(pool.length?pool:candidates).filter(t=>!key||[t.question,t.answer,t.heardText,t.issue.headline].some(v=>v?.toLowerCase().includes(key)))
 const byPriority=(a,b)=>(f.sort==='wait'?0:b.priority-a.priority)||((b.wait??-1)-(a.wait??-1))
 return (matches.length?matches:pool.length?pool:candidates).sort(byPriority)[0]||c.peek
}
export function filtered(s,f,now=Date.now()){
 const key=f.query.trim().toLowerCase()
 const from=f.date==='custom'?f.start:f.date==='all'?'':startDay(f.date,now)
 const to=f.date==='custom'?f.end:''
 const base=s.calls.filter(c=>{
   if(f.source==='traces'?c.source==='ledger':(c.fixture?'fixture':c.source)!==f.source)return false
   if(from&&(!num(c.startedAt)||localDate(c.startedAt)<from))return false
   if(to&&(!num(c.startedAt)||localDate(c.startedAt)>to))return false
   if(f.audio&&Boolean(c.audio)!==(f.audio==='yes'))return false
   if(f.model&&modelName(c)!==f.model||f.codec&&f.codec!==c.codec||f.release&&f.release!==c.release)return false
   if((f.kind||f.phase||f.scale)&&!matching(c,f).length)return false
   return !key||c.search.includes(key)||sourceName(c).includes(key)||s.notes[c.id]?.note?.toLowerCase().includes(key)
 })
 const scoped=(f.kind||f.phase||f.scale)?base.map(c=>{
    const turns=matching(c,f)
    return {...c,turns,slow:turns.some(t=>t.slow),missing:turns.some(t=>noReplyTypes.has(t.issue.type)),
      cut:turns.some(t=>t.cut||t.issue.type==='interrupted')}
 }):base
 const groups={all:base,slow:[],missing:[],cut:[],star:base.filter(c=>s.notes[c.id]?.star)}
 for(const [i,item] of scoped.entries()){
  for(const subset of ['slow','missing','cut'])if(item[subset])groups[subset].push(base[i])
 }
 const rows=groups[f.subset].map(c=>({c,t:searchTurn(c,f)}))
 rows.sort((a,b)=>{
   const v=({old:a.c.startedAt-b.c.startedAt,wait:(b.t?.wait??-1)-(a.t?.wait??-1),duration:(b.c.durationMs??-1)-(a.c.durationMs??-1),cost:(b.c.billing?.actualUsd??-1)-(a.c.billing?.actualUsd??-1)})[f.sort]
   return v||b.c.startedAt-a.c.startedAt
 })
 const pages=Math.max(1,Math.ceil(rows.length/f.size))
 const page=Math.max(1,Math.min(pages,f.page))
 return {base:scoped,groups,rows,pages,page,items:rows.slice((page-1)*f.size,page*f.size)}
}
