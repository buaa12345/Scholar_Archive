<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter,RouterLink} from 'vue-router'
import {api,current,qs,reference,referenceNames} from './api'
import type {Page,Researcher,RecordItem} from './api'
const route=useRoute(),router=useRouter()
const query=ref(''),rows=ref<Page<Researcher>|null>(null),profile=ref<Researcher|null>(null),works=ref<RecordItem[]>([])
const busy=ref(false),error=ref('')
const forClaim=computed(()=>route.path==='/profile-claim')
function directory(page=1){return route.path+qs({q:query.value.trim(),page})}
watch(()=>route.fullPath,async(_url,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  busy.value=true;error.value='';rows.value=null;profile.value=null;works.value=[]
  try{
    if(route.params.id){
      const id=encodeURIComponent(String(route.params.id))
      const [s,w]=await Promise.all([api<Researcher>('/scholars/'+id,{signal:ctl.signal}),api<Page<RecordItem>>('/scholars/'+id+'/achievements',{signal:ctl.signal})])
      if(!ctl.signal.aborted){profile.value=s;works.value=w.list}
    }else{
      query.value=String(route.query.q??'')
      const result=await api<Page<Researcher>>('/scholars'+qs({q:query.value,page:route.query.page??1,pageSize:15}),{signal:ctl.signal})
      if(!ctl.signal.aborted)rows.value=result
    }
  }catch(e){if(!ctl.signal.aborted)error.value=e instanceof Error?e.message:'Unable to load profiles.'}
  finally{if(!ctl.signal.aborted)busy.value=false}
},{immediate:true})
const accountClaim=computed(()=>!current.value||current.value.roles.includes('SCHOLAR'))
function claimHref(id:string){return reference('/claim/'+encodeURIComponent(id))}
</script>
<template>
<div class="wrap">
  <div class="crumb"><RouterLink to="/search">Scholar Archive</RouterLink> / Public portal</div>
  <h1>{{profile?.name??(forClaim?'Profile Claim':'Researcher Profiles')}}</h1>
  <p v-if="busy" class="load" role="status">Loading…</p>
  <p v-if="error" class="errorbox" role="alert">{{error}}</p>
  <template v-if="!route.params.id">
    <section v-if="forClaim" class="claim-intro">
      <div class="steps"><span>01 Select a profile</span><span>02 Verify identity</span><span>03 Submit for review</span></div>
      <p>Find an existing profile and choose <strong>Claim this profile</strong>. If you are not listed, you can request a new profile.</p>
      <div class="row"><a v-if="accountClaim" class="action-link" :href="reference('/profile-claim/new')">Create a new profile</a>
        <span class="small muted">Drafts remain private until an administrator approves them.</span></div>
    </section>
    <form class="search scholar-search" @submit.prevent="router.push(directory())">
      <input type="search" v-model="query" aria-label="Researcher search keywords" maxlength="200" placeholder="Search by name, institution, field, or ORCID">
      <button>Search researchers</button>
    </form>
    <section class="results scholar-directory" v-if="rows">
      <div class="between"><strong aria-live="polite">{{rows.total}} matching researchers</strong><RouterLink :to="route.path">Clear search</RouterLink></div>
      <p v-if="!rows.list.length" class="empty">No matching researchers.</p>
      <article class="result scholar-entry" v-for="p in rows.list" :key="p.scholarId">
        <div class="between"><h3><RouterLink :to="'/scholar/'+encodeURIComponent(p.scholarId)">{{p.name}}</RouterLink></h3><span class="tag">{{p.bindingStatus==='CLAIMED'?'Claimed':'Available to review'}}</span></div>
        <p>{{p.title??''}} · {{referenceNames(p.institutions)}}</p><p class="small muted">{{referenceNames(p.fields)}} · {{p.orcid??'No public ORCID'}}</p>
        <a v-if="forClaim&&accountClaim&&p.bindingStatus!=='CLAIMED'" class="action-link" :href="claimHref(p.scholarId)">Claim this profile</a>
      </article>
      <div class="pager"><span>Page {{rows.page}}</span><div class="row">
        <RouterLink v-if="rows.page>1" class="pager-link" :to="directory(rows.page-1)">Previous</RouterLink>
        <RouterLink v-if="rows.page*rows.pageSize<rows.total" class="pager-link" :to="directory(rows.page+1)">Next</RouterLink>
      </div></div>
    </section>
  </template>
  <template v-if="profile">
    <section class="profile"><div class="between">
      <div><p>{{profile.title??'Researcher'}}</p><p>{{referenceNames(profile.institutions)}}</p></div>
      <div class="row">
        <a v-if="profile.viewerContext?.canManage" :href="reference('/change/new?scholarId='+encodeURIComponent(profile.scholarId))">Add a research record</a>
        <a v-else-if="profile.viewerContext?.activeClaimId" :href="reference('/claims/'+encodeURIComponent(profile.viewerContext.activeClaimId))">View my claim</a>
        <a v-else-if="accountClaim&&profile.portal?.bindingStatus!=='CLAIMED'" class="action-link" :href="claimHref(profile.scholarId)">Claim this profile</a>
        <span v-else-if="profile.portal?.bindingStatus==='CLAIMED'" class="tag green">Claimed</span>
      </div>
    </div></section>
    <div class="rightgrid section-gap">
      <section class="results"><h2>Research records</h2><p v-if="!works.length" class="empty">No published records.</p>
        <article class="result" v-for="r in works" :key="r.achievementId"><h3><RouterLink :to="'/record/'+encodeURIComponent(r.achievementId)">{{r.title}}</RouterLink></h3><p>{{r.type}} · {{r.year??'—'}}</p></article>
      </section>
      <aside><section class="card"><h2>Researcher details</h2><dl class="kv"><dt>ORCID</dt><dd>{{profile.orcid??'No public ORCID'}}</dd>
        <dt>Institution</dt><dd>{{referenceNames(profile.institutions)}}</dd><dt>Research fields</dt><dd>{{referenceNames(profile.fields)}}</dd></dl></section></aside>
    </div>
  </template>
</div>
</template>
