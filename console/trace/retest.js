import {tool} from '../app/view.js'

// 限定为本机批准归档的合成回放。保留左轨 8 kHz 的原样本及静音间隔，禁止读日常电话。
export function eligible(c){
 return c.source==='archive'&&c.evidence?.script==='synthetic'&&/^[A-Za-z0-9]+$/.test(c.id)
  &&c.audio==='archive/audio/'+c.id+'.wav'&&/^[a-f0-9]{64}$/.test(c.audioSha256)
}
export function monoCaller(buffer){
 if(buffer.byteLength<48||buffer.byteLength%4!==0)throw Error('格式不符')
 const raw=new DataView(buffer),text=(n,k)=>String.fromCharCode(...new Uint8Array(buffer,n,k))
 const word=n=>raw.getUint16(n,true),int=n=>raw.getUint32(n,true)
 if(text(0,4)!=='RIFF'||text(8,8)!=='WAVEfmt '||int(16)!==16||word(20)!==1||word(22)!==2||
   int(24)!==8000||word(32)!==4||word(34)!==16||text(36,4)!=='data'||int(40)!==buffer.byteLength-44)
  throw Error('需要标准 8 kHz 双声道 PCM16')
 const size=(buffer.byteLength-44)/2
 const out=new DataView(new ArrayBuffer(44+size))
 new Uint8Array(out.buffer).set(new Uint8Array(buffer,0,44))
 out.setUint32(4,size+36,true);out.setUint16(22,1,true);out.setUint32(28,16000,true);out.setUint16(32,2,true);out.setUint32(40,size,true)
 for(let i=0;i<size;i+=2)out.setInt16(44+i,raw.getInt16(44+i*2,true),true)
 return out.buffer
}
export async function exportCaller(c){
 if(!eligible(c))throw Error('没有合成语料凭据')
 const reply=await fetch(c.audio,{headers:{'X-Voice-Console':'1'},mode:'same-origin',redirect:'error',cache:'no-store',signal:AbortSignal.timeout(6000)})
 if(!reply.ok)throw Error('录音不可用')
 const buffer=await reply.arrayBuffer()
 const sha=[...new Uint8Array(await crypto.subtle.digest('SHA-256',buffer))].map(v=>v.toString(16).padStart(2,'0')).join('')
 if(sha!==c.audioSha256)throw Error('摘要不符')
 const blob=new Blob([monoCaller(buffer)],{type:'audio/wav'})
 const anchor=document.createElement('a')
 anchor.href=URL.createObjectURL(blob);anchor.download=c.id+'-caller.wav';anchor.click()
 setTimeout(()=>URL.revokeObjectURL(anchor.href),1500)
}
export function retestView(c){
 if(!eligible(c))return ''
 return `<div class="divider"></div><h3>合成用例复测</h3>
 <p class="muted">仅导出合成来电轨，保留原始停顿与插话时点。复测时在工作台导入 WAV。</p>
 <div class="actions">${tool('caller','export','导出合成来电 WAV','', '来电 WAV')}<a class="text" href="http://127.0.0.1:8769/voice-eval/#library/import" rel="noreferrer" target="_blank">打开评测用例库 ↗</a></div>`
}
