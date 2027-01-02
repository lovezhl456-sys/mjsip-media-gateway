import {digest} from '../../tools/replay-sources.mjs'

// 两问共用左轨。右轨故意改变起声，检查实收与发出时间能否区分。
function wave(intervals){
 const duration=2600, bytes=Buffer.alloc(44+duration*32)
 bytes.write('RIFF')
 bytes.writeUInt32LE(bytes.length-8,4)
 bytes.write('WAVEfmt ',8)
 bytes.writeUInt32LE(16,16)
 for(const [offset,value] of [[20,1],[22,2],[32,4],[34,16]])bytes.writeUInt16LE(value,offset)
 bytes.writeUInt32LE(8000,24)
 bytes.writeUInt32LE(32000,28)
 bytes.write('data',36)
 bytes.writeUInt32LE(bytes.length-44,40)
 intervals.forEach((spans,channel)=>{
   for(const [start,end] of spans)for(let i=start*8;i<end*8;i++){
     bytes.writeInt16LE((i%8<4?1:-1)*(channel?2600:1000),44+i*4+2*channel)
   }
 })
 return bytes
}

function input(arm){
 const base=arm==='base',reply=base?1800:2020,commit=base?1680:1660
 const transmitted=[[100,320],[1220,1500]],extended=base?[[600,900],[reply,2300]]:[[reply,2600]]
 const audio=wave([transmitted,extended])
 const events=[['LISTEN',100,1],['COMMIT',440,1],[base?'AUDIO':'EMPTY',560,1],
  ['LISTEN',1220,2],['COMMIT',commit,2],['AUDIO',1740,2],['CLOSE',2600,0]]
 const costs={chargedNanoUsd:0,heldNanoUsd:0}
 return {audio,batch:'Local',scenario:'Demo',arm,codec:'PCMU',inputKey:digest('two-questions'),
  plan:{model:{upstream_model:'example'},release:'base',arms:{[arm]:{jar:digest(arm),flags:[]}}},
  script:{first:'第一次测试',second:'第二次测试',id:'sample'},firstAt:100,secondAt:1220,
  raw:{wall_ms:base?1000:2000,frames:{events,lost:0,first_input:100},wav_sha256:digest(audio),
   gateway:[],prior:costs,after:costs,transmitted,extended,cue_actual:1200,first_end:320,
   follow_start:1220,follow_end:1500,end:1500,window_ms:2600,extend_ms:0,gap:0,rejected:0,group:'follow'},
  row:{提交数:2,插话时有声:0,旧声末尾:'',首问提交:120,首问承接:'',首问正文:base?280:'',
    追问提交:commit-1500,追问承接:'',追问正文:reply-1500,去静音合计:0,帧记录丢失:0,RTP缺口:0,拒收:0,网关请求:0,主动撤销:0},
  asr:{turns:[{begin:440,end:commit,text:base?'第一答':''},{begin:commit,end:2600,text:'第二答'}]}}
}

export function miniature(){
 return {rows:['base','next'].map(input),metadataSha256:digest('local-synthetic'),
  usage:'mjsip_daily_gpt\tACTUAL\t0\t0\t0\t0\nmjsip_daily_gpt\tUNKNOWN\t0\t0\t0\t0'}
}
