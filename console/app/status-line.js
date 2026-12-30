import {freshSeat} from './data.js'
import {esc,dateTime} from './view.js'
import {statusName} from '../domain/events.js'
export function seatStatus(s){
 const seat=s.seat,valid=freshSeat(seat)
 const busy=valid&&(seat.phase==='busy'||seat.phase==='ready'&&(seat.calls>0||s.live?.pending?.some(c=>c.status==='live')))
 const ready=valid&&seat.phase==='ready'&&!busy
 const conflict=valid&&['failed','stopped'].includes(seat.phase)&&/评测.{0,14}(占用|冲突|使用中)/.test(seat.message||'')
 const label=!valid?(seat?'状态过期':'未连接'):conflict?'评测占用':busy?(seat.calls?'通话中':'席位忙'):ready?'可接听':statusName(seat.phase)
 return `<a class="status ${busy?'busy':ready?'ready':''}" href="#status" title="查看运行状态">
 9989 ${label}</a>`
}
export function summaryLine(s){
 const {seat,live}=s,fresh=freshSeat(seat)
 if(!fresh)return '日常 9989 · 接听状态待核对'
 const last=seat.localChecked?'上次自检 '+dateTime(seat.localChecked):'暂无自检回执'
 const available=seat.phase==='ready'&&!seat.calls&&!live?.pending?.some(c=>c.status==='live')
 const info=available?'空闲 1 席':['ready','busy'].includes(seat.phase)?'席位占用':statusName(seat.phase)
 const release=live?.release?' · '+esc(live.release.slice(0,8)):''
 const ack=seat.components?.ack?.state
 return `${info} · ${last}${release}${ack?' · 承接语'+esc(ack):''}`
}
