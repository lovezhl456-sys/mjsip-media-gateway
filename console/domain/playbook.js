// 剧本语音窗口可只改条件，不要求逐轮回答。只把真实的提示和发送凭据组成播报记录。
export function playbookMarkers(events){
 const first=events.find(e=>e.kind==='playbook'&&e.data?.book)?.data
 if(!first)return null
 const run=/^p-[a-f0-9-]{36}$/.test(first.run)?first.run.slice(2):''
 const refs=new Map(),turns=[]
 for(const event of events){
   if(event.kind==='playbook'&&event.data?.event==='prompt'&&event.turn>0&&!refs.has(event.turn)){
     const turn=turns.length+1
     refs.set(event.turn,turn)
     turns.push({turn,scene:event.data.scene,startAt:event.at,endAt:null,questionSource:'scene',
       question:'剧本 '+first.book+' v'+first.version+' · '+event.data.scene,
       answer:'没有完整播报回执',answerSource:'receipt',ackAt:null,replyAt:null,commitAt:null})
   }
 }
 for(const event of events){
   event.turn=refs.get(event.turn)||0
   if(!event.turn||event.kind!=='playbook')continue
   const line=turns[event.turn-1]
   if(event.data?.event==='delivered'){
     line.answer='完整提示已发出';Object.assign(line,{delivered:event.at})
   }else if(event.data?.event==='prompt_revoked'){
     line.answer='播报已中断';Object.assign(line,{revoked:event.at})
   }
 }
 return {book:first.book,version:first.version,run,turns}
}
