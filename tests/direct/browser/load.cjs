"use strict";
// 真实浏览器同时发起多条独立 WebRTC 会话。每条只接受自己的返听频率。
const {chromium}=require(process.env.PW || "playwright");
const fs=require("node:fs");
const assert=require("node:assert/strict");
const base="http://127.0.0.1:18278";
const count=Number(process.env.RTC_LOAD||8);
const seconds=Number(process.env.RTC_SECONDS||30);
assert(Number.isInteger(count)&&count>=1&&count<=12&&seconds>=10&&seconds<=1800);

async function run(){
 const browser=await chromium.launch({headless:true,executablePath:process.env.BROWSER_BIN,
    args:["--no-proxy-server","--autoplay-policy=no-user-gesture-required","--allow-loopback-in-peer-connection"]});
 try {
   const page=await browser.newPage();
   await page.goto(base+"/direct/status");
   await page.addScriptTag({path:process.env.SIPJS});
   const result=await page.evaluate(async({count,seconds,base})=>{
     const ctx=new AudioContext({sampleRate:48000});await ctx.resume();
     const delay=ms=>new Promise(ok=>setTimeout(ok,ms));
     const measure=async item=>{
       const bins=new Float32Array(item.fft.frequencyBinCount);
       item.fft.getFloatFrequencyData(bins);
       let bin=0;
       for(let i=1;i<bins.length;i++)if(bins[i]>bins[bin])bin=i;
       return bins[bin]<-60?0:Math.round(bin*ctx.sampleRate/item.fft.fftSize);
     };
     const open=async i=>{
       const freq=400+i*175;
       const osc=ctx.createOscillator(),gain=ctx.createGain(),mic=ctx.createMediaStreamDestination();
       osc.frequency.value=freq;gain.gain.value=.28;
       osc.connect(gain);gain.connect(mic);osc.start();
       const dial={i,freq,hz:[]};
       const options=await fetch(base+"/direct/ice",{method:"POST",headers:{"X-Voice-ICE":"1"}});
       if(!options.ok||options.headers.get("cache-control")!=="no-store")throw Error("ICE 配置未获授权");
       const peerConnectionConfiguration=await options.json();
       const ua=new SIP.UserAgent({uri:SIP.UserAgent.makeURI("sip:load-"+i+"@127.0.0.1"),
         logLevel:"error",logConfiguration:false,transportOptions:{server:base.replace("http:","ws:")+"/direct/sip"},
         sessionDescriptionHandlerFactory:SIP.Web.defaultSessionDescriptionHandlerFactory(()=>Promise.resolve(mic.stream.clone())),
         sessionDescriptionHandlerFactoryOptions:{iceGatheringTimeout:2200,peerConnectionConfiguration}});
       await ua.start();
       const session=new SIP.Inviter(ua,SIP.UserAgent.makeURI("sip:9901@127.0.0.1"),{
         sessionDescriptionHandlerOptions:{constraints:{audio:true,video:false}}});
       const start=performance.now(),elapsed=()=>Math.round(performance.now()-start);
       await session.invite({requestDelegate:{onReject:r=>dial.rejected=r.message.statusCode}});
       while(session.state!=="Established"){
         if(dial.rejected||elapsed()>8000)throw Error("建呼失败 "+JSON.stringify(dial));
         await delay(10);
       }
       dial.establishedMs=elapsed();
       const pc=session.sessionDescriptionHandler.peerConnection;
       const audio=new Audio();
       audio.srcObject=new MediaStream(pc.getReceivers().map(r=>r.track));
       await audio.play();
       const fft=ctx.createAnalyser();fft.fftSize=2048;fft.smoothingTimeConstant=0;
       const input=ctx.createMediaStreamSource(audio.srcObject);input.connect(fft);
       const item={pc,session,ua,fft,audio,input,dial,osc};
       while(Math.abs(await measure(item)-freq)>35) {
         if(elapsed()>8500) throw Error("未听到本路信号 "+i);
         await delay(20);
       }
       dial.firstMatchMs=elapsed();
       return item;
     };
     const calls=await Promise.all(Array.from({length:count},(_,i)=>open(i)));
     const admitted=await (await fetch(base+"/direct/status")).json();
     for(let i=0;i<seconds;i++){
       await delay(1000);
       for(const call of calls)call.dial.hz.push(await measure(call));
     }
     for(const call of calls) {
       const stats=await call.pc.getStats(), all=[...stats.values()];
       const stat=all.find(s=>s.type==="inbound-rtp");
       const transport=all.find(s=>s.type==="transport" && s.selectedCandidatePairId);
       const pair=stats.get(transport?.selectedCandidatePairId);
       const local=stats.get(pair?.localCandidateId);
       if(pair?.state!=="succeeded"||!local)throw Error("缺少实际选路记录");
       call.dial.candidate=local.candidateType;
       call.dial.protocol=local.relayProtocol||local.protocol;
       const {packetsReceived,packetsLost,concealedSamples,jitter}=stat;
       Object.assign(call.dial,{packetsReceived,packetsLost,concealedSamples,jitter,
          connected:call.pc.connectionState==="connected"});
     }
     await Promise.all(calls.map(async c=>{
       await c.session.bye();c.osc.stop();c.input.disconnect();await c.ua.stop();
     }));
     await ctx.close();await delay(600);
     const ended=await (await fetch(base+"/direct/status")).json();
     return {admitted,ended,seconds,calls:calls.map(c=>c.dial)};
   },{count,seconds,base});
   fs.writeFileSync("load.json",JSON.stringify(result,null,2));
   assert.equal(result.admitted.browserCalls,count);
   assert.equal(result.ended.browserCalls,0);
   assert.equal(result.admitted.freeMediaSlots+count,result.ended.freeMediaSlots);
   for(const r of result.calls){
     if(process.env.RTC_RELAY_REQUIRED==="1")assert.equal(r.candidate,"relay");
     else assert(["host","prflx"].includes(r.candidate),r.candidate);
     assert(r.connected&&r.packetsReceived>=seconds*48);
     assert.equal(r.packetsLost,0);
     assert(r.hz.every(h=>Math.abs(h-r.freq)<35),JSON.stringify(r));
   }
   console.log("WebRTC",count,seconds,"PASS");
 }finally{await browser.close();}
}
run().catch(e=>{console.error(e.stack?.slice(0,400));process.exitCode=1;});
