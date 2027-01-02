import {getJSON} from '../app/data.js'

// 凭证仅在本页的进程内保存，站点不持久化通话原文或模拟输入。
export function client(showSeat){
 let ticket
 async function workspace(){
   const seat=await getJSON('seat.json').catch(()=>null)
   showSeat(seat)
   if(['stopped','absent','failed'].includes(seat?.phase))throw Error('请先启动日常电话服务。就绪后在此重新加载，原有草稿和发布版本会保留。')
   const data=await getJSON('api/playbooks/workspace')
   ticket=data.ticket
   return data
 }
 async function execute(action,body){
   const response=await fetch('api/playbooks/'+action,{method:'POST',cache:'no-store',mode:'same-origin',
     headers:{'Content-Type':'application/json','X-Voice-Console':'1','X-Voice-Playbook':ticket},
     body:JSON.stringify(body),signal:AbortSignal.timeout(9500)})
   const result=await response.json().catch(()=>null)
   if(!response.ok||!result){
     const error=Error(result?.error||'暂时无法联系中控，请检查电话服务后再试。')
     throw Object.assign(error,{status:response.status})
   }
   return result
 }
 return {workspace,execute}
}

export function download(name,source){
 const link=document.createElement('a')
 const url=URL.createObjectURL(new Blob([source],{type:'application/yaml;charset=utf-8'}))
 link.href=url
 link.download=name+'.yaml'
 link.click()
 setTimeout(()=>URL.revokeObjectURL(url),1000)
}
