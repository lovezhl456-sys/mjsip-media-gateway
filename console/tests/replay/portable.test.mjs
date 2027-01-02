import {test} from 'node:test'
import assert from 'node:assert/strict'
import {assembleRows} from '../../tools/import-replays.mjs'
import {digest} from '../../tools/replay-sources.mjs'
import {eligible,monoCaller} from '../../trace/retest.js'
import {analyze} from '../../domain/diagnosis.js'
import {baselineFor} from '../../domain/explanation.js'
import {miniature} from './fixture.mjs'

test('小型回放经过实际导入和诊断，保留空答、截断与同题差异',()=>{
 const {archive}=assembleRows(miniature())
 const calls=archive.calls.map(c=>analyze(c))
 assert.equal(calls.length,2)
 assert.equal(calls.flatMap(c=>c.turns).length,4)
 assert.equal(archive.summary.truncated,1)
 const current=calls.find(c=>c.variant==='candidate')
 assert.equal(current.turns[0].issue.type,'empty')
 assert.equal(current.turns[1].wait,520)
 const pair=baselineFor({calls},current,current.turns[1])
 assert.match(pair.text,/晚 220 ms.*缩短 20 ms.*增加 240 ms/)
})

test('小型双轨导出逐样本保留左轨且排除右轨',()=>{
 const {archive,audio}=assembleRows(miniature())
 for(const call of archive.calls){
   const input=audio.get(call.id)
   assert.ok(eligible(call))
   assert.equal(digest(input),call.audioSha256)
   const mono=Buffer.from(monoCaller(input.buffer.slice(input.byteOffset,input.byteOffset+input.length)))
   assert.equal(mono.readUInt16LE(22),1)
   assert.equal((mono.length-44)*2,input.length-44)
   for(let i=44,j=44;i<input.length;i+=4,j+=2)assert.equal(mono.readInt16LE(j),input.readInt16LE(i))
 }
})

test('重复通话、表格与实收不符时拒绝生成归档',()=>{
 const content=miniature()
 content.rows[0].row.首问正文=0
 assert.throws(()=>assembleRows(content),/首问正文/)
 const sample=miniature()
 sample.rows[1]=sample.rows[0]
 assert.throws(()=>assembleRows(sample))
})
