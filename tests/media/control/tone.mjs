// 只用于隔离网关和自建的 9902 合成电话。按该会话的实际采样率构造 20 ms 音频。
const [, , base, session, rate] = process.argv
const url = new URL(base)
if (url.hostname !== '127.0.0.1' || Number(url.port)<30000) throw Error('需要独立测试实例')
const hz=Number(rate)
const ws = new WebSocket('ws://127.0.0.1:'+url.port+'/v1/sessions/'+encodeURIComponent(session)+'/media')
let count=0, changes=0, errors=0, ticker, generation
const done=setTimeout(()=>process.exit(3),6000)
ws.onmessage=e=>{
 if(typeof e.data!=='string')return
 const event=JSON.parse(e.data)
 if (event.type==='error'){errors++;return}
 if (event.type==='generation_changed') {changes++;generation=event.generation;return}
 if (event.type!=='session_started')return
 generation=event.generation
 ticker=setInterval(()=>{
    const b=Buffer.alloc(28+hz/25)
    b.set([1,2,1,0])
    b.writeUInt32BE(generation,4)
    b.writeUInt32BE(count++,8)
    b.writeBigUInt64BE(process.hrtime.bigint(),12)
    b.writeUInt32BE(hz,20)
    b.writeUInt32BE(hz/25,24)
    for(let n=0;n<hz/50;n++)b.writeInt16LE(Math.round(7000*Math.sin(2*Math.PI*1000*n/hz)),28+n*2)
    ws.send(b)
    if(count===40){clearInterval(ticker);setTimeout(()=>ws.close(),300)}
 },20)
}
ws.onclose=event=>{clearInterval(ticker);clearTimeout(done);console.log(JSON.stringify({count,changes,errors,generation,code:event.code,reason:event.reason}))}
