import assert from 'node:assert/strict'
import {randomUUID} from 'node:crypto'
import {readFile} from 'node:fs/promises'
import {join} from 'node:path'
import {setTimeout as wait} from 'node:timers/promises'

const origin=process.env.ASAP_ORIGIN??'http://127.0.0.1:4320'
const portOffset=Number(process.env.ASAP_PORT_OFFSET??0)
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
  const h=await fetch('http://127.0.0.1:'+(port+portOffset)+'/healthz').then(r=>r.json())
  assert.equal(h.role,role);assert.equal(h.runtime,'JAVA17')
}
const before=await request('/search/achievements?types=PAPER&page=1&pageSize=1')
assert.equal(before.list.length,1);assert.equal(before.total,2)
assert.ok(before.facets.types.some(v=>v.key==='PAPER'))
assert.ok(before.facets.authors.length&&before.facets.sources.length)
const firstInstitutions=await request('/institutions?pageSize=1')
const nextInstitutions=await request('/institutions?pageSize=1&page=2')
assert.equal(firstInstitutions.total,nextInstitutions.total)
assert.notEqual(firstInstitutions.list[0].institutionId,nextInstitutions.list[0].institutionId)
assert.ok((await request('/institutions?q=EXAMPLE+university')).list.some(i=>i.institutionId==='I001'))
assert.equal((await request('/institutions?q=EXAMPLE+university&page=100')).list.length,0)
assert.equal((await request('/search/suggest?q=Knowledge&limit=1')).suggestions.length,1)
const source=encodeURIComponent(before.list[0].source.name)
assert.equal((await request('/search/achievements?types=PAPER&types=PATENT&sources='+source)).total,3)
assert.equal((await request('/search/achievements?types=PAPER&sources=Unavailable+collection')).total,0)
assert.equal((await request('/scholars?q=Lin')).total,2)
const secondPage=await request('/scholars?q=Lin&page=2&pageSize=1')
assert.equal(secondPage.total,2)
assert.equal(secondPage.list.length,1)
assert.equal((await request('/scholars?q=LegacyHiddenFixture')).total,0)
assert.equal((await request('/scholars?q=0000000218250097')).total,1)
assert.equal((await request('/scholars?q=Computer+Science')).total,2)
const solo=(await request('/scholars?q=Hu+Ning')).list[0]
assert.ok(solo.scholarId);assert.equal((await request('/achievements/A-KG-01')).type,'PAPER')
assert.ok((await request('/stats/overview')).achievementCount>=5)
console.log('PASS public search, pagination, scholar directory, stats; requests routed to separate Java services')

const admin=(await post('/auth/login',{username:'admin',password:'AdminDemo!24'})).accessToken
const reviewer=(await post('/auth/login',{username:'reviewer',password:'ReviewDemo!24'})).accessToken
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
const approvals=await Promise.all([admin,reviewer].map(token=>fetch(origin+'/api/v1/admin/claims/'+submitted.claimId+'/review',{
  method:'POST',headers:{Authorization:'Bearer '+token,'Content-Type':'application/json','Idempotency-Key':randomUUID()},
  body:JSON.stringify({decision:'APPROVE',expectedVersion:submitted.version,checkedItems:['EMAIL','IDENTITY']}),
})))
assert.deepEqual(approvals.map(reply=>reply.status).sort(),[200,409])
assert.equal((await request('/claims/'+submitted.claimId,{token:researcher})).status,'APPROVED')
assert.equal((await request('/scholars/'+sid,{token:researcher})).viewerContext.canManage,true)
const change=await post('/change-applications',{changeType:'CREATE',achievementType:'PAPER',scholarId:sid,changeContent:{
  title:'Plan C publication check',paper:{publicationYear:2024,doi:'',journalOrConference:'Local demo'}}},researcher,201)
const accepted=await post('/admin/change-applications/'+change.applicationId+'/review',{decision:'APPROVE',expectedVersion:change.version},admin,202)
assert.equal(accepted.reviewSyncStatus,'PENDING')
const publication=await eventually(()=>request('/change-applications/'+change.applicationId,{token:researcher}),r=>r.status==='APPLIED')
assert.ok(publication.achievementId)
await eventually(()=>request('/search/achievements?q=publication+check'),r=>r.total===1)
assert.ok((await request('/scholars/'+sid+'/achievements')).list.some(item=>item.achievementId===publication.achievementId))
assert.ok((await request('/notifications',{token:researcher})).list.some(item=>
  item.changeApplicationId===change.applicationId&&item.type==='ACHIEVEMENT_UPDATED'))
