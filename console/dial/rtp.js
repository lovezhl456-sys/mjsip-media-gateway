// 固定 8 kHz、20 ms、单声道 G.711。序号与采样时钟独立回绕。
export function compress(sample,pt){
 if(pt===0){
   const sign=sample<0?128:0
   const value=Math.min(32635,Math.abs(sample))+132
   const exponent=24-Math.clz32(value)
   return 255^(sign|(exponent<<4)|((value>>(exponent+3))&15))
 }
 const value=sample>=0?sample:-sample-1
 const exponent=Math.max(0,24-Math.clz32(value))
 const code=(exponent<<4)|((value>>Math.max(exponent+3,4))&15)
 return (sample>=0?213:85)^code
}
export function expand(byte,pt){
 if(pt===0){
   const code=byte^255
   const value=(((code&15)*8+132)<<((code>>4)&7))-132
   return code&128?-value:value
 }
 const code=byte^85,segment=(code>>4)&7
 const value=segment?(((code&15)*16+264)<<(segment-1)):(code&15)*16+8
 return code&128?value:-value
}

export class RtpSender {
 constructor(pt,seed=crypto.getRandomValues(new Uint32Array(3))){
   this.pt=pt;this.ssrc=seed[0];this.seq=seed[1]&65535;this.ts=seed[2];this.first=true
 }
 packet(pcm,muted=false,elapsed=1){
   if(pcm.length!==160||elapsed<1)throw Error('上行帧无效')
   const packet=new ArrayBuffer(172),v=new DataView(packet)
   if(!this.first)this.ts=(this.ts+160*elapsed)>>>0
   v.setUint8(0,128);v.setUint8(1,this.pt|(this.first?128:0))
   v.setUint16(2,this.seq);v.setUint32(4,this.ts);v.setUint32(8,this.ssrc)
   this.seq=(this.seq+1)&65535;this.first=false
   for(let i=0;i<160;i++)v.setUint8(i+12,compress(muted?0:pcm[i],this.pt))
   return packet
 }
}

export class RtpReceiver {
 constructor(pt){this.pt=pt}
 receive(packet){
   const v=new DataView(packet)
   if(v.byteLength!==172||v.getUint8(0)!==128||(v.getUint8(1)&127)!==this.pt)throw Error('下行 RTP 格式错误')
   const seq=v.getUint16(2),ts=v.getUint32(4),ssrc=v.getUint32(8)
   const elapsed=(ts-this.ts)>>>0
   if(this.ssrc!=null&&(ssrc!==this.ssrc||seq!==((this.seq+1)&65535)||!elapsed||elapsed%160))throw Error('下行 RTP 顺序错误')
   this.seq=seq;this.ts=ts;this.ssrc=ssrc
   const samples=new Float32Array(160)
   for(let i=0;i<160;i++)samples[i]=expand(v.getUint8(i+12),this.pt)/32768
   return {seq,ts,ssrc,samples}
 }
}
