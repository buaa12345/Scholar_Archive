// Closed-loop benchmark for scripts/test-mysql.ps1's isolated read model only.
import assert from 'node:assert/strict'
import {spawn,execFileSync} from 'node:child_process'
import {once} from 'node:events'
import {mkdtemp,rm,writeFile} from 'node:fs/promises'
import {Agent,get} from 'node:http'
import {randomUUID} from 'node:crypto'
import {createServer} from 'node:net'
import {tmpdir} from 'node:os'
import {delimiter,join,resolve} from 'node:path'
import {setTimeout as delay} from 'node:timers/promises'

const root=resolve(process.env.CI_BUILD_ROOT||'.')
const n=Number(process.argv[2]||1000000)
const users=Number(process.argv[3]||300)
const repeats=Number(process.argv[4]||3)
assert.ok(Number.isInteger(n)&&n>=100000&&n<=1000000)
assert.ok(Number.isInteger(users)&&users>=1&&users<=300)
assert.ok(Number.isInteger(repeats)&&repeats>=1&&repeats<=100)
const offset=Number(process.env.CI_PORT_OFFSET||29500)
assert.ok(Number.isInteger(offset)&&offset>=0&&offset<60000)
const gateway=4320+offset
const origin='http://127.0.0.1:'+gateway
const env=Object.fromEntries(Object.entries(process.env).filter(([k])=>
  /^(PATH|JAVA_HOME|HOME|USERPROFILE|SYSTEMROOT|WINDIR|TEMP|TMP|LANG|COMSPEC|PATHEXT|ASAP_DB_(URL|USER|PASSWORD)|ASAP_CSS_(URL|INDEX))$/i.test(k)))
assert.match(env.ASAP_DB_URL,/^jdbc:mysql:\/\/127\.0\.0\.1:\d+\/asap_test\?/)
assert.match(env.ASAP_CSS_URL,/^http:\/\/127\.0\.0\.1:\d+$/)
assert.equal(env.ASAP_CSS_INDEX,'asap-scale-v1')
assert.equal((await fetch(env.ASAP_CSS_URL).then(r=>r.json())).cluster_name,'asap-scale-synthetic')
assert.equal((await fetch(env.ASAP_CSS_URL+'/'+env.ASAP_CSS_INDEX+'/_count').then(r=>r.json())).count,n)
const dir=await mkdtemp(join(tmpdir(),'asap-benchmark-'))
Object.assign(env,{ASAP_MODE:'local',ASAP_SEED:'false',ASAP_BIND:'127.0.0.1',ASAP_DATA_DIR:dir,
  ASAP_ORIGIN:origin,ASAP_PORT_OFFSET:String(offset),ASAP_ENABLE_LIVE_SOURCES:'false',
  ASAP_SITE_DIR:resolve('web/dist'),ASAP_BLOB_MODE:'file',ASAP_DB_MIGRATE:'false',
  SPRING_MAIN_BANNER_MODE:'off',LOGGING_LEVEL_ROOT:'WARN'})