console.log('PASS JWT/RBAC across JVMs, researcher registration, private draft, verified claim, review and asynchronous publication')

const workspace='/profile-workspace/'+sid
const profile=await request(workspace,{token:researcher})
const blueprint=await put(workspace,{biography:'Academic archive biography',expectedVersion:profile.version},researcher)
await put(workspace,{biography:'An older version',expectedVersion:profile.version},researcher,409,randomUUID(),40902)
await request(workspace,{code:401,appCode:40101})
assert.equal((await request('/scholars/'+sid)).biography,'Academic archive biography')
assert.deepEqual((await request('/profile-workspace',{token:researcher})).list.map(v=>v.scholarId),[sid])
const rival=(await post('/auth/login',{username:'researcher2',password:'ScholarTwo!24'})).accessToken
await request(workspace,{token:rival,code:403,appCode:40301})
const publishedId=publication.achievementId
const totalBefore=(await request('/stats/overview')).achievementCount
await put(workspace+'/achievements/'+publishedId,{hiddenOnProfile:true,expectedVersion:blueprint.version},researcher)
assert.equal((await request('/scholars/'+sid+'/achievements')).total,0)
assert.equal((await request('/scholars/'+sid)).achievementCounts.PAPER,0)
assert.equal((await request(workspace+'/achievements',{token:researcher})).list[0].hiddenOnProfile,true)
assert.equal((await request('/stats/overview')).achievementCount,totalBefore)
assert.equal((await request('/search/achievements?q=publication+check')).total,1)
const mutable=(await request('/achievements/'+publishedId))
await post('/change-applications',{changeType:'CORRECTION',scholarId:sid,achievementId:publishedId,
  expectedVersion:mutable.version,changeContent:{paper:{publicationYear:null}}},researcher,400,randomUUID(),40002)
const correctedTitle='Plan C verified catalogue correction'
const correction=await post('/change-applications',{changeType:'CORRECTION',scholarId:sid,achievementId:publishedId,
  expectedVersion:mutable.version,changeContent:{title:correctedTitle,paper:{doi:'10.4321/archive-fixture',publicationYear:2025}}},researcher,201)
const pendingCorrections=async q=>(await request('/admin/change-applications?changeType=CORRECTION&q='+encodeURIComponent(q),{token:admin})).list
for(const q of [mutable.title,correctedTitle,'Demo New Researcher',correction.applicationId]){
  assert.ok((await pendingCorrections(q)).some(item=>item.applicationId===correction.applicationId&&item.title===correctedTitle))
}
await request('/change-applications/'+correction.applicationId,{token:rival,code:404,appCode:40401})
assert.equal((await request('/achievements/'+publishedId)).title,mutable.title)
await post('/admin/change-applications/'+correction.applicationId+'/review',{decision:'RETURN',expectedVersion:correction.version,comment:'Confirm the source.'},admin)
const returned=await request('/change-applications/'+correction.applicationId,{token:researcher})
const revised=await put('/change-applications/'+returned.applicationId,{expectedVersion:returned.version,expectedAchievementVersion:mutable.version,
  changeContent:returned.changeContent,statement:'Verified against the source metadata.'},researcher)
await post('/admin/change-applications/'+correction.applicationId+'/review',{decision:'APPROVE',expectedVersion:revised.version},reviewer,202)
await eventually(()=>request('/change-applications/'+correction.applicationId,{token:researcher}),r=>r.status==='APPLIED')
const corrected=await request('/achievements/'+publishedId)
assert.equal(corrected.paper.doi,'10.4321/archive-fixture')
assert.equal(corrected.year,2025)
assert.equal(corrected.paper.publicationYear,2025)
assert.equal(corrected.paper.journalOrConference,mutable.paper.journalOrConference)
assert.ok(corrected.version>mutable.version)
assert.equal((await request('/change-applications/mine?scholarId='+sid,{token:researcher})).total,2)
assert.ok((await request('/notifications',{token:researcher})).list.some(v=>v.changeApplicationId===correction.applicationId&&v.type==='ACHIEVEMENT_UPDATED'))
assert.equal((await request('/scholars/'+sid+'/achievements')).total,0)
const afterReview=await request(workspace,{token:researcher})
await put(workspace+'/achievements/'+publishedId,{hiddenOnProfile:false,expectedVersion:afterReview.version},researcher)
const portalRecord=(await request('/scholars/'+sid+'/achievements')).list.find(v=>v.achievementId===publishedId)
assert.equal(portalRecord?.title,correctedTitle)
const searchQuery=new URLSearchParams({q:'verified catalogue correction',types:'PAPER',authorIds:sid,yearFrom:2025,yearTo:2025})
await eventually(()=>request('/search/achievements?'+searchQuery),r=>r.list.some(v=>v.achievementId===publishedId&&v.title===correctedTitle))
assert.equal((await request('/search/achievements?q=publication+check&authorIds='+sid)).total,0)
console.log('PASS concurrent review, private workspace, optimistic version, profile-only hiding, correction resubmission and notifications')
console.log('PASS delivery flow: verified profile approval, creation/correction, publication notifications, portal and search revisions')

