"use strict";
const {chromium}=require(process.env.PW || "playwright");
const assert=require("node:assert/strict");
const fs=require("node:fs");
const mode=process.argv[2];
const local="http://127.0.0.1:18278";
const main=mode==="portal"?"http://127.0.0.1:8080":local;
const pageUrl=main+"/mjsip-call-test/index.html?switch=direct&engine=mjsip&route=";
const result={calls:[],errors:[]};
const save=()=>fs.writeFileSync(mode+".json",JSON.stringify(result,null,2));

async function verify(){
 const browser=await chromium.launch({headless:true,executablePath:process.env.BROWSER_BIN,
   args:["--use-fake-device-for-media-stream","--use-fake-ui-for-media-stream","--no-proxy-server",
     "--autoplay-policy=no-user-gesture-required","--allow-loopback-in-peer-connection"]});
 try{
   const p=await browser.newPage({viewport:{width:1440,height:930}});
   p.on("pageerror",e=>result.errors.push(e.message.slice(0,180)));
   p.on("console",m=>{if(m.type()==="error")result.errors.push(m.text().slice(0,120));});
   p.on("requestfailed",r=>{if(!r.failure().errorText.includes("ABORTED"))result.errors.push(r.url());});
   p.on("response",r=>{if(r.status()>=400)result.errors.push(r.status()+" "+r.url());});
   p.on("websocket",ws=>{
     result.calls.push(ws.url());
     ws.on("framereceived",f=>{
       if(typeof f.payload!=="string")return;
       if(f.payload.startsWith("SIP/2.0 200")&&f.payload.includes("m=audio")){
          result.sdp=f.payload.split("\r\n").filter(x=>/^m=audio |^a=rtpmap:/.test(x));
       }
     });
   });
   if(["page","portal","peer"].includes(mode)){
     for(const test of mode==="portal"?["echo-tone"]:["echo-tone","echo-speech"]){
       await p.goto(mode==="peer"?pageUrl+"9921&case=active-"+test:pageUrl+"9901&case="+test);
       await p.locator("#run-probe").click({timeout:6900});
       if(mode==="peer"){
          await p.waitForFunction(()=>document.getElementById("audio-status").textContent.includes("收发"),null,{timeout:6000});
          const legs=await Promise.all([local,"http://127.0.0.1:18431"].map(async url=>(await fetch(url+"/v1/sessions")).json()));
          result.legs=legs.map(rows=>rows.map(x=>[x.called_number,x.codec,x.local_rtp_address,x.remote_rtp_address]));
          assert(legs.every(rows=>rows.length===1&&rows[0].called_number==="9921"));save();
       }
       await p.waitForFunction(()=>/通话已结束|失败/.test(document.querySelector("#probe-status").textContent),null,{timeout:55000});
       result[test]=await p.locator("#probe-status").innerText();
       assert.match(result[test],/完成，/);
       assert.equal(await p.locator("#sip-switch").inputValue(),"direct");
       assert.equal(await p.locator("#voice-engine").inputValue(),mode==="peer"?"active-call":"mjsip");
       assert(await p.locator('input[value="9900"]').isDisabled());
       const status=await (await fetch(local+"/direct/status")).json();
       assert.equal(await p.locator('input[value="9904"]').isDisabled(), !status.routes.includes("9904"));
       assert.equal(await p.locator('input[value="9989"]').isDisabled(), !status.routes.includes("9989"));
       assert(!await p.evaluate(()=>document.documentElement.scrollWidth>innerWidth));
       if(mode==="portal")for(const theme of ["light","dark"]){
         await p.selectOption("#theme",theme);
         assert(await p.evaluate(theme=>document.documentElement.dataset.theme===theme,theme));
         await p.screenshot({path:"portal-"+theme+".png"});
       }
     }
     assert(result.calls.length>0&&result.calls.every(url=>url==="ws://127.0.0.1:18278/direct/sip"));
   }else{
     await p.goto(pageUrl+"9901");
     await p.waitForFunction(()=>!document.querySelector("#dial").disabled,null,{timeout:5300});
     result.media=await p.evaluate(async({local,mode})=>{
       const delay=ms=>new Promise(ok=>setTimeout(ok,ms));
       const wait=async f=>{for(let i=0;i<130;i++){if(f())return;await delay(50);}throw Error("等待媒体超时");};
       const id="probe-"+crypto.randomUUID().replaceAll("-","");
       const ctx=new AudioContext();await ctx.resume();
       const mic=ctx.createMediaStreamDestination();
       const ua=new SIP.UserAgent({uri:SIP.UserAgent.makeURI("sip:probe@127.0.0.1"),
          logLevel:"error",logConfiguration:false,transportOptions:{server:local.replace("http:","ws:")+"/direct/sip"},
          sessionDescriptionHandlerFactory:SIP.Web.defaultSessionDescriptionHandlerFactory(()=>Promise.resolve(mic.stream.clone())),
          sessionDescriptionHandlerFactoryOptions:{iceGatheringTimeout:1800,peerConnectionConfiguration:{iceServers:[]}}});
       const diag={digits:[],tokens:[],incomingFrames:0};
       await ua.start();
       try{
         const start=async pair=>{
           const target=SIP.UserAgent.makeURI("sip:"+(mode==="keys"?"9904":"9905")+"@127.0.0.1");
           const headers=["X-Mjsip-Probe: "+id];
           if(pair)headers.push("X-Mjsip-Translation: "+pair);
           const sess=new SIP.Inviter(ua,target,{extraHeaders:headers,sessionDescriptionHandlerOptions:{constraints:{audio:true,video:false}}});
           await sess.invite({requestDelegate:{onReject:r=>diag.rejected=r.message.statusCode}});
           await wait(()=>["Established","Terminated"].includes(sess.state));
           return sess;
         };
         if(mode==="captions"){
           const bad=await start("zh,zh");
           if(bad.state!=="Terminated"||diag.rejected!==488)throw Error("语言错误未拒绝");
         }
         const s=await start(mode==="captions"?"zh,en":undefined);
         if(s.state!=="Established")throw Error("接通失败 "+diag.rejected);
         const pc=s.sessionDescriptionHandler.peerConnection;
         await wait(()=>pc.connectionState==="connected");
         const audio=document.createElement("audio");
         audio.srcObject=new MediaStream(pc.getReceivers().map(r=>r.track));await audio.play();
         const osc=ctx.createOscillator();
         if(mode==="keys"){
           osc.connect(mic);osc.start();
           const tap=new WebSocket(local.replace("http:","ws:")+"/v1/sessions/"+id+"/media");
           tap.onmessage=e=>{if(typeof e.data==="string"){const d=JSON.parse(e.data);if(d.digit)diag.digits.push(d.digit);}else{diag.incomingFrames++;}};
           await wait(()=>tap.readyState===1);
           const keys=pc.getSenders().find(x=>x.dtmf?.canInsertDTMF)?.dtmf;
           if(!keys)throw Error("DTMF 未协商");
           keys.ontonechange=e=>diag.tokens.push(e.tone);
           await delay(400);keys.insertDTMF("11#*07",145,80);await delay(2600);
           diag.packets=[...(await pc.getStats()).values()].find(r=>r.type==="outbound-rtp")?.packetsSent;
           osc.stop();tap.close();
         }else{
           await delay(600);osc.connect(mic);osc.start();await delay(950);osc.stop();
           await delay(1300);
           diag.translation=await (await fetch(local+"/direct/probes/"+id+"/translation")).json();
           const stat=[...(await pc.getStats()).values()].find(r=>r.type==="inbound-rtp");
           diag.energy=stat?.totalAudioEnergy;
         }
         const stats=await pc.getStats();
         const outbound=[...stats.values()].find(x=>x.type==="outbound-rtp"&&x.kind==="audio");
         diag.encoded=stats.get(outbound?.codecId)?.mimeType;
         await s.bye();await delay(280);return diag;
       }finally{await ua.stop();await ctx.close();}
     },{local,mode});
     if(process.env.MJSIP_TEST_MEDIA_ENGINE==="1")assert.equal(result.media.encoded?.toLowerCase(),"audio/opus");
     if(mode==="keys")assert.equal(result.media.digits.join(""),"11#*07");
     if(mode==="captions"){
       assert.deepEqual(result.media.translation.map(t=>t.text),["星期五三点。","Friday","at three."]);
       assert(result.media.energy>0.001);
     }
   }
   assert.deepEqual(result.errors,[]);
 }finally{save();await browser.close();}
}
verify().catch(e=>{console.error(e.stack?.slice(0,520));process.exitCode=1;});
