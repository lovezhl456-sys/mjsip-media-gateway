// 32 相窗函数低通。重采样跨越 AudioWorklet 的处理块，时钟只取自实际采样率。
function kernels(taps,cutoff){
 const center=(taps-1)/2
 return Array.from({length:32},(_,phase)=>{
   const row=new Float32Array(taps)
   let gain=0
   for(let i=0;i<taps;i++){
     const x=i-center+phase/32,theta=2*Math.PI*i/(taps-1)
     const window=.42-.5*Math.cos(theta)+.08*Math.cos(2*theta)
     const h=2*cutoff*x
     row[i]=window*(h?Math.sin(Math.PI*h)/(Math.PI*h):1)
     gain+=row[i]
   }
   for(let i=0;i<taps;i++)row[i]/=gain
   return row
 })
}

export class CaptureClock {
 constructor(rate){
   this.rate=rate
   this.phase=0;this.cursor=0;this.count=0
   this.history=new Float32Array(128)
   this.filter=kernels(96,Math.min(.46,3450/rate))
   this.packet=new Int16Array(160)
 }
 push(sample){
   this.history[this.cursor++&127]=sample
   this.phase+=8000
   if(this.phase<this.rate)return null
   this.phase-=this.rate
   const taps=this.filter[Math.min(31,Math.floor(this.phase*32/8000))]
   let output=0
   for(let i=0;i<taps.length;i++)output+=taps[i]*this.history[(this.cursor-1-i)&127]
   this.packet[this.count++]=Math.max(-32768,Math.min(32767,Math.round(output*32768)))
   if(this.count!==160)return null
   this.count=0
   const ready=this.packet
   this.packet=new Int16Array(160)
   return ready
 }
}

export class PlaybackClock {
 constructor(rate){
   this.rate=rate
   this.filter=kernels(16,.46)
   this.history=new Float32Array(16)
   this.reset()
 }
 reset(){
   this.history.fill(0)
   this.phase=this.rate
   this.cursor=0
 }
 next(read){
   if(this.phase>=this.rate){
     this.phase-=this.rate
     this.history[this.cursor++&15]=read()
   }
   const taps=this.filter[Math.min(31,Math.floor(this.phase*32/this.rate))]
   this.phase+=8000
   let out=0
   for(let i=0;i<16;i++)out+=taps[i]*this.history[(this.cursor-1-i)&15]
   return out
 }
}
