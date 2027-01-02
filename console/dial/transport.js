import {callStatus,playbackMessage} from './messages.js'
import {PhoneDialog} from './sip.js'
import {RtpReceiver,RtpSender} from './rtp.js'

// 网络收发在专用 Worker，采集和播放通过 MessagePort 直连，不依赖页面渲染频率。
let ws,phone,channel,tx,rx,deadline,statsTimer,started,connected,firstPacket,lastPacket
let keypadSequence=0,ending=false,finished=false,muted=false,generation=1,previous=null,txCount=0,rxCount=0,drops=0,blockedAt=0
const now=()=>performance.now()
const post=event=>self.postMessage(event)
function report(){
 if(!rx)return
 post({type:'network',tx:txCount,rx:rxCount,drops,firstPacket,buffer:ws.bufferedAmount,
   age:Math.round(now()-(lastPacket??connected))})
}
function finish(message,error=false){
 if(finished)return
 finished=true
 clearTimeout(deadline);clearInterval(statsTimer)
 report()
 if(ws&&ws.readyState<2)ws.close(1000)
 channel?.close()
 post({type:'end',message,error})
}
function timeout(ms,message){
 clearTimeout(deadline)
 deadline=setTimeout(()=>finish(message,!ending),ms)
}
function status(message){
 const at=now()
 const event=callStatus(message,at-started)
 if(event.type==='end'){finish(event.message,event.error);return}
 clearTimeout(deadline)
 connected=at
 tx=new RtpSender(event.pt);rx=new RtpReceiver(event.pt)
 post(event)
 channel.postMessage({type:'start'})
 statsTimer=setInterval(()=>{
   report()
   if(now()-(lastPacket??connected)>5000)finish('已接通，但下行 RTP 中断',true)
 },250)
}
function upstream({data}){
 if(!tx||ending||finished||ws.readyState!==1)return
 if(data.type==='mic'){
   if(ws.bufferedAmount>3*172){
     drops++;blockedAt||=now()
     if(now()-blockedAt>600)finish('上行网络积压，已停止通话',true)
     return
   }
   blockedAt=0
   const elapsed=previous==null?1:data.index-previous
   previous=data.index
   ws.send(tx.packet(data.frame,muted,elapsed))
   txCount++
 }else if(data.type==='cleared'||data.type==='rendered'){
   if(data.type==='cleared')post(data)
   ws.send(JSON.stringify(data))
 }
}
function inbound({data}){
 if(finished)return
 try{
   if(typeof data==='string'){
     if(!data.startsWith('{')){phone.receive(data);return}
     const event=playbackMessage(JSON.parse(data))
     if(event.type==='buffer'){channel.postMessage(event);return}
     if(event.generation>generation){
       generation=event.generation
       channel.postMessage({type:'clear',generation})
     }
     return
   }
   if(!rx)return
   const packet=rx.receive(data)
   lastPacket=now()
   if(!rxCount)firstPacket=Math.round(lastPacket-connected)
   rxCount++
   if(ending)return
   channel.postMessage({...packet,generation,type:'audio'},[packet.samples.buffer])
 }catch(error){finish(error.message||'协议解析失败',true)}
}
function dial({number,channel:audio}){
 channel=audio
 channel.onmessage=upstream
 const url=new URL('../voice-test/ws',import.meta.url)
 url.protocol=url.protocol==='https:'?'wss:':'ws:'
 started=now()
 ws=new WebSocket(url,'voice-test.v1')
 ws.binaryType='arraybuffer'
 phone=new PhoneDialog(number,text=>ws.send(text),status)
 ws.onopen=()=>{
   if(ws.protocol!=='voice-test.v1'){finish('服务端不支持语音测试协议',true);return}
   phone.invite()
   post({type:'inviting'})
 }
 ws.onmessage=inbound
 ws.onclose=()=>finish(ending?'通话结束':'语音连接已断开，请检查服务状态',!ending)
 ws.onerror=()=>finish('无法连接中控，请确认服务已启动且支持网页拨测',true)
 timeout(18000,'等待分机应答超时')
}
self.onmessage=({data})=>{
 try{
   if(data.type==='dial')dial(data)
   if(data.type==='mute')muted=data.value
   if(data.type==='keypad'&&phone?.state==='active'&&!ending&&ws?.readyState===1&&/^[0-9*#]$/.test(data.digit))
     ws.send(JSON.stringify({type:'keypad',digit:data.digit,seq:++keypadSequence}))
   if(data.type==='stop'&&!finished){
     ending=true
     if(!ws||ws.readyState!==1){finish('已取消');return}
     phone.stop()
     timeout(2200,'通话已关闭')
   }
 }catch{finish('语音连接异常，已停止拨测',true)}
}
