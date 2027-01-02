/** 复制网站白名单到仓库外。保持已有 archive 完整，不打包工具和测试。 */
import {fileURLToPath} from 'node:url'
import {dirname,join,resolve,sep} from 'node:path'
import {lstatSync,realpathSync,readFileSync,mkdirSync,writeFileSync,renameSync,readdirSync} from 'node:fs'
import assert from 'node:assert/strict'
const ui=dirname(dirname(fileURLToPath(import.meta.url)))
const [out,seat,nginx]=process.argv.slice(2)
assert(out&&seat&&nginx&&process.argv.length===5,'用法为 node console/tools/stage-site.mjs <发布目录> <状态文件> <配置输出>')
const folder=resolve(out)
const admin=resolve(seat)
const config=resolve(nginx)
function outside(path){
 assert(!/["$\\\r\n]/.test(path),'目录包含不可用字符')
 const parent=realpathSync(dirname(path))
 assert(parent===dirname(path),'请选择实际目录')
 assert(!path.startsWith(dirname(ui)+sep),'发布路径必须在仓库外')
}
for(const p of [folder,admin,config])outside(p)
assert(lstatSync(admin).isFile(),'状态必须是本机受管电话状态文件')
mkdirSync(folder,{recursive:true,mode:0o700})
assert(lstatSync(folder).isDirectory()&&realpathSync(folder)===folder)
const dirs=JSON.parse(readFileSync(join(ui,'tools','site-files.json'),'utf8'))
assert(Array.isArray(dirs)&&dirs.length>0&&new Set(dirs).size===dirs.length)
assert(dirs.every(name=>/^[a-z][a-z-]+$/.test(name)&&!['tests','tools','archive','node_modules'].includes(name)))
assert(lstatSync(join(ui,'index.html')).isFile())
for(const name of readdirSync(folder))assert([...dirs,'index.html','archive'].includes(name),'目标必须为专用站点目录')
const sources=[]
for(const dir of dirs){
 assert(lstatSync(join(ui,dir)).isDirectory())
 const dest=join(folder,dir)
 mkdirSync(dest,{recursive:true,mode:0o700})
 assert(lstatSync(dest).isDirectory())
 for(const file of readdirSync(join(ui,dir),{withFileTypes:true})){
  assert(file.isFile()&&/^[a-z][a-z-]+\.(?:js|css|svg)$/.test(file.name),'站点包含不支持的文件')
  sources.push(join(dir,file.name))
 }
}
function atomic(filename,content){
 const next=filename+'.new-'+process.pid
 writeFileSync(next,content,{flag:'wx',mode:0o600});renameSync(next,filename)
}
for(const file of [...sources,'index.html'])atomic(join(folder,file),readFileSync(join(ui,file)))
const template=readFileSync(join(dirname(ui),'deploy','voice-center.conf.in'),'utf8')
atomic(config,template.replaceAll('@SITE@',folder).replaceAll('@SEAT@',admin))
console.log(`已暂存 ${sources.length+1} 个站点文件及本机配置。合成归档单独维护。`)
