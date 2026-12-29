<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {api,qs,referenceNames} from './api'
import type {Page,Researcher} from './api'
import {label} from './catalog'
import {message,useMutation} from './workflow'
import type {Material} from './workflow'
import type {Claim} from './claims'
import AdminNav from './AdminNav.vue'
import EvidenceFiles from './EvidenceFiles.vue'
import PageLinks from './PageLinks.vue'

const route=useRoute(),router=useRouter()
const admin=computed(()=>route.path.startsWith('/admin/'))
const base=computed(()=>admin.value?'/admin/claims':'/claims')
const rows=ref<Page<Claim>|null>(null),claim=ref<Claim|null>(null),draft=ref<Researcher|null>(null),profile=ref<Researcher|null>(null)
const status=ref(''),search=ref(''),comment=ref(''),reason=ref(''),checked=ref<string[]>([])
const pendingDecision=ref<string|null>(null),validationError=ref('')
const files=ref<Material[]>([]),appealFiles=ref<Material[]>([]),uploading=ref(false)
const loading=ref(false),loadError=ref(''),revision=ref(0)
const {busy,error,run,write}=useMutation()
const statuses=['PENDING_REVIEW','RETURNED','APPROVED','REJECTED','APPEALING','SUBMITTED']
const checks=computed(()=>[ ['EMAIL','Institutional email'],['IDENTITY','Identity evidence'],...(!draft.value?[['REPRESENTATIVE_WORKS','Representative works']]:[]) ])
const decisionLabels:Record<string,string>={APPROVE:'Approve and grant access',RETURN:'Return for more information',REJECT:'Reject application'}

watch(()=>[route.fullPath,revision.value],async(_url,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  const options={signal:ctl.signal}
  loading.value=true;loadError.value='';validationError.value='';pendingDecision.value=null;rows.value=null;claim.value=null;draft.value=null;profile.value=null
  files.value=[];appealFiles.value=[];checked.value=[];comment.value='';reason.value=''
  status.value=String(route.query.status??(admin.value?'PENDING_REVIEW':''));search.value=String(route.query.q??'')
  try{
    if(!route.params.id){
      const result=await api<Page<Claim>>((admin.value?'/admin/claims':'/claims/mine')+qs({status:status.value,q:search.value,page:route.query.page??1}),options)
      if(!ctl.signal.aborted)rows.value=result
      return
    }
    const path='/claims/'+encodeURIComponent(String(route.params.id))
    const [detail,creation]=await Promise.all([api<Claim>(path,options),api<{profile:Researcher|null}>(path+'/new-profile',options)])
    if(ctl.signal.aborted)return
    claim.value=detail;draft.value=creation.profile;files.value=detail.materials??[]
    if(!draft.value){
      const target=await api<Researcher>('/scholars/'+encodeURIComponent(detail.scholarId),options)
      if(!ctl.signal.aborted)profile.value=target
    }
  }catch(e){if(!ctl.signal.aborted)loadError.value=message(e)}
  finally{if(!ctl.signal.aborted)loading.value=false}
},{immediate:true})

function requestReview(decision:string){
  validationError.value=''
  if(!claim.value)return
  if(decision==='APPROVE'&&checked.value.length!==checks.value.length){validationError.value='Confirm all identity checks before approving.';return}
  if(decision!=='APPROVE'&&!comment.value.trim()){validationError.value='Enter a reason for returning or rejecting the application.';return}
  pendingDecision.value=decision
}
function confirmReview(){return run(async()=>{
  if(!claim.value||!pendingDecision.value)return
  const decision=pendingDecision.value
  await write(`/admin/claims/${claim.value.claimId}/review`,{decision,comment:comment.value.trim(),checkedItems:checked.value,expectedVersion:claim.value.version})
  pendingDecision.value=null
  revision.value++
})}
function acceptAppeal(){return run(async()=>{
  if(!claim.value)return
  await write(`/admin/claims/${claim.value.claimId}/appeal/accept`,{comment:comment.value,expectedVersion:claim.value.version})
  revision.value++
})}
function appeal(){return run(async()=>{
  if(!claim.value)return
  await write(`/claims/${claim.value.claimId}/appeal`,{reason:reason.value.trim(),expectedVersion:claim.value.version,
    materialIds:appealFiles.value.map(file=>file.materialId)})
  revision.value++
})}
</script>

