<script setup lang="ts">
import {computed,ref,watch} from 'vue'
import {useRoute,useRouter,RouterLink} from 'vue-router'
import {api,current,qs,referenceNames} from './api'
import type {Page,Researcher,RecordItem} from './api'
import {recordTypes,typeLabel} from './catalog'
const demo=import.meta.env.VITE_WORKFLOW_DEMO==='1'
const route=useRoute(),router=useRouter()
const query=ref(''),rows=ref<Page<Researcher>|null>(null),profile=ref<Researcher|null>(null),works=ref<Record<string,Page<RecordItem>>>({})
const busy=ref(false),error=ref('')
const forClaim=computed(()=>route.path==='/profile-claim')
function directory(page=1){return route.path+qs({q:query.value.trim(),page})}
const activeType=computed(()=>Object.hasOwn(recordTypes,String(route.query.type))?String(route.query.type):'')
const shownTypes=computed(()=>activeType.value?[activeType.value]:Object.keys(recordTypes))
const profilePage=(type:string,page=1)=>route.path+(type?qs({type,page}):'')
watch(()=>[route.fullPath,current.value?.accountId],async(_url,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  busy.value=true;error.value='';rows.value=null;profile.value=null;works.value={}
  try{
    if(route.params.id){
      const id=encodeURIComponent(String(route.params.id))
      const [s,w]=await Promise.all([api<Researcher>('/scholars/'+id,{signal:ctl.signal}),Promise.all(shownTypes.value.map(async kind=>[kind,
        await api<Page<RecordItem>>('/scholars/'+id+'/achievements'+qs({types:kind,page:activeType.value?route.query.page??1:1,pageSize:activeType.value?20:5}),{signal:ctl.signal})
      ] as const))])
      if(!ctl.signal.aborted){profile.value=s;works.value=Object.fromEntries(w)}
    }else{
      query.value=String(route.query.q??'')
      const result=await api<Page<Researcher>>('/scholars'+qs({q:query.value,page:route.query.page??1,pageSize:15}),{signal:ctl.signal})
      if(!ctl.signal.aborted)rows.value=result
    }
  }catch(e){if(!ctl.signal.aborted)error.value=e instanceof Error?e.message:'Unable to load profiles.'}
  finally{if(!ctl.signal.aborted)busy.value=false}
},{immediate:true})
const preview=import.meta.env.VITE_READ_ONLY==='1'
const accountClaim=computed(()=>!preview&&(!current.value||current.value.roles.includes('SCHOLAR')))
function claimHref(id:string){return '/claim/'+encodeURIComponent(id)}
</script>
<template>
<div class="wrap">
  <div class="crumb"><RouterLink to="/search">Scholar Archive</RouterLink> / Public portal</div>
  <h1>{{profile?.name??(forClaim?'Profile Claim':'Researcher Profiles')}}</h1>
  <p v-if="demo" class="small muted">Researcher profiles and claims use fictional course accounts and records.</p>
  <p v-if="busy" class="load" role="status">Loading…</p>
  <p v-if="error" class="errorbox" role="alert">{{error}}</p>
  <template v-if="!route.params.id">
    <section v-if="forClaim" class="claim-intro">
      <div class="steps"><span>01 Select a profile</span><span>02 Verify identity</span><span>03 Submit for review</span></div>
      <p>Find an existing profile and choose <strong>Claim this profile</strong>. If you are not listed, you can request a new profile.</p>
      <div class="row"><RouterLink v-if="accountClaim" class="action-link" to="/profile-claim/new">Create a new profile</RouterLink>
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
        <div class="between"><h3><RouterLink :to="'/scholar/'+encodeURIComponent(p.scholarId)">{{p.name}}</RouterLink></h3><span v-if="!preview" class="tag">{{p.bindingStatus==='CLAIMED'?'Claimed':'Available to review'}}</span></div>
        <p>{{p.title??''}} · {{referenceNames(p.institutions)}}</p><p class="small muted">{{referenceNames(p.fields)}} · {{p.orcid??'No public ORCID'}}</p>
        <RouterLink v-if="forClaim&&accountClaim&&p.bindingStatus!=='CLAIMED'" class="action-link" :to="claimHref(p.scholarId)">Claim this profile</RouterLink>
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
        <template v-if="profile.viewerContext?.canManage"><RouterLink class="action-link" :to="`/workspace/${profile.scholarId}`">Manage my profile</RouterLink>
          <RouterLink :to="{path:'/change/new',query:{scholarId:profile.scholarId}}">Add a research record</RouterLink></template>
        <RouterLink v-else-if="profile.viewerContext?.activeClaimId" :to="`/claims/${profile.viewerContext.activeClaimId}`">View my claim</RouterLink>
        <RouterLink v-else-if="accountClaim&&profile.portal?.bindingStatus!=='CLAIMED'" class="action-link" :to="claimHref(profile.scholarId)">Claim this profile</RouterLink>
        <span v-else-if="profile.portal?.bindingStatus==='CLAIMED'" class="tag green">Claimed</span>
      </div>
    </div><p v-if="profile.biography" class="preline">{{profile.biography}}</p></section>
    <div class="rightgrid section-gap">
      <section class="results grouped-records"><h2>Research records</h2>
        <nav class="tabs" aria-label="Record types"><RouterLink :to="profilePage('')" :aria-current="!activeType?'page':undefined">All records</RouterLink>
          <RouterLink v-for="(title,kind) in recordTypes" :key="kind" :to="profilePage(kind)" :aria-current="activeType===kind?'page':undefined">{{title}} ({{profile.achievementCounts?.[kind]??0}})</RouterLink>
        </nav>
        <section v-for="kind in shownTypes" :key="kind" :aria-label="typeLabel(kind)">
          <h3>{{typeLabel(kind)}}</h3><p v-if="!works[kind]?.list.length" class="empty">No published records in this category.</p>
          <article class="result" v-for="r in works[kind]?.list" :key="r.achievementId"><h3><RouterLink :to="{name:'record',params:{id:r.achievementId},query:{from:route.fullPath}}">{{r.title}}</RouterLink></h3><p>{{r.year??'—'}}</p></article>
          <div v-if="works[kind]" class="pager">
            <RouterLink v-if="!activeType&&works[kind]!.total>5" :to="profilePage(kind)">View all {{typeLabel(kind).toLowerCase()}} records</RouterLink>
            <template v-if="activeType"><span>Page {{works[kind]!.page}}</span><div class="row">
              <RouterLink v-if="works[kind]!.page>1" :to="profilePage(kind,works[kind]!.page-1)">Previous</RouterLink>
              <RouterLink v-if="works[kind]!.page*works[kind]!.pageSize<works[kind]!.total" :to="profilePage(kind,works[kind]!.page+1)">Next</RouterLink>
            </div></template>
          </div>
        </section>
      </section>
      <aside><section class="card"><h2>Researcher details</h2>
        <RouterLink :to="{path:'/stats',query:{view:'network',scholarId:profile.scholarId}}">View collaboration network</RouterLink>
        <dl class="kv"><dt>ORCID</dt><dd>{{profile.orcid??'No public ORCID'}}</dd>
        <dt>Institution</dt><dd>{{referenceNames(profile.institutions)}}</dd><dt>Research fields</dt><dd>{{referenceNames(profile.fields)}}</dd></dl></section></aside>
    </div>
  </template>
</div>
</template>
