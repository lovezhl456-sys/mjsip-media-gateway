import {mountPlayer} from '../player/player.js'
import {timeline,eventList,nearestIssue,closeEvent} from './timeline.js'
import {detailView,toolbar,verdict,transcript} from './detail.js'
import {callLink} from '../app/view.js'
import {num} from '../domain/events.js'
const q=id=>document.getElementById(id)
function ensureWithin(el,box){
 if(!el||!box)return
 const a=el.getBoundingClientRect(),b=box.getBoundingClientRect()
 if(a.top<b.top||a.bottom>b.bottom)box.scrollTop+=a.top-b.top-12
}
export function inspectCall(c,requested,s,near){
 let t=c.turns.find(item=>item.turn===requested)||c.peek
 const opt={whole:t?.turn===0,stage:'',active:t?nearestIssue(t)?.index:null}
 let player,position=t?.issue.at??0
 q('main').innerHTML=detailView(c,t,s,opt,near)
 function time(ms){
   position=ms
   const head=q('playhead')
   if(!head)return
   const rail=head.closest('.water')
   if(!(rail instanceof HTMLElement))return
   const {from,to}=rail.dataset
   const value=(ms-Number(from))/(Number(to)-Number(from))
   head.hidden=value<0||value>1
   head.style.left=100*Math.min(1,Math.max(0,value))+'%'
 }
 function reveal(){
   const box=q('events')?.querySelector('.events-list')
   ensureWithin(box?.querySelector('.active'),box)
   ensureWithin(q('turns')?.querySelector('.current'),q('turns'))
 }
 function showEvents(){
   q('events').innerHTML=eventList(c,t,opt)
   const selector=document.querySelector('select[name="stage"]')
   if(selector instanceof HTMLSelectElement)selector.value=opt.stage
   reveal()
 }
 function draw(){
   q('timeline').innerHTML=timeline(c,t,opt.whole,opt.active)
   time(position);showEvents()
 }
 function choose(value,seek=true){
   const item=c.turns.find(o=>o.turn===value)
   if(!item)return
   t=item
   opt.active=nearestIssue(t)?.index
   opt.stage=''
   history.replaceState(history.state,'',callLink(c,t.turn))
   q('turns').innerHTML=transcript(c,t)
   q('verdict').innerHTML=verdict(c,t,s)
   q('detail-bar').innerHTML=toolbar(c,s,near,t)
   if(seek){
     player?.focusTurn(t.turn);position=t.issue.at
     player?.seek(position)
   }
   draw()
 }
 function focus(e,at){
   if(e?.turn&&e.turn!==t.turn){choose(e.turn,false);player?.focusTurn(e.turn)}
   opt.active=e?.index
   if(!e||!opt.stage||!q('events').querySelector('[data-event="'+e.index+'"]'))opt.stage=''
   if(num(at)){time(at);player?.seek(at)}
   draw()
 }
 function locate(){
   opt.stage=''
   focus(nearestIssue(t),t.issue.at)
   q('evidence').scrollIntoView({block:'nearest'})
 }
 if(t){
   reveal()
   if(c.audio){
    player=mountPlayer(q('player'),c,{onTime:time,onSelect:n=>choose(n,false),at:position})
    player.focusTurn(t.turn)
   }
 }
 return {
   get turn(){return t},call:c,near,dispose:()=>player?.dispose(),
   star(){q('detail-bar').innerHTML=toolbar(c,s,near,t)},
   filter(stage){opt.stage=stage;showEvents()},
   act(button){
     const a=button.dataset
     if(a.turnChoice!==undefined)choose(Number(a.turnChoice))
     else if(a.action==='play-issue'){
       const cue=t.ackAt??t.ackSentAt
       const point=(!num(t.deliveredAt)&&num(cue))?Math.min(t.issue.at,cue):t.issue.at
       const at=Math.max(0,point-2000)
       const end=Math.max(t.issue.at,t.issue.type==='slow'?t.dominant?.to??point:point)+2000
       player?.focusTurn(t.turn);player?.playClip(at,end)
     }else if(a.action==='locate')locate()
     else if(a.zoom){opt.whole=a.zoom==='whole';opt.stage='';draw()}
     else if(a.stage){opt.stage=a.stage;showEvents();q('evidence').scrollIntoView({block:'nearest'})}
     else if(a.evidence!==undefined){
       const e=c.events.find(e=>e.index===Number(a.evidence))
       if(!e)return
       if(!e.turn)opt.whole=true
       opt.stage='';focus(e,e.at)
       q('evidence').scrollIntoView({block:'nearest'})
     }else if(a.event!==undefined){
       const e=c.events.find(e=>e.index===Number(a.event))
       if(!e)return
       focus(e,e.at)
       if(button.classList.contains('event-pin'))q('evidence').scrollIntoView({block:'nearest'})
     }else if(a.at!==undefined){
       const at=Number(a.at)
       const es=opt.whole||a.lane==='vad'?c.events:t.events
       focus(closeEvent(es,at,a.lane)||closeEvent(es,at),at)
     }
   }
 }
}
