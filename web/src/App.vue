<script setup lang="ts">
import { computed, onMounted, ref, onUnmounted } from 'vue'
import { RouterLink, RouterView, useRouter } from 'vue-router'
import { current, initializeAccount, logout } from './api'
const router=useRouter()
const admin=computed(()=>current.value?.roles.includes('ADMIN')??false)
const full=import.meta.env.VITE_FULL_INDEX==='1'
const demo=import.meta.env.VITE_WORKFLOW_DEMO==='1'
const preview=import.meta.env.VITE_READ_ONLY==='1'
const feed=ref<{records:number,authors:number,import?:{total?:number,time?:string}}>()
let timer:number|undefined
async function refresh(){
  try{const r=await fetch('/healthz',{cache:'no-store'});if(r.ok)feed.value=await r.json()}catch{/* keep the last timestamped count */}
}
onMounted(()=>{if(preview||demo){refresh();timer=window.setInterval(refresh,60000)}if(!preview)initializeAccount()})
onUnmounted(()=>window.clearInterval(timer))
async function signOut(){try{await logout()}finally{await router.push('/search')}}
function skip(){document.getElementById('app-main')?.focus()}
</script>
<template>
  <a class="skip-link" href="#app-main" @click.prevent="skip">Skip to content</a>
  <div v-if="preview||demo" class="demo" style="flex-wrap:wrap;height:auto;min-height:32px;gap:8px">
    <span>{{demo?'Course demo':full?'Read-only archive':'Read-only preview'}} · Search and statistics cover {{feed?.records?.toLocaleString('en-US')??'…'}} public records</span>
    <span v-if="feed?.import?.total">{{full?'Snapshot':'Imported '+feed.import.total.toLocaleString('en-US')+' ·'}} {{feed.import.time}} CST</span>
  </div>
  <div v-else class="demo"><span>Scholar Archive · Plan C</span><span>Vue portal · Java services</span></div>
  <header class="top">
    <RouterLink class="brand" to="/search">scholar<span>archive</span><small>OPEN RESEARCH<br>INDEX</small></RouterLink>
    <nav class="navlinks" aria-label="Main navigation">
      <RouterLink to="/search">Search</RouterLink><RouterLink v-if="!preview||feed?.authors" to="/scholar">{{preview?'Authors':'Researcher Profiles'}}</RouterLink>
      <RouterLink v-if="!preview" to="/profile-claim">Profile Claim</RouterLink><RouterLink to="/stats">Research Statistics</RouterLink>
      <RouterLink v-if="admin" to="/admin/tasks">Harvesting Jobs</RouterLink>
      <RouterLink v-if="admin" to="/admin/claims">Administration</RouterLink>
      <template v-else-if="current"><RouterLink to="/claims">My Claims</RouterLink><RouterLink to="/workspace">My Workspace</RouterLink></template>
    </nav>
    <div class="spacer"></div>
    <div v-if="!preview" class="navlinks account-links">
      <template v-if="current">
        <RouterLink to="/notifications">Notifications</RouterLink><span class="who small muted">{{current.username}}</span>
        <button type="button" @click="signOut">Sign out</button>
      </template>
      <template v-else>
        <RouterLink to="/login">Sign in</RouterLink><RouterLink to="/register">Create account</RouterLink>
      </template>
    </div>
  </header>
  <main id="app-main" tabindex="-1"><RouterView /></main>
  <footer class="footer">Academic Achievement Sharing Platform <a v-if="!preview" href="/openapi.json" target="_blank" rel="noopener">API reference</a></footer>
</template>
