// Only start a disposable loopback server on SearchCheck's generated index.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { Agent, get } from 'node:http'
import { createServer } from 'node:net'
import { setTimeout as delay } from 'node:timers/promises'
import { performance } from 'node:perf_hooks'

const [cp,index,count='60000']=process.argv.slice(2)
const rows=Number(count)
assert.ok(cp && index)
assert.ok(Number.isInteger(rows)&&rows>=60000&&rows<=20000000&&rows%50===0)
const probe=createServer()
probe.listen(0,'127.0.0.1')
await once(probe,'listening')
const port=probe.address().port
probe.close()
await once(probe,'close')
const users=300
const agent=new Agent({keepAlive:true,maxSockets:users,maxFreeSockets:users})
const child=spawn('java',['-Xmx512m','-XX:ActiveProcessorCount=2','-Djdk.httpserver.maxConnections=512','-cp',cp,'asap.Archive',index,String(rows)],{
  env:{...process.env,ASAP_BIND:'127.0.0.1',ASAP_PORT:String(port),ASAP_MODE:'local',ASAP_SEED:'false'},
  stdio:'inherit',windowsHide:true
})
function request(path){
  return new Promise((resolve,reject)=>{
    const req=get({host:'127.0.0.1',port,path,agent,signal:AbortSignal.timeout(35000)},res=>{
      let body=''
      res.setEncoding('utf8')
      res.on('data',chunk=>{body+=chunk})
      res.on('error',reject)
      res.on('end',()=>{
        if(res.statusCode!==200)return reject(Error('HTTP '+res.statusCode))
        try{resolve(JSON.parse(body))}catch(e){reject(e)}
      })
    })
    req.on('error',reject)
  })
}
const traces=new Set()
let errors=0
async function wave(name,make,check){
  const failures=new Map()
  const start=performance.now()
  const times=await Promise.all(Array.from({length:users},async(_,i)=>{
    const [query,total,expectedId]=make(i)
    try{
      const {data,code,traceId}=await request('/api/v1/'+(check?'discovery/':'search/achievements?')+query)
      assert.equal(code,0)
      assert.ok(traceId&&!traces.has(traceId),'Trace ID reused')
      traces.add(traceId)
      if(check){
        check(data,total,expectedId)
        return performance.now()-start
      }
      assert.equal(data.total,total)
      assert.equal(data.list.length,Math.min(total,20))
      if(expectedId)assert.equal(data.list[0].achievementId,expectedId)
      if(query.includes('includeFacets=false'))assert.equal(data.facets,null)
      else assert.equal(data.facets.types[0].count,total)
      return performance.now()-start
    }catch(e){
      const reason=e.code==='ERR_ASSERTION'?e.message:e.code||e.message
      failures.set(reason,(failures.get(reason)||0)+1)
      errors++
      return Infinity
    }
  }))
  times.sort((a,b)=>a-b)
  console.log(name,'rows='+rows,'users='+users,'P50(ms)='+Math.ceil(times[Math.ceil(.5*users)-1]),'P95(ms)='+Math.ceil(times[Math.ceil(.95*users)-1]),'errors=',Object.fromEntries(failures))
}
try{
  let health
  for(let i=0;i<300&&!health;i++){
    assert.equal(child.exitCode,null,'Archive exited before the test')
    health=await request('/healthz').catch(()=>null)
    if(!health)await delay(200)
  }
  assert.equal(health?.records,rows)
  assert.equal(health.asOf,'2026-01-01 00:00:00')
  assert.equal((await request('/api/v1/stats/overview')).data.dataVersion,'full-'+rows+'-test')
  const mixed=i=>['q='+(i%2?'graph':'neural')+'&yearFrom='+(2000+i%12)+'&sort=year_desc',(25-i%12)*(rows/50)]
  await wave('cold simple',()=>['q=neural',rows/2])
  await wave('cold filters',mixed)
  await wave('warm filters',mixed)
  // Smaller numbers also match the synthetic institution and field names.
  await wave('distinct',i=>['q=models%20'+(10000+i)+'&includeFacets=false',1,'A-'+(10000+i)])
  const annual=(data,total)=>{
    assert.equal(data.total,total)
    assert.equal(data.byYear.reduce((n,row)=>n+row.count,0),total)
    if(total>=25)assert.equal(data.byYear.length,25)
  }
  await wave('time machine',()=>['timeline?q=neural',rows/2],annual)
  await wave('year selection',i=>{
    const year=2000+i%12
    return ['q=neural&yearFrom='+year+'&yearTo='+year+'&sort=citations_desc&includeFacets=false',rows/50]
  })
  await wave('topic intersection',()=>['timeline?q=graph%20models',rows/2],annual)
  await wave('research gaps',i=>['timeline?q=models%20'+(20000+i),1],annual)
  await wave('academic galaxy',i=>{
    const id='A-'+(10000+i%4)
    return ['galaxy?id='+id,50,id]
  },(data,total,id)=>{
    assert.equal(data.center.achievementId,id)
    assert.equal(data.items.length,total)
    assert.equal(new Set([id,...data.items.map(row=>row.achievementId)]).size,total+1)
  })
  assert.equal(errors,0,'Every concurrent request must succeed with exact results')
}finally{
  agent.destroy()
  if(child.exitCode===null)child.kill()
}
