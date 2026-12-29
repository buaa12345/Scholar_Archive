<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {api,qs} from './api'
import type {Page} from './api'
import {label,typeLabel} from './catalog'
import {changeStatus} from './changes'
import type {ChangeRequest} from './changes'
import AdminNav from './AdminNav.vue'
import EvidenceFiles from './EvidenceFiles.vue'
import PageLinks from './PageLinks.vue'
import {message,useMutation} from './workflow'
import type {Material} from './workflow'

const route=useRoute(),router=useRouter(),admin=computed(()=>route.path.startsWith('/admin/'))
const base=computed(()=>admin.value?'/admin/changes':'/changes')
const list=ref<Page<ChangeRequest>|null>(null),item=ref<ChangeRequest|null>(null),materials=ref<Material[]>([])
const status=ref(''),type=ref(''),search=ref(''),comment=ref(''),loading=ref(false),loadError=ref(''),revision=ref(0)
const {busy,error,run,write}=useMutation()
const statuses=['PENDING_REVIEW','RETURNED','APPROVED','REJECTED','APPLIED']
const compare=computed(()=>fields(item.value?.changeContent??{},item.value?.reviewBaseContent??{}))

function fields(proposed:Record<string,unknown>,before:Record<string,unknown>,prefix=''):{name:string;before:unknown;value:unknown}[]{
  return Object.entries(proposed).flatMap(([key,value])=>{
    const name=prefix+label(key.replace(/([A-Z])/g,' $1'))
    if(value&&typeof value==='object'&&!Array.isArray(value))return fields(value as Record<string,unknown>,(before[key]??{}) as Record<string,unknown>,name+' / ')
    return [{name,before:before[key],value}]
  })
}
function display(value:unknown):string{
  if(value==null||value==='')return '—'
  if(Array.isArray(value))return value.length?value.map(display).join('\n'):'—'
  if(typeof value==='object'){
    const data=value as {name?:string;contributorRole?:string}
    if(data.name)return data.name+(data.contributorRole?` (${label(data.contributorRole)})`:'')
    return Object.entries(value).map(([key,field])=>`${label(key)} · ${display(field)}`).join('\n')
  }
  return String(value)
}
watch(()=>[route.fullPath,revision.value],async(_url,_old,onCleanup)=>{
  const ctl=new AbortController();let timer:ReturnType<typeof setTimeout>|undefined
  onCleanup(()=>{ctl.abort();clearTimeout(timer)})
  const id=String(route.params.id??'')
  if(item.value?.applicationId!==id){item.value=null;comment.value='';materials.value=[]}
  loading.value=true;loadError.value=''
  status.value=String(route.query.status??(admin.value?'PENDING_REVIEW':''));type.value=String(route.query.changeType??'');search.value=String(route.query.q??'')
  async function readDetail(){
    const result=await api<ChangeRequest>('/change-applications/'+encodeURIComponent(id),{signal:ctl.signal})
    if(ctl.signal.aborted)return
    item.value=result;materials.value=result.materials??[];loadError.value=''
    if(result.status==='APPROVED'&&result.reviewSyncStatus==='PENDING'||result.indexSyncStatus==='PENDING')timer=setTimeout(()=>readDetail().catch(e=>{
      if(!ctl.signal.aborted)loadError.value=message(e)
    }),1500)
  }
  try{
    if(id)await readDetail()
    else{
      const result=await api<Page<ChangeRequest>>((admin.value?'/admin/change-applications':'/change-applications/mine')+qs({
        status:status.value,changeType:type.value,q:search.value,scholarId:route.query.scholarId,page:route.query.page??1,
      }),{signal:ctl.signal})
      if(!ctl.signal.aborted)list.value=result
    }
  }catch(e){if(!ctl.signal.aborted)loadError.value=message(e)}
  finally{if(!ctl.signal.aborted)loading.value=false}
},{immediate:true})

function review(decision:string){return run(async()=>{
  if(!item.value)return
  if(decision!=='APPROVE'&&!comment.value.trim())throw Error('Enter feedback for the applicant.')
  await write(`/admin/change-applications/${item.value.applicationId}/review`,{decision,comment:comment.value.trim(),expectedVersion:item.value.version})
  comment.value='';revision.value++
})}
</script>