<template>
  <div :class="admin?'admin':'wrap'">
    <AdminNav v-if="admin" />
    <section :class="admin?'adminmain':undefined">
      <div class="crumb"><RouterLink :to="base">{{admin?'Profile claims':'My profile claims'}}</RouterLink><span v-if="route.params.id"> / Application</span></div>
      <h1>{{route.params.id?(claim?.scholarName??'Profile application'):(admin?'Profile claim review':'My profile claims')}}</h1>
      <p v-if="loading" class="load" role="status">Loading claims…</p>
      <p v-if="loadError||error||validationError" class="errorbox" role="alert">{{loadError||error||validationError}} <button v-if="loadError" type="button" @click="revision++">Retry</button></p>
      <template v-if="!route.params.id">
        <form class="row pad-top" @submit.prevent="router.push(base+qs({status,q:search}))">
          <label>Status <select v-model="status"><option v-if="!admin" value="">All statuses</option>
            <option v-for="item in statuses" :key="item" :value="item">{{label(item)}}</option></select></label>
          <label v-if="admin">Researcher <input v-model="search" maxlength="120"></label><button>Filter</button>
          <RouterLink v-if="!admin" to="/profile-claim">Claim a profile</RouterLink>
        </form>
        <div v-if="rows" class="table-scroll pad-top">
          <p v-if="!rows.list.length" class="empty">No applications match this view.</p>
          <table v-else><thead><tr><th>Researcher</th><th>Status</th><th>Submitted</th></tr></thead><tbody>
            <tr v-for="item in rows.list" :key="item.claimId"><td><RouterLink :to="`${base}/${item.claimId}`">{{item.scholarName||item.claimId}}</RouterLink></td>
              <td>{{label(item.status)}}</td><td>{{item.submittedAt}}</td></tr>
          </tbody></table><PageLinks v-bind="rows" />
        </div>
      </template>
      <template v-if="claim">
        <p class="row"><span class="tag">{{label(claim.status)}}</span><span class="small muted">{{claim.claimId}} · {{claim.submittedAt}}</span></p>
        <p v-if="profile"><RouterLink :to="`/scholar/${profile.scholarId}`">{{profile.name}}</RouterLink> · {{referenceNames(profile.institutions)}}</p>
        <p v-if="draft">New profile · {{draft.title||'Researcher'}} · {{referenceNames(draft.institutions)}}</p>
        <p v-if="claim.reviewComment" class="notice">Reviewer feedback · {{claim.reviewComment}}</p>
        <div class="rightgrid section-gap">
          <section>
            <h2>Supporting information</h2>
            <p>Institutional email · {{claim.maskedEmail??'—'}} {{claim.emailVerified?'(verified)':''}}</p>
            <p v-if="claim.verifiedOrcid">Verified ORCID · {{claim.verifiedOrcid}}</p>
            <p v-if="claim.statement" class="preline">{{claim.statement}}</p>
            <ul v-if="claim.representativeAchievementIds?.length" class="rowlist">
              <li v-for="id in claim.representativeAchievementIds" :key="id"><RouterLink :to="`/record/${id}`">Representative work {{id}}</RouterLink></li>
            </ul>
            <EvidenceFiles v-model="files" :scholar-id="claim.scholarId" />
            <div v-if="admin&&claim.status==='PENDING_REVIEW'" class="action-box">
              <h2>Review the application</h2><div class="checks"><label v-for="[value,name] in checks" :key="value">
                <input v-model="checked" type="checkbox" :value="value" :disabled="!!pendingDecision||busy"> {{name}}</label></div>
              <label class="field">Reviewer feedback <textarea v-model="comment" rows="3" maxlength="2000" :disabled="!!pendingDecision"></textarea></label>
              <div v-if="!pendingDecision" class="form-actions">
                <button type="button" class="primary" :disabled="busy" @click="requestReview('APPROVE')">Approve and grant access</button>
                <button type="button" :disabled="busy" @click="requestReview('RETURN')">Return for more information</button>
                <button type="button" :disabled="busy" @click="requestReview('REJECT')">Reject</button>
              </div>
              <div v-else class="notice" role="dialog" aria-label="Confirm review decision">
                <h3>Confirm review decision</h3>
                <p><strong>Decision:</strong> {{decisionLabels[pendingDecision]??pendingDecision}}</p>
                <p><strong>Researcher:</strong> {{claim.scholarName||claim.scholarId}} ({{claim.claimId}})</p>
                <p v-if="comment.trim()"><strong>Feedback:</strong> {{comment.trim()}}</p>
                <div class="form-actions pad-top">
                  <button type="button" class="primary" :disabled="busy" @click="confirmReview">Confirm and submit</button>
                  <button type="button" :disabled="busy" @click="pendingDecision=null">Cancel</button>
                </div>
              </div>
            </div>
            <div v-if="admin&&claim.status==='APPEALING'" class="action-box"><h2>Appeal review</h2>
              <p class="small muted">An administrator other than the original rejecting reviewer must make the final decision.</p>
              <label class="field">Acceptance note <textarea v-model="comment" rows="3" maxlength="2000"></textarea></label>
              <button :disabled="busy" @click="acceptAppeal">Accept appeal for review</button>
            </div>
            <template v-if="!admin">
              <RouterLink v-if="claim.status==='APPROVED'" class="action-link pad-top" :to="`/workspace/${claim.scholarId}`">Manage my profile</RouterLink>
              <RouterLink v-if="claim.allowedActions?.includes('RESUBMIT')" class="action-link pad-top"
                :to="draft?'/profile-claim/new':{path:`/claim/${claim.scholarId}`,query:{claimId:claim.claimId}}">Supply more evidence</RouterLink>
              <form v-if="claim.allowedActions?.includes('APPEAL')" class="action-box" @submit.prevent="appeal">
                <h2>Appeal this decision</h2><p v-if="claim.appealDeadline" class="small muted">Available until {{claim.appealDeadline}}.</p>
                <label class="field">Reason <textarea v-model="reason" rows="3" maxlength="2000" minlength="10" required></textarea></label>
                <EvidenceFiles v-model="appealFiles" :scholar-id="claim.scholarId" editable @uploading="uploading=$event" />
                <button :disabled="busy||uploading">Submit appeal</button>
              </form>
            </template>
          </section>
          <aside><section class="card"><h2>Review history</h2>
            <p v-if="!claim.reviewHistory?.length" class="small muted">No decisions recorded.</p>
            <div v-for="decision in claim.reviewHistory" :key="decision.reviewId"><strong>{{label(decision.decision)}}</strong>
              <div class="small muted">{{decision.reviewedAt}}</div><p v-if="decision.comment">{{decision.comment}}</p></div>
          </section></aside>
        </div>
      </template>
    </section>
  </div>
</template>
