<script setup lang="ts">
import {computed,onMounted,onUnmounted,ref} from 'vue'
import {api} from './api'
import {label} from './catalog'
import {message,useMutation} from './workflow'
import AdminNav from './AdminNav.vue'

interface Run {id?:string;status:string;catalogChecked?:number;indexChecked?:number;queuedRepairs?:number;completedRepairs?:number;
  failedRepairs?:number;startedAt?:string;finishedAt?:string;message?:string}
const job=ref<Run|null>(null),loadError=ref('')
const active=computed(()=>['CATALOG','INDEX','VERIFYING'].includes(job.value?.status??''))
const {busy,error,run,write}=useMutation()
let timer:ReturnType<typeof setTimeout>|undefined
let alive=true
async function load(){
  clearTimeout(timer)
  try{
    const result=await api<Run>('/admin/index-reconciliation')
    if(!alive)return
    job.value=result;loadError.value=''
    if(active.value)timer=setTimeout(load,1500)
  }catch(e){if(alive)loadError.value=message(e)}
}
onMounted(load)
onUnmounted(()=>{alive=false;clearTimeout(timer)})
function start(){return run(async()=>{job.value=await write('/admin/index-reconciliation',{});await load()})}
</script>

<template>
  <div class="admin"><AdminNav /><section class="adminmain">
    <h1>Index reconciliation</h1>
    <p>Compare the authoritative catalog with the search index and queue repairs for missing, older or orphaned entries.</p>
    <div class="row"><button class="primary" :disabled="busy||active" @click="start">Run reconciliation</button><button @click="load">Refresh</button></div>
    <p v-if="loadError||error" class="errorbox" role="alert">{{loadError||error}}</p>
    <section v-if="job" class="section-gap"><h2>Status</h2><p role="status">{{label(job.status)}}</p>
      <p v-if="job.message" class="notice">{{job.message}}</p>
      <dl v-if="job.id" class="kv"><dt>Run ID</dt><dd>{{job.id}}</dd><dt>Started</dt><dd>{{job.startedAt}}</dd>
        <dt>Finished</dt><dd>{{job.finishedAt??'—'}}</dd><dt>Catalog scanned</dt><dd>{{job.catalogChecked??0}}</dd>
        <dt>Index scanned</dt><dd>{{job.indexChecked??0}}</dd><dt>Repairs queued</dt><dd>{{job.queuedRepairs??0}}</dd>
        <dt>Repairs verified</dt><dd>{{job.completedRepairs??0}}</dd><dt>Repairs failed</dt><dd>{{job.failedRepairs??0}}</dd></dl>
    </section>
  </section></div>
</template>
