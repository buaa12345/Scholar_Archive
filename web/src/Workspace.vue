<script setup lang="ts">
import {ref,watch} from 'vue'
import {useRoute} from 'vue-router'
import {api,qs} from './api'
import type {Page,RecordItem} from './api'
import {typeLabel} from './catalog'
import {message,useMutation} from './workflow'
import PageLinks from './PageLinks.vue'

const route=useRoute()
const owned=ref<{scholarId:string;name:string}[]>([])
const scholar=ref<{scholarId:string;name:string}|null>(null),records=ref<Page<RecordItem>|null>(null)
const biography=ref(''),savedBiography=ref(''),version=ref(0),loadError=ref(''),notice=ref(''),revision=ref(0),loading=ref(false)
const {busy,error,run}=useMutation()
watch(()=>[route.fullPath,revision.value],async(_url,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  loading.value=true;loadError.value=''
  const id=String(route.params.scholarId??'')
  if(scholar.value?.scholarId!==id){scholar.value=null;records.value=null;biography.value='';savedBiography.value='';notice.value=''}
  try{
    if(!id){
      const data=await api<{list:typeof owned.value}>('/profile-workspace',{signal:ctl.signal})
      if(!ctl.signal.aborted)owned.value=data.list
    }else{
      const base='/profile-workspace/'+encodeURIComponent(id),options={signal:ctl.signal}
      const [who,presentation,page]=await Promise.all([api<{scholarId:string;name:string}>('/scholars/'+encodeURIComponent(id),options),
        api<{biography:string;version:number}>(base,options),api<Page<RecordItem>>(base+'/achievements'+qs({page:route.query.page??1}),options)])
      if(!ctl.signal.aborted){scholar.value=who;records.value=page;biography.value=presentation.biography;savedBiography.value=presentation.biography;version.value=presentation.version}
    }
  }catch(e){if(!ctl.signal.aborted){loadError.value=message(e);records.value=null}}
  finally{if(!ctl.signal.aborted)loading.value=false}
},{immediate:true})

function saveBio(){return run(async()=>{
  if(!scholar.value)return
  const id=scholar.value.scholarId
  const result=await api<{biography:string;version:number}>('/profile-workspace/'+encodeURIComponent(id),
    {method:'PUT',body:{biography:biography.value,expectedVersion:version.value}})
  if(scholar.value?.scholarId===id){biography.value=result.biography;savedBiography.value=result.biography;version.value=result.version;notice.value='Biography saved.'}
})}
function toggle(record:RecordItem){return run(async()=>{
  if(!scholar.value)return
  const id=scholar.value.scholarId
  const result=await api<{hiddenOnProfile:boolean;version:number}>(`/profile-workspace/${id}/achievements/${encodeURIComponent(record.achievementId)}`,{
    method:'PUT',body:{hiddenOnProfile:!record.hiddenOnProfile,expectedVersion:version.value},
  })
  if(scholar.value?.scholarId===id){record.hiddenOnProfile=result.hiddenOnProfile;version.value=result.version;notice.value=result.hiddenOnProfile?'Record hidden on this profile.':'Record visible on this profile.'}
})}
</script>

<template>
  <div class="wrap">
    <div class="crumb"><RouterLink to="/workspace">My workspace</RouterLink><span v-if="scholar"> / {{scholar.name}}</span></div>
    <h1>{{scholar?`Manage ${scholar.name}`:'My workspace'}}</h1>
    <div class="row"><RouterLink to="/changes">My record requests</RouterLink><RouterLink to="/claims">My profile claims</RouterLink></div>
    <p v-if="loading" class="load" role="status">Loading workspace…</p>
    <p v-if="loadError||error" class="errorbox" role="alert">{{loadError||error}} <button type="button" @click="revision++">Reload workspace</button></p>
    <p v-if="notice" class="notice" role="status">{{notice}}</p>
    <section v-if="!route.params.scholarId&&!loading&&!loadError" class="results pad-top">
      <p v-if="!owned.length" class="empty">You do not manage a profile yet. <RouterLink to="/profile-claim">Start a profile claim</RouterLink></p>
      <article v-for="profile in owned" :key="profile.scholarId" class="result"><h3><RouterLink :to="`/workspace/${profile.scholarId}`">{{profile.name}}</RouterLink></h3></article>
    </section>
    <template v-if="scholar&&records">
      <div class="row pad-top"><RouterLink :to="`/scholar/${scholar.scholarId}`">View public profile</RouterLink>
        <RouterLink class="action-link" :to="{path:'/change/new',query:{scholarId:scholar.scholarId}}">Add a research record</RouterLink>
        <RouterLink :to="{path:'/changes',query:{scholarId:scholar.scholarId}}">View history for this profile</RouterLink></div>
      <form class="compact-form section-gap" @submit.prevent="saveBio">
        <label class="field">Public biography <textarea v-model="biography" maxlength="2000" rows="4"></textarea></label>
        <button class="primary" :disabled="busy||biography===savedBiography">Save biography</button>
      </form>
      <section class="section-gap"><h2>Research record display</h2>
        <p class="small muted">Hidden records continue to appear in public search and statistics.</p>
        <p v-if="!records.list.length" class="empty">This profile has no research records.</p>
        <div v-else class="table-scroll"><table><thead><tr><th>Record</th><th>Type</th><th>On this profile</th><th>Actions</th></tr></thead><tbody>
          <tr v-for="item in records.list" :key="item.achievementId">
            <td><RouterLink :to="`/record/${item.achievementId}`">{{item.title}}</RouterLink></td><td>{{typeLabel(item.type)}}</td>
            <td>{{item.hiddenOnProfile?'Hidden':'Visible'}}</td><td><div class="row">
              <button :disabled="busy" @click="toggle(item)">{{item.hiddenOnProfile?'Show on profile':'Hide on profile'}}</button>
              <RouterLink :to="{path:'/change/new',query:{scholarId:scholar.scholarId,achievementId:item.achievementId}}">Suggest correction</RouterLink>
            </div></td>
          </tr>
        </tbody></table></div><PageLinks v-bind="records" />
      </section>
    </template>
  </div>
</template>
