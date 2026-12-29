<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {api,qs,referenceName,referenceNames} from './api'
import type {Page,Researcher,RecordItem,Reference} from './api'
import {catalogOptions} from './catalog'
import {claimProgress,claimProgressKey} from './claims'
import type {Claim,Draft,ClaimProgress} from './claims'
import EvidenceFiles from './EvidenceFiles.vue'
import {message,useMutation} from './workflow'
import type {Material} from './workflow'

const demo=import.meta.env.VITE_WORKFLOW_DEMO==='1'
const route=useRoute(),router=useRouter()
const creating=computed(()=>route.path==='/profile-claim/new')
const claimId=computed(()=>typeof route.query.claimId==='string'?route.query.claimId:'')
const scholar=ref<Researcher|null>(null),draft=ref<Draft|null>(null),prior=ref<Claim|null>(null)
const form=ref({name:'',title:'',email:'',institutionIds:[] as string[],fieldIds:[] as string[]})
const fields=ref<{value:string;label:string}[]>([]),institutions=ref<Reference[]>([])
const email=ref(''),code=ref(''),challenge=ref(''),emailProof=ref(''),orcidProof=ref('')
const materials=ref<Material[]>([]),statement=ref(''),consent=ref(false),uploading=ref(false)
const works=ref<string[]>([]),choices=ref<RecordItem[]>([]),workPage=ref(1),workTotal=ref(0),workQuery=ref('')
const findWorks=ref('')
const loading=ref(false),returnNotice=ref(''),loadError=ref(''),workLoading=ref(false),workError=ref('')
const {busy,error,run,write}=useMutation()
const owner=computed(()=>creating.value?draft.value?.scholarId:scholar.value?.scholarId)
const editable=computed(()=>creating.value?(!draft.value||['DRAFT','RETURNED'].includes(draft.value.status)):
  !!scholar.value&&(!!prior.value?prior.value.allowedActions?.includes('RESUBMIT'):scholar.value.viewerContext?.canClaim))
const draftClean=computed(()=>!creating.value||!!draft.value&&JSON.stringify(form.value)===JSON.stringify(draftFields(draft.value)))
const existing=computed(()=>prior.value?.claimId??scholar.value?.viewerContext?.activeClaimId??draft.value?.claimId)

function draftFields(value:Draft){return {name:value.name,title:value.title??'',email:value.email,
  institutionIds:value.institutions.flatMap(i=>i.institutionId?[i.institutionId]:[]),fieldIds:value.fields.flatMap(i=>i.fieldId?[i.fieldId]:[])}}
