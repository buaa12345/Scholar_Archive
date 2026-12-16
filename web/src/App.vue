<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { RouterLink, RouterView, useRouter } from 'vue-router'
import { current, loadAccount, logout, reference } from './api'
const router=useRouter()
const admin=computed(()=>current.value?.roles.includes('ADMIN')??false)
onMounted(loadAccount)
async function signOut(){try{await logout()}finally{await router.push('/search')}}
function skip(){document.getElementById('app-main')?.focus()}
</script>
<template>
  <a class="skip-link" href="#app-main" @click.prevent="skip">Skip to content</a>
  <div class="demo"><span>Scholar Archive · Plan C</span><span>Vue portal · Java services</span></div>
  <header class="top">
    <RouterLink class="brand" to="/search">scholar<span>archive</span><small>OPEN RESEARCH<br>INDEX</small></RouterLink>
    <nav class="navlinks" aria-label="Main navigation">
      <RouterLink to="/search">Search</RouterLink><RouterLink to="/scholar">Researcher Profiles</RouterLink>
      <RouterLink to="/profile-claim">Profile Claim</RouterLink><RouterLink to="/stats">Research Statistics</RouterLink>
      <RouterLink v-if="admin" to="/admin/tasks">Harvesting Jobs</RouterLink>
      <a v-if="admin" :href="reference('/admin/claims')">Administration</a>
      <a v-else-if="current" :href="reference('/claims')">My Claims</a>
    </nav>
    <div class="spacer"></div>
    <div class="navlinks account-links">
      <template v-if="current">
        <a :href="reference('/notifications')">Notifications</a><span class="who small muted">{{current.username}}</span>
        <button type="button" @click="signOut">Sign out</button>
      </template>
      <template v-else>
        <RouterLink to="/login">Sign in</RouterLink><RouterLink to="/register">Create account</RouterLink>
      </template>
    </div>
  </header>
  <main id="app-main" tabindex="-1"><RouterView /></main>
  <footer class="footer">Academic Achievement Sharing Platform · <a href="/openapi.json" target="_blank" rel="noopener">API reference</a></footer>
</template>
