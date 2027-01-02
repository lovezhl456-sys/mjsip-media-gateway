"use strict";
// 通过同一 Java HTTP 入口运行语音中控实际自检模块，不申请浏览器麦克风权限。
const {chromium}=require(process.env.PW||"playwright")
const fs=require("node:fs")
const assert=require("node:assert/strict")
const origin="http://127.0.0.1:18278"
async function test(){
 const browser=await chromium.launch({headless:true,executablePath:process.env.BROWSER_BIN,
    args:["--no-proxy-server","--autoplay-policy=no-user-gesture-required"]})
 try{
   const page=await browser.newPage()
   let snapshot
   page.on("response",async res=>{
     if(res.url().endsWith("/operations/rtc")&&res.ok()&&res.request().postDataJSON()?.action==="finish"){
       snapshot=await res.json().catch(()=>null)
       if(snapshot)fs.writeFileSync("last-media.json",JSON.stringify(snapshot,null,2))
     }
   })
   await page.goto(origin+"/direct/status")
   const report=await page.evaluate(async()=>{
     const {checkAudio}=await import("/control/rtc.js")
     const api="/v1/operations/"
     const headers={"X-Voice-Console":"1","Content-Type":"application/json"}
     const data=await (await fetch(api+"workspace",{headers})).json()
     const post=body=>fetch(api+"rtc",{method:"POST",headers,body:JSON.stringify(body)})
     const denied=await post({action:"configuration"})
     headers["X-Voice-Operation"]=data.ticket
     const invalid=await post({action:"open",sdp:"invalid"})
     const empty=await post({action:"finish",id:"unknown"})
     const request=async body=>{
       const res=await post(body)
       if(!res.ok)throw Error(body.action+" "+res.status+" "+(await res.json()).error)
       if(res.headers.get("cache-control")!=="no-store")throw Error("缓存策略异常")
       return res.json()
     }
     const steps=[]
     const results=[]
     const mode=data.media.rtc.mode
     const activeBefore=(await (await fetch("/direct/status")).json()).freeMediaSlots
     for(let i=0;i<2;i++){
       results.push(await checkAudio(request,mode,new AbortController().signal,s=>steps.push(s)))
     }
     const current=(await (await fetch("/direct/status")).json()).freeMediaSlots
     return {mode,denied:denied.status,invalid:invalid.status,empty:empty.status,activeBefore,current,results,steps}
   })
   fs.writeFileSync("rtc.json",JSON.stringify(report,null,2))
   assert.equal(report.denied,403)
   assert.equal(report.invalid,422)
   assert.equal(report.empty,409)
   assert.equal(report.activeBefore,report.current)
   assert.equal(report.mode,process.env.RTC_RELAY_REQUIRED?"relay":"local")
   for(const r of report.results){
     if(process.env.RTC_RELAY_REQUIRED)assert.equal(r.path,"TURN 中继")
     else assert(["主机直连","对端发现"].includes(r.path),r.path)
     assert(r.received>5&&r.sent>5&&r.returned>5)
   }
   console.log("WebRTC 音频自检",report.mode,report.results.map(r=>[r.codec,r.received,r.returned]))
 }finally{await browser.close()}
}
test().catch(error=>{console.error(error.stack?.slice(0,540));process.exitCode=1})