function setDraft(value:Draft){draft.value=value;form.value=draftFields(value);email.value=value.email}
function restorePrevious(value:Claim){
  prior.value=value;works.value=value.representativeAchievementIds??[];statement.value=value.statement??'';materials.value=value.materials??[]
}
async function reusableEvidence(claim:Claim,signal:AbortSignal){
  if(!claim.allowedActions?.includes('RESUBMIT'))return
  const saved=await api<{email?:string;emailVerificationId?:string;orcidVerificationId?:string}>(`/claims/${claim.claimId}/resubmission-evidence`,{signal})
  if(signal.aborted)return
  email.value=saved.email??email.value;emailProof.value=saved.emailVerificationId??'';orcidProof.value=saved.orcidVerificationId??''
}
watch(()=>route.fullPath,async(path,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  const options={signal:ctl.signal}
  loading.value=true;loadError.value='';returnNotice.value='';scholar.value=null;draft.value=null;prior.value=null
  email.value='';code.value='';challenge.value='';emailProof.value='';orcidProof.value='';materials.value=[];works.value=[]
  statement.value='';consent.value=false;workPage.value=1;workQuery.value='';findWorks.value=''
  try{
    if(creating.value){
      const [saved,optionsList]=await Promise.all([api<{draft:Draft|null}>('/profile-drafts/mine',options),catalogOptions(ctl.signal,true)])
      if(ctl.signal.aborted)return
      fields.value=optionsList.fields;institutions.value=optionsList.institutions
      if(saved.draft){
        setDraft(saved.draft)
        if(saved.draft.claimId&&saved.draft.status==='RETURNED'){
          const previous=await api<Claim>(`/claims/${saved.draft.claimId}`,options)
          if(!ctl.signal.aborted){restorePrevious(previous);await reusableEvidence(previous,ctl.signal)}
        }
      }
    }else{
      const target=await api<Researcher>(`/scholars/${encodeURIComponent(String(route.params.scholarId))}`,options)
      if(ctl.signal.aborted)return
      scholar.value=target
      if(claimId.value){
        const previous=await api<Claim>(`/claims/${encodeURIComponent(claimId.value)}`,options)
        if(previous.scholarId!==target.scholarId)throw Error('This application belongs to a different profile.')
        if(!ctl.signal.aborted){restorePrevious(previous);await reusableEvidence(previous,ctl.signal)}
      }
    }
    if(ctl.signal.aborted)return
    const progress=claimProgress()
    if(progress?.returnTo===path&&progress.scholarId===owner.value){
      email.value=progress.email;emailProof.value=progress.emailProof;works.value=progress.works;materials.value=progress.materials
      statement.value=progress.statement;consent.value=progress.consent;orcidProof.value=progress.orcidProof??''
      returnNotice.value=progress.error??''
      sessionStorage.removeItem(claimProgressKey)
    }
  }catch(e){if(!ctl.signal.aborted)loadError.value=message(e)}
  finally{if(!ctl.signal.aborted)loading.value=false}
},{immediate:true})

watch(()=>[scholar.value?.scholarId,workPage.value,workQuery.value],async(_values,_prev,onCleanup)=>{
  choices.value=[];workTotal.value=0;workError.value=''
  if(!scholar.value)return
  const ctl=new AbortController();onCleanup(()=>ctl.abort());workLoading.value=true
  const base=workQuery.value?'/search/achievements':'/scholars/'+encodeURIComponent(scholar.value.scholarId)+'/achievements'
  try{
    const data=await api<Page<RecordItem>>(base+qs({q:workQuery.value,dataScope:demo&&workQuery.value?'SIMULATED':undefined,page:workPage.value,pageSize:12}),{signal:ctl.signal})
    if(!ctl.signal.aborted){choices.value=data.list;workTotal.value=data.total}
  }catch(e){if(!ctl.signal.aborted)workError.value=message(e)}
  finally{if(!ctl.signal.aborted)workLoading.value=false}
})

