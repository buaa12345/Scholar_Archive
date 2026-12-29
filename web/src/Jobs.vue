<script setup lang="ts">
import {computed,ref,watch,onUnmounted} from 'vue'
import {useRoute,useRouter,RouterLink} from 'vue-router'
import {api,current,qs,uid} from './api'
import type {CrawlTaskPage,Diagnostic,Job,Page,Source} from './api'
import AdminNav from './AdminNav.vue'
import PageLinks from './PageLinks.vue'
import {catalogOptions,typeLabel} from './catalog'
import {useMutation} from './workflow'
const route=useRoute(),router=useRouter()
const authorized=computed(()=>current.value?.roles.includes('ADMIN')??false)
const job=ref<Job|null>(null),diagnostic=ref<Diagnostic|null>(null),taskPage=ref<CrawlTaskPage|null>(null),sources=ref<Source[]>([])
const rows=computed(()=>taskPage.value?.list??[])
const backToList=computed(()=>typeof route.query.from==='string'&&route.query.from.startsWith('/admin/tasks')?route.query.from:'/admin/tasks')
interface Report {qualitySummary?:{unclassifiedCount:number};status:string;partial:boolean;durationSeconds?:number;stageCounts:{stage:string;count:number}[];outcomes?:Record<string,number>;
  errors:{recordId:string;stage:string;errorCode:string;message:string}[];errorPage:number;errorPageSize:number;errorTotal:number}
