// 本机复核标记与脱敏诊断导出。永不把本地备注、问题或回答写入导出文件。
const prefix='atd-center:v1:'
export function read(key,fallback){
 try{return JSON.parse(localStorage.getItem(prefix+key))??fallback}catch{return fallback}
}
export function save(key,value){
 try {localStorage.setItem(prefix+key,JSON.stringify(value));return true}catch{return false}
}
export function download(filename,data){
 const a=document.createElement('a'),url=URL.createObjectURL(new Blob([JSON.stringify(data,null,2)],{type:'application/json'}))
 a.href=url;a.download=filename;a.click();setTimeout(()=>URL.revokeObjectURL(url),1500)
}
export function report(c,threshold){
 const {id,startedAt,durationMs,codec,source,release,status,billing,model,fixture,dropped}=c
 return {schema:1,threshold,id,startedAt,durationMs,codec,source,release,status,billing,model,fixture,dropped,
  turns:c.turns.map(t=>({turn:t.turn,measure:t.measure,waitMs:t.wait,issue:t.issue.type,
    reason:t.issue.headline,parts:t.parts,interrupted:t.cut,truncated:t.truncated})),
  events:c.events.map(({kind,turn,at,position,data})=>({kind,turn,at,position,
    data:Object.fromEntries(Object.entries(data||{}).filter(([,v])=>typeof v==='number'||typeof v==='boolean'))}))}
}
