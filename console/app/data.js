import {analyze,defaultSlow,slowLimits} from '../domain/diagnosis.js'
import {read} from './storage.js'
const threshold=read('threshold',defaultSlow)
export const state={
 threshold:slowLimits.includes(threshold)?threshold:defaultSlow,notes:read('notes',{}),archive:[],rows:[],calls:[],
 total:0,offset:0,live:null,revision:null,seat:null,errors:[],initial:true,updated:null,busy:false
}
export async function getJSON(path){
 const r=await fetch(path,{headers:{'X-Voice-Console':'1'},cache:'no-store',mode:'same-origin',signal:AbortSignal.timeout(6000)})
 if(!r.ok)throw new Error('请求失败（'+r.status+'）')
 return r.json()
}
export function aggregate(s){
 const byId=new Map()
 for(const c of [...s.archive,...s.rows,...(s.live?.pending||[])]){
   if(!/^[\w-]{1,100}$/.test(c.id))continue
   if(byId.has(c.id)&&c.status!=='live')continue
   byId.set(c.id,c)
 }
 const linked=new Set([...byId.values()].filter(c=>c.ledgerId).map(c=>'ledger-'+c.ledgerId))
 s.calls=[...byId.values()].filter(c=>!linked.has(c.id)).sort((a,b)=>b.startedAt-a.startedAt).map(c=>analyze(c,s.threshold))
}
// 受管 9989 停止时回环诊断端口也已关闭。仍读取状态和归档，下一次启动自动恢复。
const stopped=seat=>seat?.phase==='stopped'||seat?.phase==='absent'
export async function refresh(s,more=false){
 if(s.busy)return false
 s.busy=true
 try {
   const offset=more?s.offset:0
   const status=getJSON('seat.json').catch(()=>null)
   const history=status.then(seat=>stopped(seat)?null:getJSON('api/calls?limit=50&offset='+offset))
   const tasks=[history,status,more?Promise.resolve({calls:s.archive}):getJSON('archive/calls.json')]
   const [rows,seat,replay]=(await Promise.allSettled(tasks)).map(result=>result.status==='fulfilled'?result.value:null)
   s.errors=[]
   if(rows?.calls){
     const {calls,total,...live}=rows
     s.total=total;s.rows=more?[...s.rows,...calls]:calls;s.offset=offset+calls.length;s.live=live
     s.revision=revision(live)
   }else if(stopped(seat)){
     s.live=null
     s.errors.push('日常中控已停止，实时追踪暂停')
   }else{
     s.live=await getJSON('api/live').catch(()=>null)
     s.errors.push(s.live?'历史库暂不可用':'追踪服务未连接')
   }
   if(seat)s.seat=seat
   else {s.seat=null;s.errors.push('未读到席位状态')}
   if(replay?.calls)s.archive=replay.calls
   else s.errors.push('合成回放暂不可用')
   s.initial=false;s.updated=Date.now()
   aggregate(s)
   return true
 }finally{s.busy=false}
}
export function revision(live){
 if(!live)return null
 return [live.release,live.saved??0,...(live.pending||[]).map(c=>c.id+'-'+c.status)].join('/')
}
export async function heartbeat(s){
 if(s.busy)return
 const seat=await getJSON('seat.json').catch(()=>null)
 const live=stopped(seat)?null:await getJSON('api/live').catch(()=>null)
 if(s.busy)return
 s.live=live;s.seat=seat
}
export async function lookup(s,id){
 const cached=s.calls.find(c=>c.id===id)
 if(cached||stopped(s.seat)||!/^(?:ledger-)?[\da-f-]{36}$/.test(id))return cached
 const raw=await getJSON('api/calls/'+id).catch(()=>null)
 if(!raw||(raw.id!==id&&'ledger-'+raw.ledgerId!==id))return null
 s.rows.push(raw)
 aggregate(s)
 return s.calls.find(c=>c.id===raw.id)
}
export const freshSeat=seat=>!!seat&&(['stopped','failed','absent'].includes(seat.phase)||(seat.at<=Date.now()&&Date.now()-seat.at<=15000))
export const isLive=s=>freshSeat(s.seat)&&s.seat.phase==='ready'
export const notesFor=(s,c)=>s.notes[c.id]??{}
