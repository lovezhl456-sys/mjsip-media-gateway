import {CaptureClock,PlaybackClock} from './resample.js'

function rms(wave,scale=1){
 let sum=0
 for(let i=0;i<wave.length;i++)sum+=wave[i]*wave[i]
 return Math.sqrt(sum/wave.length)/scale
}

// 只有音频线程决定实际播放进度。网络到包、进入解码队列和送至设备分别统计。
class VoiceAudio extends AudioWorkletProcessor {
 constructor(){
   super()
   this.mic=new CaptureClock(sampleRate)
   this.output=new PlaybackClock(sampleRate)
   this.queue=[];this.startFrames=3
   this.cursor=0;this.generation=1;this.playing=false
   this.count=0;this.gaps=0;this.stale=0;this.tx=0
   this.padding=0;this.refills=0
   this.micLevel=0;this.remoteLevel=0;this.lastVoice=-1;this.lastRemote=-1000
   this.read=()=>this.nextSample()
   this.port.onmessage=({data})=>{
     if(data.channel){
       this.channel=data.channel
       this.channel.onmessage=({data})=>this.event(data)
     }
     if(data.muted!=null)this.muted=data.muted
   }
 }
 event(data){
   if(data.type==='buffer'){this.startFrames=data.frames;return}
   if(data.type==='start'){this.active=true;return}
   if(data.type==='clear'){
     if(data.generation<=this.generation)return
     this.generation=data.generation
     const discarded=this.queue.length
     this.queue.length=0;this.cursor=0;this.playing=false
     this.output.reset();this.lastRemote=-1000;this.remoteLevel=0;this.padding=0
     this.channel.postMessage({type:'cleared',generation:this.generation,discarded})
     return
   }
   if(data.type==='audio'&&data.generation===this.generation){
     if(this.queue.length>=5){
       this.stale+=this.queue.length-1
       this.queue.splice(0,this.queue.length-1)
       this.output.reset();this.cursor=0;this.padding=0
     }
     this.queue.push(data)
   }
 }
 nextSample(){
   if(!this.playing){
     // 头一包到第三包约 40 ms。覆盖主机单次调度抖动，清代次后绝不沿用旧帧。
     if(this.queue.length<this.startFrames)return 0
     this.playing=true
   }
   if(this.padding){this.padding--;return 0}
   const head=this.queue[0]
   if(!head){
     this.gaps++
     this.playing=false
     return 0
   }
   if(!this.cursor){
     this.remoteLevel=rms(head.samples)
     // 只剩一帧、且处在连续静音中时补一次 20 ms 静音。原包照常播放，不提前回执。
     if(this.queue.length===1&&!head.held&&this.at-this.lastRemote>160&&this.remoteLevel<=8/32768){
       head.held=true;this.padding=159;this.refills++
       return 0
     }
     const voiced=this.remoteLevel>.006
     const onset=voiced&&this.at-this.lastRemote>160
     if(voiced)this.lastRemote=this.at
     let replyMs=null
     if(onset&&this.lastVoice>=0&&this.at-this.lastVoice>=80){
       replyMs=Math.round(this.at-this.lastVoice)
       this.lastVoice=-1
     }
     if(onset||this.count%5===0){
       this.port.postMessage({type:'meters',mic:this.micLevel,remote:this.remoteLevel,replyMs,
         onset,at:this.at,gaps:this.gaps,refills:this.refills,stale:this.stale,queueMs:20*this.queue.length})
     }
     head.onset=onset
   }
   const value=head.samples[this.cursor++]
   if(this.cursor===160){
     this.queue.shift();this.cursor=0;this.count++
     if(head.onset||this.count%15===0||this.count===1)this.channel.postMessage({type:'rendered',generation:this.generation,
       seq:head.seq,ssrc:head.ssrc,onset:head.onset,count:this.count,gaps:this.gaps,refills:this.refills,stale:this.stale,frames:this.startFrames,queueMs:20*this.queue.length})
   }
   return value
 }
 process(inputs,outputs){
   if(!this.active)return true
   const input=inputs[0]?.[0],out=outputs[0][0]
   for(let i=0;i<out.length;i++){
     this.at=(currentFrame+i)*1000/sampleRate
     const frame=this.mic.push(!this.muted&&input?input[i]:0)
     if(frame){
       this.micLevel=rms(frame,32768)
       if(this.micLevel>.009)this.lastVoice=this.at
       this.channel.postMessage({type:'mic',frame,index:this.tx++},[frame.buffer])
     }
     out[i]=this.output.next(this.read)
   }
   return true
 }
}
registerProcessor('voice-test-audio',VoiceAudio)
