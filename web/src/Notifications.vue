<script setup lang="ts">
import {ref,watch} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {api,qs} from './api'
import type {Page} from './api'
import {message,useMutation} from './workflow'
import PageLinks from './PageLinks.vue'

interface Notification {notificationId:string;title:string;type:string;createdAt:string;read:boolean;claimId?:string;changeApplicationId?:string}
const route=useRoute(),router=useRouter()
const list=ref<Page<Notification>|null>(null),read=ref(''),loading=ref(false),loadError=ref(''),revision=ref(0)
const {busy,error,run}=useMutation()
watch(()=>[route.fullPath,revision.value],async(_url,_old,onCleanup)=>{
  const ctl=new AbortController();onCleanup(()=>ctl.abort())
  loading.value=true;loadError.value='';read.value=String(route.query.read??'')
  try{
    const page=await api<Page<Notification>>('/notifications'+qs({read:read.value,page:route.query.page??1}),{signal:ctl.signal})
    if(!ctl.signal.aborted)list.value=page
  }catch(e){if(!ctl.signal.aborted)loadError.value=message(e)}
  finally{if(!ctl.signal.aborted)loading.value=false}
},{immediate:true})
function mark(item:Notification){return run(async()=>{
  await api('/notifications/'+encodeURIComponent(item.notificationId)+'/read',{method:'PUT'})
  if(read.value)revision.value++
  else item.read=true
})}
</script>

<template>
  <div class="wrap"><div class="crumb"><RouterLink to="/search">Scholar Archive</RouterLink> / Account</div><h1>Notifications</h1>
    <label class="row pad-top">Show <select v-model="read" @change="router.push('/notifications'+qs({read}))">
      <option value="">All messages</option><option value="false">Unread</option><option value="true">Read</option></select></label>
    <p v-if="loading" class="load" role="status">Loading notifications…</p>
    <p v-if="loadError||error" class="errorbox" role="alert">{{loadError||error}}</p>
    <section v-if="list" class="results pad-top">
      <p v-if="!list.list.length" class="empty">No notifications match this view.</p>
      <article v-for="item in list.list" :key="item.notificationId" class="result">
        <div class="between"><h3>{{item.title}}</h3><span class="tag" :class="item.read?'gray':'orange'">{{item.read?'Read':'Unread'}}</span></div>
        <p class="small muted">{{item.createdAt}}</p><div class="row">
          <RouterLink v-if="item.claimId" :to="`/claims/${item.claimId}`">View application</RouterLink>
          <RouterLink v-if="item.changeApplicationId" :to="`/changes/${item.changeApplicationId}`">View record request</RouterLink>
          <button v-if="!item.read" :disabled="busy" @click="mark(item)">Mark as read</button>
        </div>
      </article><PageLinks v-bind="list" />
    </section>
  </div>
</template>