const report=ref<Report|null>(null)
const error=ref(''),notice=ref(''),source=ref(''),showNew=ref(false),importFile=ref<File|null>(null),busy=ref(false),jobId=ref('')
const filterSource=ref(''),filterStatus=ref(''),filterMode=ref(''),createdFrom=ref(''),createdTo=ref('')
const taskStatuses=['PENDING','RUNNING','STOPPING','STOPPED','SUCCEEDED','FAILED']
const chosenSource=computed(()=>sources.value.find(x=>x.sourceId===source.value))
const isTemplate=computed(()=>chosenSource.value?.accessMode==='MANUAL_TEMPLATE')
const mode=ref('INCREMENTAL'),types=ref<string[]>([]),fields=ref<{value:string;label:string}[]>([]),fieldIds=ref<string[]>([])
const fromYear=ref<number|string>(''),toYear=ref<number|string>(''),authorizedFile=ref(false)
const staged=ref<{importMaterialId:string;rowCount?:number;batchCount?:number}|null>(null)
const {write}=useMutation()
watch(source,()=>{types.value=[...(chosenSource.value?.supportedTypes??[])];importFile.value=null;authorizedFile.value=false;staged.value=null})
watch(showNew,async open=>{
  if(!open||fields.value.length)return
  try{fields.value=(await catalogOptions(undefined,true)).fields}catch(e){error.value=e instanceof Error?e.message:'Unable to load fields.'}
})
let timer:ReturnType<typeof setTimeout>|undefined
let request=0
function cancel(){if(timer)clearTimeout(timer);timer=undefined}
onUnmounted(cancel)
const labels:Record<string,string>={'DS-OPENALEX':'OpenAlex','DS-DBLP':'DBLP','DS-TEMPLATE':'Authorized metadata template'}
function label(v:string){return labels[v]??sources.value.find(s=>s.sourceId===v)?.name??v}
async function reload(){
  cancel()
  const seq=++request
  if(!authorized.value)return
  const id=String(route.params.id??'')
  if(!id){job.value=null;diagnostic.value=null;report.value=null}
  try{
    if(id){
      const escaped=encodeURIComponent(id)
      const result=await Promise.all([api<Job>('/tasks/'+escaped),api<Diagnostic>('/admin/crawl-tasks/'+escaped+'/diagnostics')])
      if(seq!==request)return
      job.value=result[0];diagnostic.value=result[1]
      if(['PENDING','RUNNING','STOPPING'].includes(job.value.status)&&!job.value.allowedActions?.includes('start'))timer=setTimeout(reload,2000)
      if(route.query.report){
        const currentReport=await api<Report>('/admin/crawl-tasks/'+escaped+'/report'+qs({errorPage:route.query.errorPage??1}))
        if(seq===request)report.value=currentReport
      }else report.value=null
    }else{
      filterSource.value=String(route.query.sourceId??'');filterStatus.value=String(route.query.status??'')
      filterMode.value=String(route.query.mode??'');createdFrom.value=String(route.query.createdFrom??'');createdTo.value=String(route.query.createdTo??'')
      const [r,s]=await Promise.all([
        api<CrawlTaskPage>('/admin/crawl-tasks'+qs({page:route.query.page??1,pageSize:route.query.pageSize??20,
          sourceId:filterSource.value,status:filterStatus.value,mode:filterMode.value,createdFrom:createdFrom.value,createdTo:createdTo.value})),
        api<Page<Source>>('/admin/data-sources?pageSize=100')
      ])
      if(seq!==request)return
      taskPage.value=r;sources.value=s.list.filter(x=>x.enabled)
    }
  }catch(e){if(seq===request)error.value=e instanceof Error?e.message:'Unable to load harvesting jobs.'}
}
watch(()=>[authorized.value,route.fullPath],()=>{error.value='';notice.value='';reload()},{immediate:true})
async function submit(){
  const chosen=sources.value.find(s=>s.sourceId===source.value)
  if(!chosen||busy.value)return
  busy.value=true;error.value=''
  try{
    let material:string|null=null
    if(isTemplate.value){
      if(!importFile.value||!authorizedFile.value)throw Error('Choose the file and confirm its use is authorized.')
      if(!staged.value){
        const data=new FormData();data.set('sourceId',source.value);data.set('file',importFile.value)
        staged.value=await api<{importMaterialId:string;rowCount?:number;batchCount?:number}>('/admin/import-materials',{method:'POST',body:data})
      }
      material=staged.value.importMaterialId
    }
    const newJob=await write<Job>('/admin/crawl-tasks',{
      sourceId:source.value,mode:mode.value,autoStart:false,scope:{types:types.value,fieldIds:fieldIds.value,
        ...(fromYear.value?{yearFrom:Number(fromYear.value)}:{}),...(toYear.value?{yearTo:Number(toYear.value)}:{})},...(material?{importMaterialId:material}:{})
    })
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
  try{await api('/admin/crawl-tasks/'+encodeURIComponent(t.taskId)+'/'+cmd,{method:'POST',idem:uid(),body:{expectedVersion:t.version}})
    notice.value='Command accepted.';await reload()
  }catch(e){error.value=e instanceof Error?e.message:'Command failed.';await reload()}
  finally{busy.value=false}
}
function selectFile(e:Event){importFile.value=(e.target as HTMLInputElement).files?.[0]??null;staged.value=null}
async function findJob(){if(jobId.value.trim())await router.push('/admin/tasks/'+encodeURIComponent(jobId.value.trim()))}
</script>
<template>
<div class="admin">
 <AdminNav />
 <section class="adminmain"><h1>{{job?'Harvesting Job Details':'Harvesting Jobs'}}</h1>
  <p v-if="!authorized" class="notice">Administrator access required. <RouterLink :to="'/login'+qs({next:route.fullPath})">Sign in</RouterLink></p>
  <template v-else>
  <p v-if="error" class="errorbox" role="alert">{{error}}</p><p v-if="notice" class="notice" role="status">{{notice}}</p>
  <template v-if="!route.params.id">
   <div class="row"><button class="primary" @click="showNew=!showNew">New job</button><button @click="reload">Refresh</button></div>
   <form v-if="showNew" class="action-box" @submit.prevent="submit">
    <div class="field"><label for="source">Approved data source *</label><select id="source" required v-model="source">
      <option value="">Select a source</option><option v-for="s in sources" :key="s.sourceId" :value="s.sourceId" :disabled="s.available===false">{{label(s.sourceId)}}{{s.available===false?' (disabled)':''}}</option></select></div>
    <p v-if="chosenSource?.licenseSummary" class="small muted">{{chosenSource.licenseSummary}}</p>
    <div v-if="isTemplate" class="field">
      <label for="template">Authorized metadata file</label><input :key="source" type="file" id="template" required accept=".json,.csv,.xlsx,.xml" @change="selectFile">
      <p class="small muted">JSON, CSV, XLSX or XML. Maximum 100 MiB per file.</p>
      <label class="row"><input v-model="authorizedFile" type="checkbox" required>I confirm this file contains only public or expressly authorized metadata.</label>
      <p v-if="staged" class="notice" role="status">{{staged.rowCount??'—'}} records staged in {{staged.batchCount??'—'}} batches.</p>
    </div>
    <div class="two">
      <div class="field"><label for="harvest-mode">Run mode</label><select id="harvest-mode" v-model="mode"><option value="INCREMENTAL">Incremental</option><option value="FULL">Full</option></select></div>
      <div class="field"><label for="harvest-fields">Limit to research fields</label><select id="harvest-fields" v-model="fieldIds" multiple size="3">
        <option v-for="field in fields" :key="field.value" :value="field.value">{{field.label}}</option></select></div>
      <label class="field">First year <input type="number" v-model="fromYear" min="1000" max="2100"></label>
      <label class="field">Last year <input type="number" v-model="toYear" min="1000" max="2100"></label>
    </div>
    <fieldset v-if="chosenSource" class="facet-group"><legend>Record types</legend><div class="checks"><label v-for="kind in chosenSource.supportedTypes" :key="kind">
      <input type="checkbox" v-model="types" :value="kind">{{typeLabel(kind)}}</label></div></fieldset>
    <p class="notice">Save a draft first. Start it explicitly from the job details.</p><button class="primary" :disabled="busy||!types.length">Save job</button>
   </form>
   <div v-if="taskPage?.summary" class="stats pad-top">
    <div class="stat"><strong>{{taskPage.summary.runningCount}}</strong><span>Running</span></div>
    <div class="stat"><strong>{{taskPage.summary.completedTodayCount}}</strong><span>Completed today</span></div>
    <div class="stat"><strong>{{taskPage.summary.attentionCount}}</strong><span>Needs attention</span></div>
    <div class="stat"><strong>{{taskPage.summary.indexedTodayCount}}</strong><span>Indexed today</span></div>
    <div v-if="(taskPage.summary.backlogCount??0)>0" class="stat"><strong>{{taskPage.summary.backlogCount}}</strong><span>Catch-up backlog</span></div>
   </div>
   <form class="row pad-top" @submit.prevent="router.push('/admin/tasks'+qs({sourceId:filterSource,status:filterStatus,mode:filterMode,createdFrom,createdTo}))">
    <label>Source <select v-model="filterSource"><option value="">All sources</option><option v-for="s in sources" :key="s.sourceId" :value="s.sourceId">{{label(s.sourceId)}}</option></select></label>
    <label>Status <select v-model="filterStatus"><option value="">All statuses</option><option v-for="st in taskStatuses" :key="st" :value="st">{{st}}</option></select></label>
    <label>Mode <select v-model="filterMode"><option value="">All modes</option><option value="INCREMENTAL">Incremental</option><option value="FULL">Full</option></select></label>
    <label>From <input v-model="createdFrom" type="date"></label>
    <label>To <input v-model="createdTo" type="date"></label>
    <button>Filter</button>
    <button type="button" @click="router.push('/admin/tasks')">Reset</button>
   </form>
   <form class="row pad-top" @submit.prevent="findJob"><label for="find-id">Job ID</label><input id="find-id" required v-model="jobId"><button>Open job</button></form>
   <div v-if="taskPage" class="table-scroll pad-top"><p v-if="!rows.length" class="empty">No harvesting jobs match.</p>
    <table v-else><thead><tr><th>Job</th><th>Source</th><th>Mode</th><th>Status</th><th>Stage</th><th>Progress</th><th>Created</th></tr></thead>
    <tbody><tr v-for="r in rows" :key="r.taskId"><td><RouterLink :to="{path:'/admin/tasks/'+encodeURIComponent(r.taskId),query:{from:route.fullPath}}">{{r.taskId}}</RouterLink></td>
    <td>{{label(r.sourceId)}}</td><td>{{r.mode??'—'}}</td><td>{{r.status}} <span v-if="r.truncated||r.hasBacklog" class="tag orange">Backlog</span></td><td>{{r.phase}}</td><td>{{r.progress==null?'—':r.progress+'%'}}</td><td>{{r.createdAt??'—'}}</td></tr></tbody></table>
    <PageLinks v-bind="taskPage" /></div>
  </template>
  <div v-if="job">
   <p class="id-text">{{job.taskId}}</p><p><span class="tag">{{job.status}}</span> <span class="tag">{{job.phase}}</span> <span v-if="job.truncated||job.hasBacklog" class="tag orange">Catch-up backlog</span> {{job.progress==null?'Progress unavailable':job.progress+'%'}}</p>
   <p v-if="job.errorCode" class="errorbox" role="alert">{{job.errorCode}}</p>
   <p v-if="job.truncated||job.hasBacklog" class="notice">This run reached the live-source limit. Its continuation cursor was saved so the next run will resume from this point while keeping the confirmed watermark intact.</p>
   <p v-if="job.checkpoint" class="small muted">Checkpoint · {{job.governBatch??0}} / {{job.fetchBatches??0}} governed batches · {{job.checkpoint.savedAt}}</p>
   <div class="row"><button v-for="cmd in job.allowedActions" :key="cmd" :disabled="busy" @click="command(cmd)">{{cmd==='start'?'Start / Resume':cmd==='retry'?'Retry this source':'Stop safely'}}</button><button @click="reload">Refresh</button></div>
   <div class="stats"><div class="stat"><strong>{{job.fetchedCount??0}}</strong><span>Fetched</span></div><div class="stat"><strong>{{job.processedCount??0}}</strong><span>Processed</span></div>
    <div class="stat"><strong>{{job.indexedCount??0}}</strong><span>Indexed</span></div><div class="stat"><strong>{{job.quarantinedCount??0}}</strong><span>Quarantined</span></div></div>
   <details class="diagnostics" :open="job.status==='FAILED'||!!route.query.diagnostics" v-if="diagnostic"><summary>Troubleshooting</summary><dl class="kv">
    <dt>Category</dt><dd>{{diagnostic.category}}</dd><dt>Error code</dt><dd>{{diagnostic.errorCode??'—'}}</dd>
    <dt>HTTP status</dt><dd>{{diagnostic.response?.httpStatus??'Not recorded'}}</dd><dt>Content type</dt><dd>{{diagnostic.response?.contentType??'Not recorded'}}</dd>
   </dl><ul class="rowlist"><li v-for="check in diagnostic.checks" :key="check.key">{{check.key}} · {{check.status}}</li></ul>
   <p v-if="diagnostic.allowedAlternativeSourceIds?.length">Available alternatives · {{diagnostic.allowedAlternativeSourceIds.map(label).join(', ')}}</p>
   <p>No new request was sent to the source by these checks.</p></details>
   <p class="row"><RouterLink :to="backToList">Back to jobs</RouterLink><RouterLink :to="{path:route.path,query:{...route.query,report:'1'}}">Full job report</RouterLink>
     <RouterLink :to="{path:'/admin/governance',query:{taskId:job.taskId,status:'ALL'}}">Review data issues</RouterLink></p>
   <section v-if="report&&route.query.report" class="section-gap"><h2>Execution report</h2><p>{{report.partial?'In progress':'Final'}} · {{report.durationSeconds??'—'}} seconds</p>
    <p v-if="report.qualitySummary">Unclassified records · {{report.qualitySummary.unclassifiedCount}}</p>
    <ul class="rowlist"><li v-for="stage in report.stageCounts" :key="stage.stage">{{stage.stage}} · {{stage.count}}</li></ul>
    <dl v-if="report.outcomes" class="kv"><template v-for="[key,text] in [['insertedCount','Inserted'],['updatedCount','Updated'],['linkedCount','Linked'],
      ['unchangedCount','Unchanged'],['staleCount','Older version'],['filteredCount','Out of scope'],['reviewCount','Needs entity review']]">
      <dt>{{text}}</dt><dd>{{report.outcomes[key!]??0}}</dd></template></dl>
    <p v-if="!report.errors.length" class="small muted">No errors recorded.</p>
    <table v-else><thead><tr><th>Record</th><th>Stage</th><th>Error</th></tr></thead><tbody>
      <tr v-for="(issue,i) in report.errors" :key="i"><td>{{issue.recordId}}</td><td>{{issue.stage}}</td><td>{{issue.errorCode}} · {{issue.message}}</td></tr>
    </tbody></table><div class="pager"><span>{{report.errorTotal}} recorded errors</span><div class="row">
      <RouterLink v-if="report.errorPage>1" :to="{path:route.path,query:{report:'1',errorPage:report.errorPage-1}}">Previous errors</RouterLink>
      <RouterLink v-if="report.errorPage*report.errorPageSize<report.errorTotal" :to="{path:route.path,query:{report:'1',errorPage:report.errorPage+1}}">Next errors</RouterLink>
    </div></div>
   </section>
  </div>
  </template>
 </section>
</div>
</template>
