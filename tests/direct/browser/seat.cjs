"use strict";
const {chromium}=require(process.env.PW || "playwright");
const assert=require("node:assert/strict");
const fs=require("node:fs");
const base="http://127.0.0.1:18278";
const results={errors:[],states:[]};
const write=()=>fs.writeFileSync("seat.json",JSON.stringify(results,null,2));
const waitText=(p,id,text)=>p.waitForFunction(({id,text})=>document.querySelector(id)?.textContent.includes(text),
  {id,text},{timeout:7700});
async function check(){
 const b=await chromium.launch({headless:true,executablePath:process.env.BROWSER_BIN,
  args:["--no-proxy-server","--autoplay-policy=no-user-gesture-required","--allow-loopback-in-peer-connection"]});
 try{
   // 仅替换麦克风源，各页的 SIP、录放链与网络均取实际页面。
   const setup=async frequency=>{
     const p=await b.newPage({viewport:{width:1380,height:900}});
     p.on("pageerror",e=>results.errors.push(e.message.slice(0,100)));
     p.on("requestfailed",r=>{if(!r.failure().errorText.includes("ABORTED"))results.errors.push(r.url());});
     p.on("response",r=>{if(r.status()>=400)results.errors.push([r.status(),r.url()]);});
     await p.addInitScript(freq=>{
       navigator.mediaDevices.getUserMedia=async()=>{
         const context=new AudioContext(), tone=context.createOscillator(),dest=context.createMediaStreamDestination();
         tone.frequency.value=freq;tone.connect(dest);tone.start();await context.resume();
         window.sourceAudio={context,tone};return dest.stream;
       };
     },frequency);
     return p;
   };
   const caller=await setup(470),agent=await setup(960);
   await caller.goto(base+"/mjsip-call-test/index.html?switch=direct&engine=mjsip&route=9901");
   await agent.goto(base+"/mjsip-call-test/direct/seat.html");
   for(let i=0;i<2;i++){
     const theme=await agent.evaluate(()=>document.documentElement.dataset.theme);
     assert(!await agent.evaluate(()=>document.documentElement.scrollWidth>innerWidth));
     await agent.screenshot({path:"seat-"+theme+".png"});
     await agent.click("#theme");
   }
   let requests = 0;
   agent.on("request",r=>{ if(r.url().includes("/seats/7001")) requests++; });
   await agent.fill("#key",process.env.GATEWAY_DIRECT_AGENT_KEY_7001);
   await agent.click("#login");
   await waitText(agent,"#status","等待来电");
   const auth=await agent.request.get(base+"/v1/direct/seats/7002",{headers:{Authorization:"Bearer "+process.env.GATEWAY_DIRECT_AGENT_KEY_7001}});
   assert.equal(auth.status(),403);
   results.crossSeat=403;
   // 空闲期间不能按旧的每 650ms 一次反复发请求，超时续订后仍可收到来电。
   await agent.waitForTimeout(11300);
   results.idleRequests=requests;
   assert(requests>=2 && requests<=3,"空闲请求数 "+requests);
   const invalid=await agent.request.get(base+"/v1/direct/seats/7002/next",{headers:{Authorization:"Bearer "+process.env.GATEWAY_DIRECT_AGENT_KEY_7001}});
   assert.equal(invalid.status(),403);
   const measure=async(p,target)=>{
     const freq=await p.evaluate(async()=>{
       const media=[...document.querySelectorAll("audio")].find(a=>a.srcObject);
       if(!media)throw Error("无接收音轨");
       const ctx=new AudioContext(), src=ctx.createMediaStreamSource(media.srcObject),fft=ctx.createAnalyser();
       await ctx.resume();fft.fftSize=4096;fft.smoothingTimeConstant=0;src.connect(fft);
       await new Promise(ok=>setTimeout(ok,750));
       const bins=new Float32Array(fft.frequencyBinCount);fft.getFloatFrequencyData(bins);
       let index=0;for(let i=1;i<bins.length;i++)if(bins[i]>bins[index])index=i;
       const hz=bins[index]<-60?0:Math.round(index*ctx.sampleRate/fft.fftSize);
       src.disconnect();await ctx.close();return hz;
     });
     results.states.push({target,hz:freq});write();assert(Math.abs(freq-target)<25,"expected "+target+" actual "+freq);
   };
   await caller.click("#dial");
   await caller.waitForSelector("#assistance:enabled",{timeout:7500});
   await measure(caller,470);
   await caller.click("#assistance");
   await waitText(agent,"#status","收到来电");
   await agent.click("#reject");
   await waitText(caller,"#assistance-state","回到原语音");
   await measure(caller,470);
   results.declined=true;
   async function transfer(){
      await caller.click("#assistance");
      await waitText(agent,"#status","收到来电");
      await agent.click("#accept");
      await waitText(agent,"#status","接听中");
      await waitText(caller,"#assistance-state","已接通");
      await Promise.all([measure(caller,960),measure(agent,470)]);
   }
   await transfer();
   await agent.click("#mute");
   await measure(caller,0);
   await agent.click("#mute");
   await measure(caller,960);
   await agent.click("#end");
   await waitText(caller,"#assistance-state","回到原语音");
   await measure(caller,470);
   results.resume=true;
   await transfer();
   await caller.click("#assistance");
   await waitText(caller,"#assistance-state","回到原语音");
   await measure(caller,470);
   results.recall=true;
   await transfer();
   await caller.click("#hangup");
   await waitText(agent,"#status","等待来电");
   results.released=await (await fetch(base+"/direct/status")).json();
   assert.equal(results.released.browserCalls,0);
   await agent.click("#theme");
   for (const p of [caller,agent])assert(!await p.evaluate(()=>document.documentElement.scrollWidth>innerWidth));
   assert.deepEqual(results.errors,[]);
   await agent.click("#logout");
 }finally{write();await b.close();}
}
check().catch(e=>{console.error(e.stack.slice(0,580));process.exitCode=1;});