function saveDraft(){return run(async()=>{
  const previousEmail=draft.value?.email
  const {draft:saved}=await api<{draft:Draft}>('/profile-drafts/mine',{method:'PUT',body:{...form.value,...(draft.value?{expectedVersion:draft.value.draftVersion}:{})}})
  setDraft(saved)
  if(saved.email!==previousEmail){challenge.value='';emailProof.value='';code.value=''}
})}
function sendEmail(){return run(async()=>{
  const {verificationId}=await api<{verificationId:string}>('/claim-email-verifications',{method:'POST',body:{scholarId:owner.value,email:email.value.trim()}})
  challenge.value=verificationId;emailProof.value=''
})}
function fillDemoCode(){return run(async()=>{
  const result=await api<{code:string}>('/demo/inbox/'+encodeURIComponent(challenge.value))
  code.value=result.code
})}
function verifyEmail(){return run(async()=>{
  const check=await api<{emailVerificationId:string}>(`/claim-email-verifications/${challenge.value}/verify`,{method:'POST',body:{code:code.value.trim()}})
  emailProof.value=check.emailVerificationId;challenge.value='';code.value=''
})}
function authorizeOrcid(){return run(async()=>{
  if(!owner.value)return
  const response=await fetch('/demo/config.json')
  if(!response.ok)throw Error('ORCID configuration is unavailable.')
  const {orcidRedirect}=await response.json() as {orcidRedirect:string}
  const original=await api<{authorizationId:string;authorizationUrl:string}>('/claim-orcid-authorizations',{method:'POST',body:{scholarId:owner.value,redirectUri:orcidRedirect}})
  const url=new URL(original.authorizationUrl,location.origin)
  if(!(url.origin===location.origin&&url.pathname==='/demo/orcid-consent')&&
    !(url.protocol==='https:'&&['orcid.org','sandbox.orcid.org'].includes(url.host)&&!url.username&&!url.password))throw Error('Unexpected ORCID authorization address.')
  const saved:ClaimProgress={returnTo:route.fullPath,scholarId:owner.value,authorizationId:original.authorizationId,redirectUri:orcidRedirect,
    email:email.value,emailProof:emailProof.value,materials:materials.value,works:works.value,statement:statement.value,consent:consent.value}
  sessionStorage.setItem(claimProgressKey,JSON.stringify(saved))
  location.assign(url.href)
})}
function submit(){return run(async()=>{
  if(!owner.value||!editable.value||!draftClean.value)return
  if(!emailProof.value)throw Error('Verify your institutional email first.')
  if(!orcidProof.value&&!materials.value.some(item=>item.materialType==='INSTITUTION_PROOF'))throw Error('Verify your ORCID iD or upload evidence of affiliation.')
  const input={emailVerificationId:emailProof.value,orcidVerificationId:orcidProof.value||null,
    materialIds:materials.value.map(item=>item.materialId),statement:statement.value,consent:consent.value}
  let saved:Claim
  if(creating.value&&draft.value){
    saved=await write(`/profile-drafts/${owner.value}/submit`,{...input,draftVersion:draft.value.draftVersion,
      ...(draft.value.claimVersion?{expectedVersion:draft.value.claimVersion}:{})})
  }else{
    if(!works.value.length||works.value.length>3)throw Error('Select one to three representative works.')
    const body={...input,scholarId:owner.value,representativeAchievementIds:works.value}
    saved=prior.value?await write(`/claims/${prior.value.claimId}`,{...body,expectedVersion:prior.value.version},'PUT'):await write('/claims',body)
  }
  await router.push(`/claims/${saved.claimId}`)
})}
</script>

