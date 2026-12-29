<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {api,qs} from './api'
import type {Page} from './api'
import {defaultRoles,label,recordTypes,typeKey} from './catalog'
import type {RecordType} from './api'
import {message,useMutation} from './workflow'
import AdminNav from './AdminNav.vue'
import PageLinks from './PageLinks.vue'

interface Governance {id:string;taskId:string;status:string;version:number;resolutionPending?:boolean;
  candidate?:{title?:string;type?:string;authors?:(string|{name:string;scholarId?:string;contributorRole?:string;correspondingAuthor?:boolean})[]};
  issue?:{message?:string};message?:string;reason?:string;errorCode?:string;reviewComment?:string;issueType?:string;
  warnings?:{field:string;code:string;value?:string;candidateIds?:string[]}[];candidateAchievementIds?:string[];
  candidateScores?:{achievementId:string;score:number;titleSim:number;authorOverlap:number;yearSim:number;venueSim:number;doiMatch:number;recommendation:string}[];
  resolvedDecision?:string;achievementId?:string;rawRef?:string}
interface Observation {sourceId:string;sourceIdentifier:string;sourceVersion:number;capturedAt:string;license:string;result:string;rawRef:string}
interface Audit {logId?:string;auditId?:string;operatorId?:string|null;operatorRole?:string;actorAccountId?:string|null;actorRole?:string;targetType:string;targetId:string;action:string;result:string;createdAt:string}
const route=useRoute(),router=useRouter()
const audit=computed(()=>route.path==='/admin/audit')
const auditPage=ref<Page<Audit>|null>(null),governance=ref<Page<Governance>|null>(null)
const taskId=ref(''),status=ref(''),operatorId=ref(''),action=ref(''),targetType=ref(''),targetId=ref(''),resultFilter=ref(''),createdFrom=ref(''),createdTo=ref('')
const selected=ref<Governance|null>(null),reason=ref(''),title=ref('')
const candidateTarget=ref(''),patchText=ref(''),kind=ref<RecordType>('PAPER'),authorId=ref(''),authorName=ref(''),authorPosition=ref(0),institutionId=ref(''),fieldId=ref('')
const provenance=ref<{bindings:{sourceId:string;sourceIdentifier:string}[];history:Page<Observation>}|null>(null)
const loading=ref(false),loadError=ref(''),revision=ref(0)
const {busy,error,run,write}=useMutation()
const patchExample=computed(()=>JSON.stringify({[typeKey(kind.value)]:{status:'Reviewed'}}))

watch(()=>[route.fullPath,revision.value],async(_url,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  loading.value=true;loadError.value='';governance.value=null;auditPage.value=null;selected.value=null;provenance.value=null
  taskId.value=String(route.query.taskId??'');status.value=String(route.query.status??'QUARANTINED')
  operatorId.value=String(route.query.operatorId??'');action.value=String(route.query.action??'')
  targetType.value=String(route.query.targetType??'');targetId.value=String(route.query.targetId??'')
  resultFilter.value=String(route.query.result??'');createdFrom.value=String(route.query.createdFrom??'');createdTo.value=String(route.query.createdTo??'')
  try{
    const page=route.query.page??1
    if(audit.value){
      const records=await api<Page<Audit>>('/admin/audit-logs'+qs({page,operatorId:operatorId.value,action:action.value,targetType:targetType.value,targetId:targetId.value,result:resultFilter.value,createdFrom:createdFrom.value,createdTo:createdTo.value}),{signal:ctl.signal})
      if(!ctl.signal.aborted)auditPage.value=records
    }else{
      const records=await api<Page<Governance>>('/admin/governance-records'+qs({page,status:status.value==='ALL'?'':status.value,taskId:taskId.value}),{signal:ctl.signal})
      if(!ctl.signal.aborted)governance.value=records
    }
  }catch(e){if(!ctl.signal.aborted)loadError.value=message(e)}
  finally{if(!ctl.signal.aborted)loading.value=false}
},{immediate:true})
function resolve(decision:string){return run(async()=>{
  if(!selected.value||!reason.value.trim())throw Error('Enter the reason for this decision.')
  let correction:Record<string,unknown>={}
  if(decision==='CORRECT'||decision==='SPLIT'){
    if(patchText.value.trim()){
      const parsed:unknown=JSON.parse(patchText.value)
      if(!parsed||typeof parsed!=='object'||Array.isArray(parsed))throw Error('Advanced corrections must be a JSON object.')
      correction=parsed as Record<string,unknown>
    }
    if(title.value.trim()&&title.value!==selected.value.candidate?.title)correction.title=title.value.trim()
    if(kind.value!==selected.value.candidate?.type)correction.type=kind.value
    if(authorId.value||authorName.value){
      const contributors=(selected.value.candidate?.authors??[]).map(person=>typeof person==='string'?{name:person}:person)
      const previous=contributors[authorPosition.value]
      const name=authorName.value.trim()||previous?.name
      if(!name)throw Error('Enter the contributor’s name.')
      contributors[authorPosition.value]={...previous,name,scholarId:authorId.value.trim()||previous?.scholarId}
      correction.authors=contributors.map((person,i)=>({...person,authorOrder:i+1,
        contributorRole:person.contributorRole??defaultRoles[kind.value],correspondingAuthor:!!person.correspondingAuthor}))
    }
    if(institutionId.value)correction.institutions=institutionId.value.split(',').map(id=>id.trim()).filter(Boolean).map(id=>({institutionId:id,name:id}))
    if(fieldId.value)correction.fields=fieldId.value.split(',').map(id=>id.trim()).filter(Boolean).map(id=>({fieldId:id,name:id}))
    if(decision==='CORRECT'&&!Object.keys(correction).length)throw Error('Enter at least one correction.')
  }
  if(decision==='LINK'&&!candidateTarget.value)throw Error('Choose an existing candidate.')
  await write('/admin/governance-records/'+encodeURIComponent(selected.value.id)+'/resolve',{
    decision,comment:reason.value.trim(),expectedVersion:selected.value.version,
    ...(Object.keys(correction).length?{correction}:{}),...(decision==='LINK'?{targetAchievementId:candidateTarget.value}:{}),
  })
  revision.value++
})}
function review(item:Governance){
  selected.value=item;reason.value='';title.value=item.candidate?.title??'';candidateTarget.value='';patchText.value=''
  kind.value=Object.hasOwn(recordTypes,item.candidate?.type??'')?item.candidate!.type as RecordType:'PAPER'
  authorName.value='';authorId.value='';authorPosition.value=0;institutionId.value='';fieldId.value='';provenance.value=null
}
function showProvenance(id:string){return run(async()=>{
  provenance.value=await api('/admin/achievement-sources/'+encodeURIComponent(id))
})}
</script>

