import assert from 'node:assert/strict'
import {randomUUID} from 'node:crypto'
import {readFile} from 'node:fs/promises'
import {join} from 'node:path'
import {setTimeout as wait} from 'node:timers/promises'

const origin='http://127.0.0.1:4320'
async function request(path,{method='GET',token,body,key,code=200,appCode}={}){
  const url=origin+'/api/v1'+path
  const response=await fetch(url,{method,headers:{...(token?{Authorization:'Bearer '+token}:{}),
    ...(body!==undefined&&!(body instanceof FormData)?{'Content-Type':'application/json'}:{}),...(key?{'Idempotency-Key':key}:{})},
    body:body instanceof FormData?body:body===undefined?undefined:JSON.stringify(body)})
  const json=response.status===204?{}:await response.json()
  assert.equal(response.status,code,path+' '+JSON.stringify(json))
  if(appCode!=null)assert.equal(json.code,appCode)
  if(code>=200&&code<300&&code!==204)assert.equal(json.code,0)
  return json.data
}
const post=(path,body,token,code=200,key=randomUUID(),appCode)=>request(path,{method:'POST',body,token,code,key,appCode})
const put=(path,body,token,code=200,key=randomUUID(),appCode)=>request(path,{method:'PUT',body,token,code,key,appCode})
async function eventually(probe,until,limit=18000) {
  const start=Date.now()
  while(Date.now()-start<limit){const r=await probe();if(until(r))return r;await wait(200)}
  assert.fail('State did not converge')
}
for(const [port,role] of [[4320,'GATEWAY'],[4331,'ONLINE'],[4332,'SEARCH'],[4333,'CRAWL_CONTROL'],[4334,'CRAWL_EXECUTOR'],[4335,'DATA_EXECUTOR']]){
  const h=await fetch('http://127.0.0.1:'+port+'/healthz').then(r=>r.json())
  assert.equal(h.role,role);assert.equal(h.runtime,'JAVA17')
}
const before=await request('/search/achievements?types=PAPER&page=1&pageSize=1')
assert.equal(before.list.length,1);assert.equal(before.total,2)
assert.ok(before.facets.types.some(v=>v.key==='PAPER'))
assert.equal((await request('/scholars?q=Lin')).total,2)
const solo=(await request('/scholars?q=Hu+Ning')).list[0]
assert.ok(solo.scholarId);assert.equal((await request('/achievements/A-KG-01')).type,'PAPER')
assert.ok((await request('/stats/overview')).achievementCount>=5)
console.log('PASS public search, pagination, scholar directory, stats; requests routed to separate Java services')