<template>
  <div class="wrap">
    <div class="crumb"><RouterLink to="/profile-claim">Profile claim</RouterLink> / {{creating?'New profile':'Identity verification'}}</div>
    <h1>{{creating?'Request a researcher profile':prior?'Update your claim':'Claim a researcher profile'}}</h1>
    <p v-if="loading" class="load" role="status">Loading profile information…</p>
    <p v-if="loadError" class="errorbox" role="alert">{{loadError}}</p>
    <p v-if="error||returnNotice" class="errorbox" role="alert">{{error||returnNotice}}</p>
    <div v-if="!loading&&!loadError" class="rightgrid section-gap">
      <section>
        <p v-if="scholar" class="notice">Profile to claim · <RouterLink :to="`/scholar/${scholar.scholarId}`">{{scholar.name}}</RouterLink> · {{referenceNames(scholar.institutions)}}</p>
        <p v-if="!editable" class="notice">{{existing?'This application is already in progress or has a decision.':'This profile is unavailable to claim.'}}
          <RouterLink v-if="existing" :to="`/claims/${existing}`">View application</RouterLink></p>
        <template v-if="editable">
          <p v-if="prior?.reviewComment" class="notice">Reviewer feedback · {{prior.reviewComment}}</p>
          <form v-if="creating" class="compact-form" @submit.prevent="saveDraft">
            <label class="field">Full name <input v-model="form.name" required maxlength="150"></label>
            <label class="field">Title <input v-model="form.title" maxlength="120"></label>
            <label class="field">Institutional email <input v-model="form.email" type="email" required maxlength="254"></label>
            <label class="field">Institutions <select v-model="form.institutionIds" multiple size="3">
              <option v-for="item in institutions" :key="item.institutionId" :value="item.institutionId">{{referenceName(item)}}</option></select></label>
            <label class="field">Research fields <select v-model="form.fieldIds" multiple size="4">
              <option v-for="item in fields" :key="item.value" :value="item.value">{{item.label}}</option></select></label>
            <button type="submit" :disabled="busy">{{draft?'Save draft changes':'Save private draft'}}</button>
            <p v-if="draft&&!draftClean" class="notice">Save the changes to your private draft before continuing.</p>
          </form>
          <template v-if="owner&&draftClean">
            <section class="compact-form section-gap"><h2>Institutional email</h2>
              <p v-if="demo" class="small muted">Use a fictional @example.test address. For Hu Ning, enter hu@example.test.</p>
              <form class="row" @submit.prevent="sendEmail">
                <label class="field">Email address <input v-model="email" type="email" required :readonly="creating" @input="emailProof='';challenge=''" ></label>
                <button :disabled="busy">Send code</button>
              </form>
              <form v-if="challenge" class="row" @submit.prevent="verifyEmail">
                <button v-if="demo" type="button" :disabled="busy" @click="fillDemoCode">Fill demo code</button>
                <label class="field">Verification code <input v-model="code" required maxlength="10" inputmode="numeric" autocomplete="one-time-code"></label>
                <button :disabled="busy">Verify code</button>
              </form>
              <p v-if="emailProof" class="notice" role="status">Institutional email verified.</p>
            </section>
            <section class="section-gap"><h2>Identity evidence</h2>
              <button type="button" :disabled="busy||uploading||!!orcidProof" @click="authorizeOrcid">{{orcidProof?'ORCID verified':'Verify ORCID'}}</button>
              <p class="small muted">You can verify an ORCID iD or provide an institutional document.</p>
              <EvidenceFiles v-model="materials" :scholar-id="owner" editable institution @uploading="uploading=$event" />
            </section>
            <section v-if="!creating" class="section-gap"><h2>Representative works</h2>
              <p>{{works.length}} of 3 selected. Choose at least one record.</p>
              <form class="row" @submit.prevent="workPage=1;workQuery=findWorks.trim()">
                <label>Find a published work <input v-model="findWorks" type="search" maxlength="200"></label><button>Find records</button></form>
              <p v-if="workLoading" role="status">Loading works…</p><p v-else-if="workError" class="errorbox" role="alert">{{workError}}</p>
              <p v-else-if="!choices.length" class="empty">No works matched.</p>
              <div class="checks"><label v-for="item in choices" :key="item.achievementId">
                <input v-model="works" type="checkbox" :value="item.achievementId" :disabled="works.length>=3&&!works.includes(item.achievementId)">{{item.title}}</label></div>
              <div class="row"><button v-if="workPage>1" type="button" @click="workPage--">Previous works</button>
                <button v-if="workPage*12<workTotal" type="button" @click="workPage++">More works</button></div>
              <ul v-if="works.length" class="rowlist pad-top"><li v-for="id in works" :key="id" class="row">
                <RouterLink :to="`/record/${id}`">{{choices.find(item=>item.achievementId===id)?.title??id}}</RouterLink>
                <button type="button" @click="works=works.filter(item=>item!==id)">Remove</button>
              </li></ul>
            </section>
            <form class="compact-form section-gap" @submit.prevent="submit">
              <label class="field">Supporting statement <textarea v-model="statement" maxlength="2000" rows="3"></textarea></label>
              <label class="row"><input v-model="consent" type="checkbox" required> I consent to the use of this evidence for review.</label>
              <button class="primary pad-top" :disabled="busy||uploading">{{prior?'Resubmit for review':'Submit for review'}}</button>
            </form>
          </template>
        </template>
      </section>
      <aside><section class="card"><h2>Review process</h2><p>Evidence is private. Administrative review is required before your profile can be managed from this account.</p>
        <RouterLink to="/claims">View my applications</RouterLink></section></aside>
    </div>
  </div>
</template>