const submitPaper=(title,paper,extra={},code=201)=>post('/change-applications',{
  changeType:'CREATE',achievementType:'PAPER',scholarId:sid,changeContent:{title,paper,...extra}
},researcher,code)
const approvePaper=(item,comment='',code=202)=>post('/admin/change-applications/'+item.applicationId+'/review',
  {decision:'APPROVE',expectedVersion:item.version,comment},admin,code)
const appliedPaper=item=>eventually(()=>request('/change-applications/'+item.applicationId,{token:researcher}),r=>r.status==='APPLIED')
await submitPaper('Mismatched years',{publicationYear:2024},{year:2025},400)
const distinct=await submitPaper(correctedTitle,{doi:'10.4321/another-fixture',citationCount:12},{year:2025})
await approvePaper(distinct)
const secondId=(await appliedPaper(distinct)).achievementId
assert.notEqual(secondId,publishedId)
assert.equal((await request('/achievements/'+secondId)).paper.publicationYear,2025)
const duplicate=await submitPaper('Different title',{doi:'https://doi.org/10.4321/ARCHIVE-FIXTURE',publicationYear:2023})
await approvePaper(duplicate,'',409)
const possible=await submitPaper(correctedTitle,{publicationYear:2025})
await approvePaper(possible,'',409)
await approvePaper(possible,'Verified a separate conference publication.')
const thirdId=(await appliedPaper(possible)).achievementId
assert.equal(new Set([publishedId,secondId,thirdId]).size,3)
assert.deepEqual(await request('/achievements/'+publishedId),corrected)
assert.equal((await request('/scholars/'+sid)).achievementCounts.PAPER,3)
const sorted='/scholars/'+sid+'/achievements?types=PAPER&yearFrom=2025&yearTo=2025&sort=citations_desc&pageSize=1'
const firstPage=await request(sorted)
assert.equal(firstPage.total,3)
assert.equal(firstPage.list[0].achievementId,secondId)
assert.notEqual((await request(sorted+'&page=2')).list[0].achievementId,secondId)
assert.equal((await request(sorted+'&page=4')).list.length,0)
const linkRequest={changeType:'CORRECTION',scholarId:sid,achievementId:publishedId,expectedVersion:corrected.version}
await post('/change-applications',{...linkRequest,changeContent:{source:{recordUrl:'invalid'}}},researcher,400,randomUUID(),40001)
await post('/change-applications',{...linkRequest,changeContent:{award:{awardName:'Wrong type'}}},researcher,400,randomUUID(),40002)
const recordUrl='https://example.test/updated'
const link=await post('/change-applications',{...linkRequest,
  changeContent:{source:{...corrected.source,recordUrl}}},researcher,201)
assert.deepEqual((await request('/change-applications/'+link.applicationId,{token:researcher})).changeContent,{source:{recordUrl}})
assert.equal((await pendingCorrections(correctedTitle)).find(a=>a.applicationId===link.applicationId)?.title,correctedTitle)
assert.equal((await request('/change-applications/mine',{token:researcher})).list.find(a=>a.applicationId===link.applicationId)?.title,correctedTitle)
assert.ok(!(await request('/change-applications/mine',{token:rival})).list.some(a=>a.applicationId===link.applicationId))
await approvePaper(link)
await appliedPaper(link)
const linked=await request('/achievements/'+publishedId)
assert.deepEqual(linked.source,{...corrected.source,recordUrl})
assert.deepEqual(linked.paper,corrected.paper)
assert.ok(!(await pendingCorrections(link.applicationId)).length)
console.log('PASS searchable correction history and link-only updates preserve source metadata')
console.log('PASS independent same-title records, duplicate review, synchronized years and profile pagination')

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