<template>
  <div class="admin"><AdminNav /><section class="adminmain">
    <h1>{{audit?'Audit Log':'Data Governance'}}</h1>
    <form v-if="audit" class="row pad-top" @submit.prevent="router.push(route.path+qs({operatorId,action,targetType,targetId,result:resultFilter,createdFrom,createdTo}))">
      <label>Operator <input v-model="operatorId" placeholder="Account ID"></label>
      <label>Action <input v-model="action"></label>
      <label>Target type <input v-model="targetType"></label>
      <label>Target ID <input v-model="targetId"></label>
      <label>Result <input v-model="resultFilter"></label>
      <label>From <input v-model="createdFrom" type="date"></label>
      <label>To <input v-model="createdTo" type="date"></label>
      <button>Filter</button>
      <button type="button" @click="router.push(route.path)">Reset</button>
    </form>
    <form v-else class="row pad-top" @submit.prevent="router.push(route.path+qs({taskId,status}))">
      <label>Job ID <input v-model="taskId"></label><label>Status <select v-model="status">
        <option value="ALL">All records</option><option value="QUARANTINED">Quarantined</option><option value="PENDING_REVIEW">Entity review</option>
        <option value="RESOLVED">Resolved</option><option value="EXCLUDED">Excluded</option>
      </select></label><button>Filter</button><button type="button" @click="revision++">Refresh</button></form>
    <p v-if="loading" class="load" role="status">Loading…</p><p v-if="loadError||error" class="errorbox" role="alert">{{loadError||error}}</p>
    <div v-if="auditPage" class="table-scroll pad-top"><p v-if="!auditPage.list.length" class="empty">No audit entries match.</p>
      <table v-else><thead><tr><th>Time</th><th>Operator</th><th>Action</th><th>Target</th><th>Result</th></tr></thead><tbody>
        <tr v-for="(item,i) in auditPage.list" :key="item.logId??item.auditId??i"><td>{{item.createdAt}}</td>
          <td>{{item.operatorId??item.actorAccountId??'SYSTEM'}} <span v-if="item.operatorRole??item.actorRole" class="small muted">({{item.operatorRole??item.actorRole}})</span></td>
          <td>{{item.action}}</td><td>{{item.targetType}} · {{item.targetId}}</td><td>{{item.result}}</td></tr>
      </tbody></table><PageLinks v-bind="auditPage" /></div>
    <div v-if="governance" class="table-scroll pad-top"><p v-if="!governance.list.length" class="empty">No records match.</p>
      <table v-else><thead><tr><th>Record</th><th>Job</th><th>Status</th><th>Issue</th><th>Action</th></tr></thead><tbody>
        <tr v-for="item in governance.list" :key="item.id"><td>{{item.candidate?.title||item.id}}</td>
          <td><RouterLink :to="`/admin/tasks/${item.taskId}`">{{item.taskId}}</RouterLink></td><td>{{item.resolutionPending?'Resolution pending':label(item.status)}}</td>
          <td>{{item.issue?.message??item.reason??item.message??item.errorCode??item.reviewComment??'—'}}</td>
          <td><button v-if="!item.resolutionPending&&(['QUARANTINED','PENDING_REVIEW'].includes(item.status)||item.resolvedDecision==='LINK')" @click="review(item)">Review</button>
            <button v-if="item.achievementId" type="button" :disabled="busy" @click="showProvenance(item.achievementId)">Sources</button></td></tr>
      </tbody></table><PageLinks v-bind="governance" />
    </div>
    <section v-if="selected" class="action-box compact-form"><h2>Review record</h2>
      <p>{{selected.reason}}</p><p v-if="selected.rawRef" class="small muted id-text">Raw snapshot reference · {{selected.rawRef}}</p>
      <ul v-if="selected.warnings?.length" class="rowlist"><li v-for="(warning,i) in selected.warnings" :key="i">
        {{label(warning.code)}} · {{warning.field}} {{warning.value||''}}
        <span v-if="warning.candidateIds?.length" class="small muted"> · {{warning.candidateIds.join(', ')}}</span></li></ul>
      <div class="two">
        <label class="field">Corrected title <input v-model="title" maxlength="700"></label>
        <label class="field">Record type <select v-model="kind"><option v-for="(name,value) in recordTypes" :key="value" :value="value">{{name}}</option></select></label>
        <label v-if="selected.candidate?.authors?.length" class="field">Contributor to correct <select v-model="authorPosition">
          <option v-for="(person,i) in selected.candidate.authors" :key="i" :value="i">{{typeof person==='string'?person:person.name}}</option></select></label>
        <label class="field">Verified contributor name <input v-model="authorName"></label>
        <label class="field">Verified researcher ID <input v-model="authorId"></label>
        <label class="field">Replacement institution IDs (comma separated) <input v-model="institutionId"></label>
        <label class="field">Replacement research field IDs (comma separated) <input v-model="fieldId"></label>
      </div>
      <details class="diagnostics"><summary>Advanced field corrections</summary>
        <p class="small muted">Use the metadata keys for this record type. Example · <code>{{patchExample}}</code></p>
        <label class="field">Metadata patch (JSON) <textarea v-model="patchText" rows="4"></textarea></label>
        <pre class="preline">{{JSON.stringify(selected.candidate,null,2)}}</pre>
      </details>
      <div v-if="selected.candidateAchievementIds?.length" class="field">
        <div v-if="selected.candidateScores?.length" class="table-scroll">
          <table>
            <caption>Duplicate assessment · scores range from 0 to 1</caption>
            <thead><tr><th>Candidate</th><th>Total</th><th>Title</th><th>Authors</th><th>Year</th><th>Venue</th><th>DOI / ID</th><th>Recommendation</th></tr></thead>
            <tbody><tr v-for="score in selected.candidateScores" :key="score.achievementId">
              <td><RouterLink :to="{name:'record',params:{id:score.achievementId}}">{{score.achievementId}}</RouterLink></td>
              <td><strong>{{score.score.toFixed(4)}}</strong></td>
              <td v-for="(value,i) in [score.titleSim,score.authorOverlap,score.yearSim,score.venueSim,score.doiMatch]" :key="i">{{value.toFixed(4)}}</td>
              <td>{{label(score.recommendation)}}</td>
            </tr></tbody>
          </table>
        </div>
        <label for="dedup-target">Possible matching record</label><select id="dedup-target" v-model="candidateTarget">
          <option value="">Choose a candidate</option><option v-for="match in selected.candidateAchievementIds" :key="match" :value="match">{{match}}</option></select>
        <p v-if="candidateTarget"><RouterLink :to="{name:'record',params:{id:candidateTarget}}">Open candidate details</RouterLink></p>
      </div>
      <label class="field">Reason <textarea v-model="reason" maxlength="2000" rows="3"></textarea></label>
      <div class="row"><button v-if="selected.resolvedDecision==='LINK'" :disabled="busy" @click="resolve('SPLIT')">Split source into a distinct record</button>
        <template v-else><button class="primary" :disabled="busy" @click="resolve('CORRECT')">Correct and reprocess</button>
          <button v-if="selected.candidateAchievementIds?.length" :disabled="busy||!candidateTarget" @click="resolve('LINK')">Link to existing record</button>
          <button v-if="selected.issueType==='DUPLICATE_REVIEW'" :disabled="busy" @click="resolve('KEEP_SEPARATE')">Keep separate</button>
          <button :disabled="busy" @click="resolve('EXCLUDE')">Exclude from this review</button></template></div>
    </section>
    <section v-if="provenance" class="section-gap">
      <h2>Source history</h2><p class="small muted">{{provenance.bindings.length}} active bindings · {{provenance.history.total}} observations</p>
      <div class="table-scroll"><table><thead><tr><th>Source</th><th>Record key</th><th>Observed</th><th>Outcome</th><th>License</th></tr></thead>
        <tbody><tr v-for="(entry,i) in provenance.history.list" :key="i"><td>{{entry.sourceId}}</td><td>{{entry.sourceIdentifier}}</td>
          <td>{{entry.capturedAt}}</td><td>{{entry.result}}</td><td>{{entry.license}}</td></tr></tbody></table></div>
    </section>
  </section></div>
</template>