const services=new Set()
const jar=name=>join(root,name,'target','asap-'+name+'.jar')
function start(command,args,extra={}){
  const child=spawn(command,args,{cwd:dir,env:{...env,...extra},stdio:'inherit',windowsHide:true})
  services.add(child)
  child.once('exit',()=>services.delete(child))
  return child
}
async function shutdown(){
  await Promise.all([...services].map(async child=>{
    const exit=once(child,'exit')
    child.kill()
    const timer=setTimeout(()=>child.kill('SIGKILL'),10000)
    try{await exit}finally{clearTimeout(timer)}
  }))
}
for(const signal of ['SIGINT','SIGTERM'])process.once(signal,()=>shutdown().finally(()=>process.exit(1)))
async function serve(role,port,args){
  const server=createServer().listen(port,'127.0.0.1')
  await once(server,'listening')
  await new Promise(done=>server.close(done))
  const child=start('java',['-XX:ActiveProcessorCount=4','-Xms64m','-Xmx320m',...args],{ASAP_PORT:String(port)})
  const deadline=Date.now()+90000
  while(true){
    assert.ok(services.has(child)&&Date.now()<deadline,role+' startup failed')
    const state=await fetch('http://127.0.0.1:'+port+'/healthz',{signal:AbortSignal.timeout(2000)}).then(r=>r.json()).catch(()=>null)
    if(state?.role===role&&state.status==='UP')break
    await delay(250)
  }
  console.log(role,'ready',child.pid)
}
const clients=Array.from({length:users},()=>new Agent({keepAlive:true,maxSockets:1}))
function read(agent,path,timeout=45000){
  return new Promise((resolve,reject)=>{
    const traceId=randomUUID(),startedAt=new Date().toISOString()
    const fail=error=>reject(Object.assign(error,{request:{traceId,startedAt,path,reusedSocket:req.reusedSocket}}))
    const req=get(origin+path,{agent,headers:{'X-Trace-Id':traceId},signal:AbortSignal.timeout(timeout)},res=>{
      let body=''
      res.setEncoding('utf8')
      res.on('data',chunk=>body+=chunk)
      res.on('error',fail)
      res.on('end',()=>{
        try{
          if(res.statusCode!==200)throw Error('HTTP '+res.statusCode)
          const message=JSON.parse(body)
          if(path==='/healthz')return resolve(message)
          if(message.code!==0)throw Error('code '+message.code)
          resolve(message.data)
        }catch(e){fail(e)}
      })
    })
    req.on('error',fail)
  })
}
const ids=[]
const search='/api/v1/search/achievements?pageSize=10&q=Topic'
async function visit(agent,kind,i){
  const topic=i%997
  if(kind==='simple'||kind==='combined'){
    const combined=kind==='combined'
    const result=await read(agent,search+topic+(combined?'&types=PAPER&yearFrom=2019&yearTo=2024&sort=year_desc':''))
    const expected=1+Math.floor((n-1-topic)/997)
    if(!combined)assert.equal(result.total,expected)
    else assert.ok(result.total>0&&result.total<expected)
    assert.equal(result.list.length,10)
    assert.ok(result.facets.authors.length>0)
    for(const item of result.list){
      assert.ok(item.title.split(' ').includes('Topic'+topic))
      if(combined)assert.ok(item.type==='PAPER'&&item.year>=2019&&item.year<=2024)
    }
    if(ids.length<300)ids.push(...result.list.map(item=>item.achievementId))
  }else if(kind==='directory'){
    const data=await read(agent,'/api/v1/scholars?pageSize=10&page='+(1+i%900))
    assert.equal(data.total,10000)
    assert.equal(data.list.length,10)
    assert.ok(data.list.every(s=>s.name.startsWith('Synthetic Contributor ')))
  }else if(kind==='detail'){
    const id=ids[i%ids.length]
    assert.equal((await read(agent,'/api/v1/achievements/'+id)).achievementId,id)
  }else assert.equal((await read(agent,'/api/v1/stats/overview')).achievementCount,n)
}
function summary(rows){
  const values=rows.map(r=>r.ms).sort((a,b)=>a-b)
  const p=percent=>Math.round(values[Math.ceil(values.length*percent/100)-1])
  const failed=rows.filter(r=>r.error)
  return {requests:rows.length,failed:failed.length,p50:p(50),p95:p(95),p99:p(99),max:p(100),
    errors:[...new Set(failed.map(r=>r.error))].slice(0,3),firstFailures:failed.slice(0,3)}
}
async function scenario(name,mix,rounds){
  const rows=[]
  const start=performance.now()
  await Promise.all(clients.map(async(agent,user)=>{
    for(let round=0;round<rounds;round++){
      const i=round*users+user
      const kind=mix[(user+round)%mix.length]
      const before=performance.now()
      let error,request
      try{await visit(agent,kind,i*37+11)}catch(e){error=e.message.slice(0,160);request=e.request}
      rows.push({kind,round,user,ms:performance.now()-before,error,request})
    }
  }))
  const seconds=(performance.now()-start)/1000
  const result={name,...summary(rows),seconds:+seconds.toFixed(2),rps:+(rows.length/seconds).toFixed(2)}
  if(mix.length>1)result.byRoute=Object.fromEntries([...new Set(mix)].map(k=>[k,summary(rows.filter(r=>r.kind===k))]))
  console.log(JSON.stringify(result))
  return result
}
try{
  assert.equal((await once(start('jar',['xf',jar('online'),'BOOT-INF/lib']),'exit'))[0],0)
  const cp=[join(root,'core/target/classes'),join(dir,'BOOT-INF/lib/*')].join(delimiter)
  const coldStart=performance.now()
  await serve('ONLINE',4331+offset,['-jar',jar('online')])
  await serve('SEARCH',4332+offset,['-jar',jar('search-service')])
  await serve('GATEWAY',gateway,['-cp',cp,'asap.PortableMain','gateway'])
  // Leave the dashboard to its background refresher. A foreground cold query could compete with it.
  const sql=process.env.SCALE_MYSQL
  if(sql){
    const query=statement=>execFileSync(sql,['--no-defaults','--protocol=TCP','--host=127.0.0.1',
      '--port='+new URL(env.ASAP_DB_URL.slice(5)).port,'--database=asap_test','--user=asap_demo','-BN','-e',statement],
      {encoding:'utf8',windowsHide:true,env:{...env,MYSQL_PWD:env.ASAP_DB_PASSWORD}}).trim()
    while(query("SELECT JSON_EXTRACT(s.payload,'$.achievementCount') FROM asap_document s JOIN asap_document m ON m.bucket='meta' AND m.id='analytics' WHERE s.bucket='statsSnapshot' AND s.id='dashboard' AND JSON_EXTRACT(s.payload,'$.dataVersion')=JSON_EXTRACT(m.payload,'$.revision')")!==String(n)){
      assert.ok(performance.now()-coldStart<600000&&services.size===3,'Background snapshot did not finish')
      await delay(1000)
    }
    console.log('snapshot ready after launch in ms',Math.round(performance.now()-coldStart))
  }
  const ready=performance.now()
  assert.equal((await read(clients[0],'/api/v1/stats/overview',180000)).achievementCount,n)
  console.log('overview ready in ms',Math.round(performance.now()-ready))
  for(let i=0;i<users;i+=30)
    await Promise.all(clients.slice(i,i+30).map(client=>read(client,'/healthz')))
  const mix=['simple','combined','directory','detail','overview']
  for(let i=0;i<30;i++)await visit(clients[i%users],i%2?'simple':'combined',i+700)
  for(const kind of mix)await visit(clients[0],kind,811)
  console.log('warmup passed',new Date().toISOString())
  const scenarios=[]
  for(const name of ['simple','combined','mixed']){
    scenarios.push(await scenario(name,name==='mixed'?mix:[name],name==='mixed'?Math.max(5,repeats):repeats))
  }
  const report={n,users,repeats,scenarios}
  if(process.env.SCALE_REPORT)await writeFile(process.env.SCALE_REPORT,JSON.stringify(report,null,2))
  assert.equal(services.size,3)
  assert.ok(scenarios.every(s=>s.failed===0),'Failed responses')
}finally{
  for(const client of clients)client.destroy()
  await shutdown()
  await rm(dir,{recursive:true,force:true,maxRetries:3})
}
