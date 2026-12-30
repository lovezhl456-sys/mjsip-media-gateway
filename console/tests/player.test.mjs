import assert from 'node:assert/strict'
import test from 'node:test'
import {peaks, sections, stamp, turnAt, turnList} from '../player/timeline.js'
import {loadStereo} from '../player/audio.js'

test('每路峰值独立，静音不会产生波形', () => {
  assert.deepEqual([...peaks(new Float32Array([0,0,-.5,.25,0,0,.25,1]),4)], [0,.5,0,1])
  assert.deepEqual([...peaks(new Float32Array(100),3)], [0,0,0])
  assert.equal(stamp(75000.3), '01:15.00')
})

test('实收终点与提问、承接、完整句区分，允许下一轮与当前轮重叠', () => {
  const turns = turnList([
    {turn:2,startAt:1400},
    {turn:1,startAt:0,endAt:500,ackAt:620,ackEndAt:810,replyAt:950,receivedEndAt:1630,
      sentences:[{startAt:950,endAt:1260},{startAt:1260,endAt:null}]},
    {turn:0,startAt:700}
  ])
  assert.equal(turnAt(turns,1399).turn,1)
  assert.equal(turnAt(turns,1400).turn,2)
  const found = sections(turns,turns[0],1800,{start:1650,end:3000})
  assert.deepEqual(found.map(x=>[x.id,x.start,x.end]), [
    ['turn',0,1630],['question',0,500],['ack',620,810],['tail',950,1630],
    ['sentence-0',950,1260],['custom',1650,1800]
  ])
})

test('缺失的时间保留为空，不用已发事件猜测实收', () => {
  const turns = turnList([{turn:1,startAt:100,endAt:null,replyAt:null},{turn:2,startAt:800}])
  assert.deepEqual(sections(turns,turns[0],1500).map(x=>[x.id,x.start,x.end]), [['turn',100,800]])
  assert.deepEqual(sections([],null,1500).map(x=>x.id),['full'])
})

test('读取前拒绝跨站、目录回退及非录音接口', async () => {
  for (const path of ['https://invalid.example/a.wav','//other/x','../call.wav','archive/audio/..%2fa.wav',
      'api/recording/unknown.wav','archive/audio/audio.wav?file=1','javascript:alert(1)']) {
    await assert.rejects(loadStereo(path), /path/)
  }
})
