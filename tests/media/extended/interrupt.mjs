// 在同一 WebSocket 上连续发错再打断。新代次必须紧接初值，否则错误请求有副作用。
import assert from 'node:assert/strict'

const base=new URL(process.argv[2])
assert.equal(base.hostname,'127.0.0.1')
base.protocol='ws:'
base.pathname='/v1/sessions/contract/media'
const client=new WebSocket(base)
const invalid=['{"type":"interrupt","generation":4.7}','{"type":"interrupt","generationId":77}',
 '{"type":"interrupt","generation":"4"}','{"type":"interrupt","generation":4,"generation":4}',
 '{"type":"interrupt","generation":null}','{"type":"interrupt","generation":0}',
 '{"type":"interrupt","reason":false}','{"type":"interrupt"}{}','{"type":"interrupt","generation":8}']
const timeout=setTimeout(()=>{throw Error('missing Agent reply')},6500)
let index=-1
client.onmessage=packet=>{
 if(typeof packet.data!=='string')return
 const row=JSON.parse(packet.data)
 if(index<0){
   assert.equal(row.type,'session_started')
   assert.equal(row.generation,3)
 }else if(index<invalid.length){
   assert.equal(row.type,'error',invalid[index])
   assert.ok(row.error)
 }else{
   assert.deepEqual(row,{type:'generation_changed',session_id:'contract',generation:4,reason:'agent'})
   client.close()
   return
 }
 index++
 client.send(invalid[index]??'{"type":"interrupt","reason":"agent"}')
}
client.onclose=()=>{
 clearTimeout(timeout)
 assert.equal(index,invalid.length)
 console.log(JSON.stringify({invalid:index,next:4}))
}
