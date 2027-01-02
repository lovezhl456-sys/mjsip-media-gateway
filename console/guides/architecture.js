import {esc,icon,pad} from '../app/view.js'
import {pages} from './routes.js'
import {reading,sourcePath} from './connections.js'
import {scenes,limits} from './evidence.js'

const selected=on=>on?' aria-current="true"':''
const external=(url,title)=>`<a class="text" href="${url}" target="_blank" rel="noreferrer">${esc(title)} ${icon('external',13)}</a>`
const path=(id,example)=>'#architecture/'+id+(example==='complete'?'':'?scene='+example)
const symbol=(n,size=17)=>`<span class="guide-symbol">${icon(n.icon,size)}</span>`
const nodeLink=(ctx,id)=>path(ctx.key+'/'+id,ctx.example)
const action=(ctx,n,css,content)=>`<a class="${css} ${n.kind}" href="${nodeLink(ctx,n.id)}" aria-controls="component-detail"${selected(n===ctx.active)} data-part="${n.id}">${content}</a>`

// 连接线使用各行中点，避免按屏幕绝对像素定位。两侧分别表达一帧分流和回调归并。
function bus(right){
 const lanes=[10,30,50,70,90]
 return `<svg class="flow-bus" viewBox="0 0 24 100" preserveAspectRatio="none" aria-hidden="true">
 <path d="${right?'M12 10V90 M12 50H24':'M12 10V90 M0 50H12'}"/>
 ${lanes.map(y=>`<path d="M${right?0:12} ${y}h12"/>`).join('')}</svg>`
}
function parallelGraph(ctx){
 const nodes=Object.fromEntries(ctx.map.nodes.map(n=>[n.id,n]))
 const compact=(id,name)=>action(ctx,nodes[id],'rail-node',icon(nodes[id].icon,16)+name)
 const arrow=icon('arrow',17)
 const row=(id,name,cadence,result,extra='',target='')=>{
  const n=nodes[id]
  return `<div class="flow-lane ${n.kind}" data-lane="${id}">
   ${action(ctx,n,'lane-main',symbol(n)+`<span><b>${name}</b><small>${cadence}</small></span>`)}
   <span class="lane-result">${arrow}${result}</span>
   ${extra?`<span class="lane-branch">${compact(target,extra)}</span>`:''}
   <span class="lane-tip" aria-hidden="true">${icon('next',12)}</span>
  </div>`
 }
 const gate=(id,name,sub)=>action(ctx,nodes[id],'flow-gate',`<b>${name}</b><small>${sub}</small>`)
 return `<div class="parallel-graph" role="group" aria-label="上行分流、独立判断和播放回执">
 <div class="flow-rail in"><span>上行</span>${compact('phone','SIP 接入')}${arrow}${compact('media','RTP · 20 ms')}${arrow}${compact('split','回声过滤与分流')}</div>
 <div class="flow-fan">
  <div class="flow-feed"><span>同源音频</span><small>分路处理</small></div>${bus(false)}
  <div class="flow-lanes">
   ${row('vad','WebRTC VAD','8 kHz · 每帧','起声 / 停声标记')}
   ${row('fish','Fish ATD','320 ms / 拍','声学标签与概率')}
   ${row('main','主 ASR','Qwen3-ASR','部分稿 / 定稿','TEN Q4','ten')}
   ${row('short','短段 ASR','SenseVoice · CPU','叫停 / 改口','受话人','target')}
   ${row('speaker','CAM++ 声纹','同通参考 · 按片段','相似 / 未知 / 疑似他人')}
  </div>${bus(true)}
  <div class="gates">
   ${action(ctx,nodes.loop,'flow-loop',symbol(nodes.loop,20)+'<strong>Java 通话循环</strong><small>回调逐条复核</small>')}
   ${gate('judge','句末提交','继续听 / 回答')}
   ${gate('play','播放控制','保留 / 暂停 / 撤销')}
  </div>
 </div>
 <div class="flow-rail out"><span>下行</span>${compact('reply','正文生成')}${arrow}${compact('permit','分句授权')}${arrow}${compact('tts','Kokoro 合成')}${arrow}${compact('receipt','RTP 回执')}</div>
 <div class="flow-side">${compact('cue','并行准备承接语')}<span>正文就绪即放行</span>${icon('refresh',14)}<span>下行回执更新回声参考和已播历史</span></div>
 </div>`
}

function graph(ctx){
 const {map,active}=ctx
 const byId=new Map(map.nodes.map((n,i)=>[n.id,i]))
 return `<div class="guide-map" role="group" aria-label="${map.title}">${map.nodes.map((n,i)=>{
  const wires=map.edges.filter(([a])=>a===n.id).map(([,to,label,branch])=>{
   const j=byId.get(to),dx=j%3-i%3,dy=Math.floor(j/3)-Math.floor(i/3)
   const dir=dy>0?(dx===0?'d':dx>0?'se':'sw'):dy<0?'u':dx>0?'r':'l'
   const hot=active===n||active.id===to
   return `<span aria-hidden="true" class="wire w-${dir}${branch?' branch':''}${hot?' hot':''}"><i></i><small>${label}</small></span>`
  }).join('')
  const content=symbol(n,19)+`<span><strong>${n.title}</strong><small>${n.subtitle}</small></span>`
  return `<div class="map-cell">${action(ctx,n,'guide-node',content)}${wires}</div>`
 }).join('')}</div>`
}

