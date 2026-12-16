<script setup lang="ts">
import {computed,ref,watch,onUnmounted} from 'vue'
import {useRoute,useRouter,RouterLink} from 'vue-router'
import {api,current,qs,reference} from './api'
import type {Diagnostic,Job,Page,Source} from './api'
const route=useRoute(),router=useRouter()
const authorized=computed(()=>current.value?.roles.includes('ADMIN')??false)
const job=ref<Job|null>(null),diagnostic=ref<Diagnostic|null>(null),rows=ref<Job[]>([]),sources=ref<Source[]>([])
const error=ref(''),notice=ref(''),source=ref(''),showNew=ref(false),importFile=ref<File|null>(null),busy=ref(false),jobId=ref('')
const isTemplate=computed(()=>sources.value.find(x=>x.sourceId===source.value)?.accessMode==='MANUAL_TEMPLATE')
let timer:ReturnType<typeof setTimeout>|undefined
let request=0
function cancel(){if(timer)clearTimeout(timer);timer=undefined}
onUnmounted(cancel)
const labels:Record<string,string>={'DS-OPENALEX':'OpenAlex','DS-DBLP':'DBLP','DS-TEMPLATE':'Authorized JSON template'}
function label(v:string){return labels[v]??v}
async function reload(){
  cancel()
  const seq=++request
  if(!authorized.value)return
  const id=String(route.params.id??'')
  if(!id){job.value=null;diagnostic.value=null}
  try{
    if(id){
      const escaped=encodeURIComponent(id)
      const result=await Promise.all([api<Job>('/tasks/'+escaped),api<Diagnostic>('/admin/crawl-tasks/'+escaped+'/diagnostics')])
      if(seq!==request)return
      job.value=result[0];diagnostic.value=result[1]
      if(['PENDING','RUNNING','STOPPING'].includes(job.value.status)&&!job.value.allowedActions?.includes('start'))timer=setTimeout(reload,2000)
    }else{
      const [r,s]=await Promise.all([api<Page<Job>>('/admin/crawl-tasks?pageSize=50'),api<Page<Source>>('/admin/data-sources?pageSize=100')])
      if(seq!==request)return
      rows.value=r.list;sources.value=s.list.filter(x=>x.enabled)
    }
  }catch(e){if(seq===request)error.value=e instanceof Error?e.message:'Unable to load harvesting jobs.'}
}
watch(()=>[authorized.value,route.fullPath],()=>{error.value='';notice.value='';reload()},{immediate:true})
async function submit(){
  const chosen=sources.value.find(s=>s.sourceId===source.value)
  if(!chosen)return
  busy.value=true;error.value=''
  try{
    let material:string|null=null
    if(isTemplate.value){
      if(!importFile.value)throw Error('Choose an authorized JSON template first.')
      const data=new FormData(); data.set('sourceId',source.value);data.set('file',importFile.value)
      material=(await api<{importMaterialId:string}>('/admin/import-materials',{method:'POST',body:data})).importMaterialId
    }
    const newJob=await api<Job>('/admin/crawl-tasks',{method:'POST',idem:crypto.randomUUID(),
      body:{sourceId:source.value,mode:'INCREMENTAL',autoStart:false,scope:{types:chosen.supportedTypes},...(material?{importMaterialId:material}:{})}})
    showNew.value=false
    await router.push('/admin/tasks/'+encodeURIComponent(newJob.taskId))
  }catch(e){error.value=e instanceof Error?e.message:'Unable to save the job.'}
  finally{busy.value=false}
}
async function command(cmd:string){
  const t=job.value;if(!t||busy.value)return
  if(cmd==='stop'&&!confirm('Stop the worker at its next safe checkpoint?'))return
  if(cmd==='retry'&&(t.errorCode==='SOURCE_FORMAT'||t.errorCode==='SOURCE_HTTP')&&!confirm('Retry only after fixing the source response. Continue?'))return
  busy.value=true;error.value=''
  try{await api('/admin/crawl-tasks/'+encodeURIComponent(t.taskId)+'/'+cmd,{method:'POST',idem:crypto.randomUUID(),body:{expectedVersion:t.version}})
    notice.value='Command accepted.';await reload()
  }catch(e){error.value=e instanceof Error?e.message:'Command failed.';await reload()}
  finally{busy.value=false}
}
function selectFile(e:Event){importFile.value=(e.target as HTMLInputElement).files?.[0]??null}
async function findJob(){if(jobId.value.trim())await router.push('/admin/tasks/'+encodeURIComponent(jobId.value.trim()))}
</script>
<template>
<div class="admin">
 <aside class="side"><strong>Administration</strong><RouterLink to="/admin/tasks">Harvesting Jobs</RouterLink>
  <a :href="reference('/admin/governance')">Data Governance</a><a :href="reference('/admin/claims')">Profile Claims</a>
  <a :href="reference('/admin/changes')">Record Change Review</a><a :href="reference('/admin/audit')">Audit Log</a>
 </aside>
 <section class="adminmain"><h1>{{job?'Harvesting Job Details':'Harvesting Jobs'}}</h1>
  <p v-if="!authorized" class="notice">Administrator access required. <RouterLink :to="'/login'+qs({next:route.fullPath})">Sign in</RouterLink></p>
  <template v-else>
  <p v-if="error" class="errorbox" role="alert">{{error}}</p><p v-if="notice" class="notice" role="status">{{notice}}</p>
  <template v-if="!route.params.id">
   <div class="row"><button class="primary" @click="showNew=!showNew">New job</button><button @click="reload">Refresh</button></div>
   <form v-if="showNew" class="action-box" @submit.prevent="submit">
    <div class="field"><label for="source">Approved data source *</label><select id="source" required v-model="source">
      <option value="">Select a source</option><option v-for="s in sources" :key="s.sourceId" :value="s.sourceId">{{label(s.sourceId)}}</option></select></div>
    <div v-if="isTemplate" class="field"><label for="template">Authorized course template (JSON)</label><input type="file" id="template" required accept=".json,application/json" @change="selectFile"></div>
    <p class="notice">Save a draft first. Start it explicitly from the job details.</p><button class="primary" :disabled="busy">Save job</button>
   </form>
   <form class="row pad-top" @submit.prevent="findJob"><label for="find-id">Job ID</label><input id="find-id" required v-model="jobId"><button>Open job</button></form>
   <div class="table-scroll pad-top"><table><thead><tr><th>Job</th><th>Source</th><th>Status</th><th>Stage</th><th>Progress</th></tr></thead>
    <tbody><tr v-for="r in rows" :key="r.taskId"><td><RouterLink :to="'/admin/tasks/'+encodeURIComponent(r.taskId)">{{r.taskId}}</RouterLink></td>
    <td>{{label(r.sourceId)}}</td><td>{{r.status}}</td><td>{{r.phase}}</td><td>{{r.progress==null?'—':r.progress+'%'}}</td></tr></tbody></table></div>
  </template>
  <div v-if="job">
   <p class="id-text">{{job.taskId}}</p><p><span class="tag">{{job.status}}</span> <span class="tag">{{job.phase}}</span> {{job.progress??'Unknown'}}%</p>
   <div class="row"><button v-for="cmd in job.allowedActions" :key="cmd" :disabled="busy" @click="command(cmd)">{{cmd==='start'?'Start / Resume':cmd==='retry'?'Retry this source':'Stop safely'}}</button><button @click="reload">Refresh</button></div>
   <div class="stats"><div class="stat"><strong>{{job.fetchedCount??0}}</strong><span>Fetched</span></div><div class="stat"><strong>{{job.processedCount??0}}</strong><span>Processed</span></div>
    <div class="stat"><strong>{{job.indexedCount??0}}</strong><span>Indexed</span></div><div class="stat"><strong>{{job.quarantinedCount??0}}</strong><span>Quarantined</span></div></div>
   <details class="diagnostics" :open="job.status==='FAILED'" v-if="diagnostic"><summary>Troubleshooting</summary><dl class="kv">
    <dt>Category</dt><dd>{{diagnostic.category}}</dd><dt>Error code</dt><dd>{{diagnostic.errorCode??'—'}}</dd>
    <dt>HTTP status</dt><dd>{{diagnostic.response?.httpStatus??'Not recorded'}}</dd><dt>Content type</dt><dd>{{diagnostic.response?.contentType??'Not recorded'}}</dd>
   </dl><p>No new request was sent to the source by these checks.</p>
   <a :href="reference('/admin/tasks/'+encodeURIComponent(job.taskId)+'?diagnostics=1')">Open full diagnostics and alternatives</a></details>
   <p class="row"><RouterLink to="/admin/tasks">Back to jobs</RouterLink><a :href="reference('/admin/tasks/'+encodeURIComponent(job.taskId))">Full job report</a></p>
  </div>
  </template>
 </section>
</div>
</template>