const admin=(await post('/auth/login',{username:'admin',password:'AdminDemo!24'})).accessToken
const signed=await post('/auth/register',{username:'fresh.scholar',password:'FixturePass!42',realName:'Demo New Researcher'},undefined,201)
assert.deepEqual(signed.roles,['SCHOLAR'])
const researcher=(await post('/auth/login',{username:'fresh.scholar',password:'FixturePass!42'})).accessToken
await request('/admin/crawl-tasks',{token:researcher,code:403,appCode:40301})
assert.deepEqual((await request('/auth/me',{token:researcher})).authorizedPortalIds,[])
const draft=await put('/profile-drafts/mine',{name:'Demo New Researcher',email:'fresh@example.test',institutionIds:['I001'],fieldIds:['F0812']},researcher)
const sid=draft.draft.scholarId
await request('/scholars/'+sid,{code:404,appCode:40401})
const verification=await post('/claim-email-verifications',{scholarId:sid,email:'fresh@example.test'},researcher,201)
const mail=await readFile(join(process.env.ASAP_DATA_DIR,'mail',verification.verificationId+'.txt'),'utf8')
const pin=mail.match(/(?:^|\n)(\d{6})\n/)?.[1];assert.ok(pin)
const proof=await post('/claim-email-verifications/'+verification.verificationId+'/verify',{code:pin},researcher)
const evidence=new FormData()
evidence.set('scholarId',sid);evidence.set('materialType','INSTITUTION_PROOF')
evidence.set('file',new File([await readFile(new URL('../samples/new-profile-institution-proof.png',import.meta.url))],'demo-proof.png',{type:'image/png'}))
const material=await post('/claim-materials',evidence,researcher,201)
const form={draftVersion:draft.draft.draftVersion,emailVerificationId:proof.emailVerificationId,consent:true,materialIds:[material.materialId]}
const idem=randomUUID()
const submitted=await post('/profile-drafts/'+sid+'/submit',form,researcher,201,idem)
assert.equal(submitted.status,'PENDING_REVIEW')
assert.deepEqual(await post('/profile-drafts/'+sid+'/submit',form,researcher,201,idem),submitted)
await request('/scholars/'+sid,{code:404,appCode:40401})
const approval=await post('/admin/claims/'+submitted.claimId+'/review',{decision:'APPROVE',expectedVersion:submitted.version,checkedItems:['EMAIL','IDENTITY']},admin)
assert.equal(approval.status,'APPROVED')
assert.equal((await request('/scholars/'+sid,{token:researcher})).viewerContext.canManage,true)
const change=await post('/change-applications',{changeType:'CREATE',achievementType:'PAPER',scholarId:sid,changeContent:{
  title:'Plan C publication check',paper:{publicationYear:2024,doi:'',journalOrConference:'Local demo'}}},researcher,201)
const accepted=await post('/admin/change-applications/'+change.applicationId+'/review',{decision:'APPROVE',expectedVersion:change.version},admin,202)
assert.equal(accepted.reviewSyncStatus,'PENDING')
const publication=await eventually(()=>request('/change-applications/'+change.applicationId,{token:researcher}),r=>r.status==='APPLIED')
assert.ok(publication.achievementId)
await eventually(()=>request('/search/achievements?q=publication+check'),r=>r.total===1)
console.log('PASS JWT/RBAC across JVMs, researcher registration, private draft, verified claim, review and asynchronous publication')

const template=new FormData();template.set('sourceId','DS-TEMPLATE')
template.set('file',new File([await readFile(new URL('../samples/harvest.json',import.meta.url))],'harvest.json',{type:'application/json'}))
const imported=await post('/admin/import-materials',template,admin,201)
const task=await post('/admin/crawl-tasks',{sourceId:'DS-TEMPLATE',scope:{types:['PAPER','PATENT','PROJECT','AWARD']},
  importMaterialId:imported.importMaterialId,autoStart:false,mode:'INCREMENTAL'},admin,201)
assert.equal(task.status,'PENDING')
const started=await post('/admin/crawl-tasks/'+task.taskId+'/start',{expectedVersion:task.version},admin,202)
assert.equal(started.taskId,task.taskId)
const done=await eventually(()=>request('/tasks/'+task.taskId,{token:admin}),r=>['SUCCEEDED','FAILED'].includes(r.status))
assert.equal(done.status,'SUCCEEDED',JSON.stringify(done))
assert.equal(done.fetchedCount,3)
assert.equal(done.quarantinedCount,1);assert.equal(done.indexedCount,2)
const report=await request('/admin/crawl-tasks/'+task.taskId+'/report',{token:admin})
assert.ok(report.errors.some(r=>r.errorCode==='QUALITY_QUARANTINED'))
const g=(await request('/admin/governance-records?status=QUARANTINED',{token:admin})).list[0]
assert.ok(g.id)
await post('/admin/governance-records/'+encodeURIComponent(g.id)+'/resolve',{expectedVersion:g.version,decision:'CORRECT',comment:'Review the synthetic title',
  correction:{title:'Demo Award for the Archive'}},admin)
await eventually(()=>request('/search/achievements?q=Demo+Award'),r=>r.list.some(p=>p.title==='Demo Award for the Archive'))
console.log('PASS staged task, crawl executor, raw artifact, data executor, quarantine fix, outbox and searchable index')
