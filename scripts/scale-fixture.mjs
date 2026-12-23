// Invoked only by the disposable MySQL harness. Never inherit a runtime database or JWT key.
import {spawn} from 'node:child_process'
import {once} from 'node:events'
import {join,delimiter,resolve} from 'node:path'
import assert from 'node:assert/strict'

const [scratch,mysql,port,esPort,offset,rows,clients,rounds]=process.argv.slice(2)
const root=resolve(process.env.CI_BUILD_ROOT||'.')
const env=Object.fromEntries(Object.entries(process.env).filter(([key])=>
  /^(PATH|JAVA_HOME|HOME|USERPROFILE|SYSTEMROOT|WINDIR|TEMP|TMP|LANG|COMSPEC|PATHEXT)$/i.test(key)))
assert.ok(process.env.CI_MYSQL_PASSWORD&&/^\d+$/.test(port)&&/^\d+$/.test(esPort))
Object.assign(env,{ASAP_MODE:'local',ASAP_BIND:'127.0.0.1',ASAP_DATA_DIR:scratch,
  ASAP_SEED:'false',ASAP_DB_MIGRATE:'false',ASAP_ENABLE_LIVE_SOURCES:'false',
  ASAP_DB_URL:'jdbc:mysql://127.0.0.1:'+port+'/asap_test?sslMode=DISABLED&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&rewriteBatchedStatements=true',
  ASAP_DB_USER:'asap_demo',ASAP_DB_PASSWORD:process.env.CI_MYSQL_PASSWORD,
  ASAP_CSS_URL:'http://127.0.0.1:'+esPort,ASAP_CSS_INDEX:'asap-scale-v1',
  CI_BUILD_ROOT:root,CI_PORT_OFFSET:offset,SCALE_MYSQL:mysql,SCALE_REPORT:join(scratch,'metrics.json')})
const running=new Set()
async function run(command,args,extra={},cwd=scratch){
  const child=spawn(command,args,{cwd,env:{...env,...extra},stdio:'inherit',windowsHide:true})
  running.add(child)
  const [code]=await once(child,'exit')
  running.delete(child)
  assert.equal(code,0,command+' failed')
}
function stop(){for(const child of running)child.kill()}
for(const signal of ['SIGTERM','SIGINT'])process.once(signal,stop)
try{
  const css=env.ASAP_CSS_URL
  assert.equal((await fetch(css).then(r=>r.json())).cluster_name,'asap-scale-synthetic')
  assert.equal((await fetch(css+'/'+env.ASAP_CSS_INDEX,{method:'HEAD'})).status,404,'Use a new scratch index')
  await run('java',['-Xmx128m','-jar',join(root,'data-executor/target/asap-data-executor.jar')],
    {ASAP_DB_MIGRATE:'true',ASAP_MIGRATE_ONLY:'true'})
  await run('jar',['xf',join(root,'online/target/asap-online.jar'),'BOOT-INF/lib'])
  const cp=[join(root,'core/target/test-classes'),join(scratch,'BOOT-INF/lib/*')].join(delimiter)
  const generate=(name,heap)=>run('java',['-XX:ActiveProcessorCount=5','-Xmx'+heap+'m','-cp',cp,
    'asap.'+name,rows,join(scratch,'index')])
  await Promise.all([generate('ScaleFixture',384),generate('ScaleIndex',128)])
  await run(process.execPath,['scripts/scale-load.mjs',rows,clients,rounds],{},process.cwd())
  console.log('Report:',env.SCALE_REPORT)
}finally{stop()}
