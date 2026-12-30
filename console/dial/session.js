const permissionErrors={
 NotAllowedError:'麦克风权限被拒绝，请在浏览器地址栏中允许访问后重试',
 NotFoundError:'没有检测到麦克风，请连接设备后重试',
 NotReadableError:'麦克风被占用或无法读取，请检查系统输入设备',
 SecurityError:'当前页面无法使用麦克风，请通过本机入口访问'
}

async function audioError(error){
 if(permissionErrors[error.name])return permissionErrors[error.name]
 // 部分 Chromium 环境在拒绝权限时返回 NotSupportedError。只查询授权状态，不重复申请采音。
 if(error.name==='NotSupportedError'){
   try{
     const permission=await navigator.permissions?.query({name:'microphone'})
     if(permission?.state==='denied')return permissionErrors.NotAllowedError
   }catch{/* 浏览器未实现麦克风权限查询，保留通用提示。 */}
 }
 return '无法启动音频，请检查设备和站点资源'
}

// 通话跨控制台视图保留。取消授权、关闭页面和远端挂断均走同一资源释放路径。
export class BrowserCall {
 constructor(emit){this.emit=emit}
 async start(number){
   const params={audio:{channelCount:1,echoCancellation:true,noiseSuppression:true,autoGainControl:true},video:false}
   try{
     if(!window.isSecureContext||!navigator.mediaDevices?.getUserMedia||!window.AudioWorkletNode){
       this.finish('浏览器不支持本机采音，请使用新版浏览器打开 127.0.0.1',true)
       return
     }
     this.ctx=new AudioContext({latencyHint:'interactive'})
     this.ctx.onstatechange=()=>{
       if(this.ending||this.ended||!this.connected)return
       if(this.ctx.state==='suspended'||this.ctx.state==='interrupted')this.emit({type:'suspended'})
       else if(this.ctx.state==='running')this.emit({type:'resumed'})
     }
     const stream=await navigator.mediaDevices.getUserMedia(params)
     if(this.ended){stream.getTracks().forEach(track=>track.stop());return}
     this.stream=stream
     stream.getAudioTracks()[0].onended=()=>this.finish('麦克风连接已中断',true)
     await Promise.all([this.ctx.resume(),this.ctx.audioWorklet.addModule(new URL('./audio.js',import.meta.url))])
     if(this.ended)return
     this.node=new AudioWorkletNode(this.ctx,'voice-test-audio',{numberOfInputs:1,numberOfOutputs:1,outputChannelCount:[1]})
     this.node.onprocessorerror=()=>this.finish('音频处理已中断',true)
     this.node.port.onmessage=({data})=>{
       if(this.ended||this.ending)return
       const ts=this.ctx.getOutputTimestamp?.()
       if(data.replyMs!==null){
         const latency=(ts?.performanceTime>0?this.ctx.currentTime-ts.contextTime:this.ctx.outputLatency)||0
         data.replyMs+=Math.round(Math.min(.5,Math.max(0,latency))*1000)
       }
       this.emit(data)
     }
     this.source=this.ctx.createMediaStreamSource(stream)
     this.source.connect(this.node)
     this.node.connect(this.ctx.destination)
     const channel=new MessageChannel()
     this.node.port.postMessage({channel:channel.port1},[channel.port1])
     this.worker=new Worker(new URL('./transport.js',import.meta.url),{type:'module',name:'voice-test'})
     this.worker.onerror=()=>this.finish('无法加载通话组件，请刷新页面后重试',true)
     this.worker.onmessage=({data})=>{
       if(data.type==='end'){this.finish(data.message,data.error);return}
       if(data.type==='connected')this.connected=true
       if(!this.ended&&(!this.ending||data.type==='network'))this.emit(data)
     }
     this.emit({type:'connecting'})
     this.worker.postMessage({type:'dial',number,channel:channel.port2},[channel.port2])
   }catch(e){this.finish(await audioError(e),true)}
 }
 resume(){this.ctx?.resume().catch(()=>this.finish('无法恢复音频，请检查输入输出设备',true))}
 key(digit){
   if(this.connected&&!this.ended&&!this.ending)this.worker?.postMessage({type:'keypad',digit})
 }
 mute(value){
   this.stream?.getAudioTracks().forEach(track=>{track.enabled=!value})
   this.node?.port.postMessage({muted:value})
   this.worker?.postMessage({type:'mute',value})
 }
 stop(){
   if(this.ending||this.ended)return
   this.ending=true
   this.releaseAudio()
   if(!this.worker){this.finish('已取消');return}
   this.worker.postMessage({type:'stop'})
   this.stopTimer=setTimeout(()=>this.finish('连接已关闭'),3000)
 }
 releaseAudio(){
   if(this.released)return
   this.released=true
   this.source?.disconnect();this.node?.disconnect()
   this.node?.port.close()
   this.stream?.getTracks().forEach(track=>track.stop())
   if(this.ctx&&this.ctx.state!=='closed')this.ctx.close().catch(()=>{})
 }
 finish(message,error=false){
   if(this.ended)return
   this.ended=true
   clearTimeout(this.stopTimer)
   this.releaseAudio()
   this.worker?.terminate()
   this.emit({type:'end',message,error})
 }
}