<template>
  <div :class="admin?'admin':'wrap'">
    <AdminNav v-if="admin" />
    <section :class="admin?'adminmain':undefined">
      <div class="crumb"><RouterLink :to="base">{{admin?'Record change review':'My record requests'}}</RouterLink><span v-if="route.params.id"> / Request details</span></div>
      <h1>{{route.params.id?'Record request':admin?'Record change review':'My record requests'}}</h1>
      <p v-if="loading" class="load" role="status">Loading requests…</p>
      <p v-if="loadError||error" class="errorbox" role="alert">{{loadError||error}} <button v-if="loadError" @click="revision++">Retry</button></p>
      <template v-if="!route.params.id">
        <form v-if="admin" class="row pad-top" @submit.prevent="router.push(base+qs({status,changeType:type,q:search}))">
          <label>Status <select v-model="status"><option v-for="entry in statuses" :key="entry" :value="entry">{{label(entry)}}</option></select></label>
          <label>Request type <select v-model="type"><option value="">All types</option><option value="CREATE">New record</option><option value="CORRECTION">Correction</option></select></label>
          <label>Title, scholar or request ID <input v-model="search" maxlength="100"></label><button>Filter</button>
        </form>
        <div v-else class="row"><RouterLink to="/workspace">My workspace</RouterLink><RouterLink :to="{path:'/change/new',query:{scholarId:route.query.scholarId}}">Add a research record</RouterLink></div>
        <div v-if="list" class="table-scroll pad-top"><p v-if="!list.list.length" class="empty">No requests match this view.</p>
          <table v-else><thead><tr><th>Request</th><th>Type</th><th>Status</th><th>Submitted</th></tr></thead><tbody>
            <tr v-for="request in list.list" :key="request.applicationId"><td><RouterLink :to="`${base}/${request.applicationId}`">{{request.title||request.applicationId}}</RouterLink></td>
              <td>{{request.changeType==='CREATE'?'New record':'Correction'}}</td><td>{{changeStatus(request)}}</td><td>{{request.submittedAt}}</td></tr>
          </tbody></table><PageLinks v-bind="list" />
        </div>
      </template>
      <template v-if="item">
        <p class="row"><span class="tag" role="status">{{changeStatus(item)}}</span><span class="small muted">{{item.applicationId}} · {{item.submittedAt}}</span></p>
        <p class="row"><span>{{typeLabel(item.achievementType)}}</span><RouterLink :to="`/scholar/${item.scholarId}`">Applicant’s profile</RouterLink>
          <RouterLink v-if="item.achievementId" :to="`/record/${item.achievementId}`">View public record</RouterLink></p>
        <p v-if="item.reviewComment" class="notice">Reviewer feedback · {{item.reviewComment}}</p>
        <div class="rightgrid section-gap"><section>
          <h2>Proposed metadata</h2>
          <div class="table-scroll"><table><thead><tr><th>Field</th><th v-if="item.changeType==='CORRECTION'">Before submission</th><th>Proposed value</th></tr></thead><tbody>
            <tr v-for="field in compare" :key="field.name"><th scope="row">{{field.name}}</th>
             <td v-if="item.changeType==='CORRECTION'" class="preline">{{display(field.before)}}</td><td class="preline">{{display(field.value)}}</td></tr>
          </tbody></table></div>
          <p v-if="item.statement" class="preline pad-top">{{item.statement}}</p>
          <EvidenceFiles v-model="materials" :scholar-id="item.scholarId" />
          <div v-if="admin&&item.status==='PENDING_REVIEW'" class="action-box">
            <label class="field">Reviewer feedback <textarea v-model="comment" maxlength="2000" rows="3"></textarea></label>
            <div class="form-actions"><button class="primary" :disabled="busy" @click="review('APPROVE')">Approve for publication</button>
              <button :disabled="busy" @click="review('RETURN')">Return for changes</button><button :disabled="busy" @click="review('REJECT')">Reject</button></div>
          </div>
          <RouterLink v-if="!admin&&item.allowedActions?.includes('RESUBMIT')" class="action-link pad-top" :to="`/changes/${item.applicationId}/edit`">Revise and resubmit</RouterLink>
        </section><aside><section class="card"><h2>Review history</h2><p v-if="!item.reviewHistory?.length" class="small muted">No decisions recorded.</p>
          <div v-for="decision in item.reviewHistory" :key="decision.reviewId"><strong>{{label(decision.decision)}}</strong>
            <div class="small muted">{{decision.reviewedAt}}</div><p v-if="decision.comment">{{decision.comment}}</p></div>
        </section></aside></div>
      </template>
    </section>
  </div>
</template>