function detail(ctx,source){
 const {map,active:n,key}=ctx
 const filename=sourcePath(key,n.id)
 const peers=map.edges.filter(([a,b])=>a===n.id||b===n.id).map(([a,b,label])=>{
  const inbound=b===n.id
  const next=map.nodes.find(v=>v.id===(inbound?a:b))
  return `<a href="${nodeLink(ctx,next.id)}" title="${inbound?'来自':'送往'}${next.title} · ${label}" aria-label="${inbound?'来自':'送往'}${next.title} · ${label}">${icon(inbound?'prev':'next',13)}${next.title}</a>`
 })
 const doc=reading[key]
 return `<aside class="panel component-detail" id="component-detail" aria-live="polite" aria-label="组件详情">
 <header>${symbol(n,22)}<div><h2>${n.title}${n.kind==='optional'?'<em>选配</em>':''}</h2><small>${n.owner}</small></div></header>
 <dl>${[['输入与触发',n.input],['处理与输出',n.output],['失效与回退',n.fault]].map(([name,body])=>`<dt>${name}</dt><dd>${esc(body)}</dd>`).join('')}</dl>
 <div class="related"><h3>相邻组件</h3><div>${peers.join('')}</div></div>
 <div class="ref-links">${external(source+filename,filename.split('/').pop())}${external(source+doc,'技术文档')}
 ${key==='trace'&&['sdk','collector'].includes(n.id)?external('https://github.com/lovezhl456-sys/voice-trace-sdk/tree/v0.1.2','SDK 源码'):''}
 <a class="text" href="#deployment/${n.step}">部署指南 · ${pages[n.step.split('/')[1]].label} ${icon('next',13)}</a></div>
 </aside>`
}

function sequence(ctx,examples,switcher){
 const {example,key,active}=ctx
 const table=scenes[example]
 return `<section class="panel arch-section scene-panel">
 <header><h2>通话时序</h2>${switcher('场景示例',examples,example,id=>path(key+'/'+active.id,id))}</header>
 <p>沿时间向下读，同一行展示各路在该阶段的动作。选择阶段可定位到对应组件。</p>
 <table class="sequence"><thead><tr>${['阶段','通话与媒体','识别与文本','声学与旁路','Java 决策'].map(t=>`<th scope="col">${t}</th>`).join('')}</tr></thead>
 <tbody>${table.map(([label,...items],i)=>{
  const dest=items.pop()
  return `<tr><th scope="row"><a href="${path(dest,example)}"><span>${pad(i+1)}</span> ${label}${icon('next',13)}</a></th>${items.map(t=>`<td>${t}</td>`).join('')}</tr>`
 }).join('')}</tbody></table></section>`
}

export function explorer(ctx,source,examples,switcher){
 const {key,map,example}=ctx
 const optional=map.nodes.some(n=>n.kind==='optional')
 return `<div class="architecture-grid">
  <section class="panel diagram-card">
    <header><h2>${map.title}</h2><div class="guide-legend"><span>当前组件</span>${optional?'<span>选配</span>':''}</div></header>
    <p>${map.lead}</p>
    ${key==='parallel'?parallelGraph(ctx):graph(ctx)}
    <div class="map-note">${icon('info',16)}<p>${map.note}</p></div>
  </section>${detail(ctx,source)}
 </div>
 ${sequence(ctx,examples,switcher)}
 <section class="panel arch-section">
 <header><h2>${map.name} · 运行约束</h2><a class="text" href="#status">查看运行状态 ${icon('next',14)}</a></header>
 <table class="constraints"><thead><tr><th>环节</th><th>实现或接口</th><th>触发与范围</th><th>如何判断</th></tr></thead>
 <tbody>${limits[key].map(([label,component,rule,explanation,dest])=>`<tr><th scope="row"><a href="${path(dest,example)}">${label}${icon('next',13)}</a></th><td>${component}</td><td>${rule}</td><td>${explanation}</td></tr>`).join('')}</tbody></table></section>`
}

export function findComponent(maps,loc,modal){
 const rows=Object.entries(maps).flatMap(([key,map])=>map.nodes.map(n=>({key,map,n})))
 const search=`<label class="lookup">${icon('search')}<input type="search" placeholder="输入组件、模型、端口或类名" aria-label="搜索组件" autofocus></label><div class="found"></div>`
 modal('定位架构组件',search)
 const searchField=document.querySelector('#dialog .lookup input'),box=document.querySelector('#dialog .found')
 if(!(searchField instanceof HTMLInputElement&&box instanceof HTMLElement))return
 const input=searchField
 function show(){
  const query=input.value.trim().toLowerCase()
  const matches=rows.filter(({key,n,map})=>
   [n.title,n.subtitle,n.owner,map.name,sourcePath(key,n.id).split('/').pop(),n.input,n.output,n.fault].join(' ').toLowerCase().includes(query))
  box.innerHTML=matches.map(({key,n,map})=>`<a href="${path(key+'/'+n.id,Object.hasOwn(scenes,loc.topic)?loc.topic:'complete')}">${symbol(n)}<div><strong>${n.title}</strong><small>${n.owner}</small></div><span>${map.name}</span>${icon('next',14)}</a>`).join('')||'<p>未找到匹配组件。试试 ASR、CAM++ 或 19384。</p>'
  box.scrollTop=0
 }
 input.oninput=show
 input.onkeydown=e=>{if(e.key==='Enter'&&!e.isComposing)box.querySelector('a')?.click()}
 box.onclick=e=>{
  if(!(e.target instanceof Element))return
  const a=e.target.closest('a')
  if(!a)return
  input.closest('dialog').close()
  window.scrollTo(0,0)
 }
 show()
 input.focus()
}
