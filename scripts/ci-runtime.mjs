// Integration tests for the actual five packaged Spring services, with an isolated JDK gateway.
import assert from 'node:assert/strict'
import {spawn} from 'node:child_process'
import {once} from 'node:events'
import {access,mkdir,mkdtemp,rm,writeFile} from 'node:fs/promises'
import {createServer} from 'node:net'
import {tmpdir} from 'node:os'
import {delimiter,join,relative,resolve} from 'node:path'
import {setTimeout as delay} from 'node:timers/promises'

const root=resolve(process.env.CI_BUILD_ROOT||'.')
const jar=name=>join(root,name,'target','asap-'+name+'.jar')
const offset=Number(process.env.CI_PORT_OFFSET||27000)
assert.ok(Number.isInteger(offset)&&offset>=0&&offset<60000)
const roles=['online','search','crawl-control','crawl-executor','data-executor','gateway']
const port=i=>offset+(i===5?4320:4331+i)
const origin='http://127.0.0.1:'+port(5)
const mysql=process.argv.includes('--mysql')
const agent=process.env.CI_JACOCO_AGENT
const coverage=join(root,'target/coverage')
// Keep the checkout's non-ASCII parent path out of the native Java agent options on Windows.
const instrument=name=>agent?['-javaagent:'+agent+'=destfile='+relative(process.cwd(),join(coverage,name+'.exec'))+',includes=asap.*,append=false']:[]
const children=new Set()
const services=new Set()
const dir=await mkdtemp(join(tmpdir(),'asap-ci-'))
const env=Object.fromEntries(Object.entries(process.env).filter(([k])=>
  /^(PATH|JAVA_HOME|HOME|USERPROFILE|SYSTEMROOT|WINDIR|TEMP|TMP|LOCALAPPDATA|APPDATA|COMSPEC|LANG|LC_ALL|PATHEXT|PROGRAMFILES(\(X86\))?)$/i.test(k)))
Object.assign(env,{ASAP_MODE:'local',ASAP_SEED:'true',ASAP_BIND:'127.0.0.1',ASAP_DATA_DIR:dir,
  ASAP_ORIGIN:origin,ASAP_PORT_OFFSET:String(offset),ASAP_ENABLE_LIVE_SOURCES:'false',
  ASAP_SITE_DIR:resolve('web/dist'),ASAP_BLOB_MODE:'file',ASAP_DB_MIGRATE:'false',
  SPRING_MAIN_BANNER_MODE:'off',LOGGING_LEVEL_ROOT:'WARN'})
if(mysql){
  const dbPort=Number(process.env.CI_MYSQL_PORT)
  assert.ok(Number.isInteger(dbPort)&&dbPort>1024&&dbPort<=65535&&process.env.CI_MYSQL_PASSWORD,
    'Provide the disposable MySQL service through CI_MYSQL_PORT and CI_MYSQL_PASSWORD')
  Object.assign(env,{ASAP_DB_USER:'asap_demo',ASAP_DB_PASSWORD:process.env.CI_MYSQL_PASSWORD,
    ASAP_DB_URL:'jdbc:mysql://127.0.0.1:'+dbPort+'/asap_test?sslMode=DISABLED&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai'})
}
function launch(command,args,extra={},cwd=process.cwd()){
  const child=spawn(command,args,{env:{...env,...extra},cwd,stdio:'inherit',windowsHide:true})
  children.add(child)
  child.once('exit',()=>children.delete(child))
  return child
}
async function run(command,args,extra,cwd){
  const child=launch(command,args,extra,cwd)
  const [code]=await once(child,'exit')
  assert.equal(code,0,command+' '+args.at(-1)+' failed')
}
async function stop(){
  if(agent)await writeFile(join(dir,'stop'),'')
  await Promise.all([...children].map(async child=>{
    const exited=once(child,'exit')
    if(!agent||!services.has(child))child.kill()
    const timer=setTimeout(()=>child.kill('SIGKILL'),20000)
    try{await exited}finally{clearTimeout(timer)}
  }))
}
for(const signal of ['SIGINT','SIGTERM'])process.once(signal,()=>stop().finally(()=>process.exit(1)))
try{
  if(agent){
    await access(agent)
    await mkdir(coverage,{recursive:true})
    env.CI_STOP_FILE=join(dir,'stop')
  }
  await access(env.ASAP_SITE_DIR+'/index.html')
  // Fail before mutating anything if a developer service is already bound to a test port.
  for(let i=0;i<roles.length;i++){
    const probe=createServer()
    probe.listen(port(i),'127.0.0.1')
    await once(probe,'listening')
    await new Promise(done=>probe.close(done))
  }
  await run('jar',['xf',jar('online'),'BOOT-INF/lib'],{},dir)
  const cp=[join(root,'core/target/test-classes'),join(dir,'BOOT-INF/lib/*')].join(delimiter)
  if(mysql){
    for(let attempt=0;attempt<2;attempt++)
      await run('java',[...instrument('migration'+attempt),'-jar',jar('data-executor')],{ASAP_DB_MIGRATE:'true',ASAP_MIGRATE_ONLY:'true'})
    console.log('PASS Flyway migration and repeat startup')
  }
  for(const [i,role] of roles.entries()){
    const module=role==='search'?'search-service':role
    const args=role==='gateway'
      ?['-cp',cp,...(agent?['ci.CoveredMain']:[]),'asap.PortableMain','gateway']
      :agent?['-cp',[join(root,'core/target/test-classes'),jar(module)].join(delimiter),
        'ci.CoveredMain','org.springframework.boot.loader.launch.JarLauncher']:['-jar',jar(module)]
    const child=launch('java',['-Xms32m','-Xmx320m','-XX:ActiveProcessorCount=2',...instrument(role),...args],{ASAP_PORT:String(port(i))})
    services.add(child)
    const deadline=Date.now()+90000
    while(true){
      assert.ok(children.has(child)&&Date.now()<deadline,role+' failed startup')
      const result=await fetch('http://127.0.0.1:'+port(i)+'/healthz',{signal:AbortSignal.timeout(2000)})
        .then(r=>r.json()).catch(()=>null)
      if(result?.status==='UP'&&result.role===role.replaceAll('-','_').toUpperCase())break
      await delay(300)
    }
    console.log(role+' ready')
  }
  for(const script of ['check-web','smoke','harvest-smoke'])await run(process.execPath,['scripts/'+script+'.mjs'])
  await run(process.execPath,['web/tests/browser.mjs'],{ASAP_CI_SITE:origin})
  if(agent)await run(process.execPath,['web/tests/browser.mjs'],{
    ASAP_CI_SITE:origin,CI_MAIL_DIR:join(dir,'mail'),CI_WEB_COVERAGE:join(coverage,'web.json')
  })
  for(const check of ['HarvestBatchCheck','StatisticsCheck'])await run('java',[...instrument(check),'-cp',cp,'asap.'+check,dir])
  assert.equal(children.size,roles.length,'Service exited unexpectedly during tests')
}finally{
  await stop()
  await rm(dir,{recursive:true,force:true,maxRetries:3})
}
