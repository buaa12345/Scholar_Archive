<script setup lang="ts">
import {computed,ref} from 'vue'
import {useRoute,useRouter,RouterLink} from 'vue-router'
import {api,current,login,qs} from './api'
const demo=import.meta.env.VITE_WORKFLOW_DEMO==='1'
const route=useRoute(),router=useRouter()
const isSignup=computed(()=>route.path==='/register')
const username=ref(''),password=ref(''),confirmation=ref(''),email=ref(''),realName=ref('')
const notice=ref(''),error=ref(''),busy=ref(false)
function next(){
  const v=String(route.query.next??'')
  return v.startsWith('/')&&!v.startsWith('//')&&!/[\\#\u0000-\u001f]/.test(v)&&!/^\/(?:login|register)(?:[/?]|$)/.test(v)?v:'/profile-claim'
}
async function submit(){
  error.value='';busy.value=true
  try{
    if(isSignup.value){
      if(password.value!==confirmation.value)throw Error('The passwords do not match.')
      await api('/auth/register',{method:'POST',public:true,body:{username:username.value.trim(),password:password.value,realName:realName.value.trim(),
        ...(email.value.trim()?{email:email.value.trim()}:{})}})
      password.value='';confirmation.value='';notice.value='Account created. Sign in to continue.'
      await router.push('/login'+qs({next:next()}))
    }else{
      await login(username.value.trim(),password.value)
      const target=route.query.next?next():current.value?.roles.includes('ADMIN')?(demo?'/admin/claims':'/admin/tasks'):'/profile-claim'
      await router.push(target)
    }
  }catch(e){error.value=e instanceof Error?e.message:'The request failed.'}
  finally{busy.value=false}
}
</script>
<template>
  <div class="wrap">
    <div class="crumb"><RouterLink to="/search">Scholar Archive</RouterLink> / Account</div>
    <h1>{{isSignup?'Create a researcher account':'Sign in to Scholar Archive'}}</h1>
    <p v-if="demo" class="small muted">Use a fictional name and a password created for this course demo.</p>
    <div class="rightgrid section-gap">
      <form class="compact-form" @submit.prevent="submit">
        <p v-if="notice" class="notice" role="status">{{notice}}</p><p v-if="error" class="errorbox" role="alert">{{error}}</p>
        <div class="field" v-if="isSignup"><label for="realName">Full name *</label><input id="realName" v-model="realName" required maxlength="80" autocomplete="name"></div>
        <div class="field"><label for="vue-user">{{isSignup?'Username *':'Username or email'}}</label><input id="vue-user" v-model="username" required maxlength="128" autocomplete="username"></div>
        <div class="field" v-if="isSignup"><label for="vue-email">Account email (optional)</label><input id="vue-email" v-model="email" type="email" autocomplete="email"></div>
        <div class="field"><label for="vue-password">Password *</label>
          <input id="vue-password" v-model="password" type="password" required :minlength="isSignup?10:8" maxlength="128" :autocomplete="isSignup?'new-password':'current-password'"></div>
        <div class="field" v-if="isSignup"><label for="vue-confirm">Confirm password *</label>
          <input id="vue-confirm" v-model="confirmation" type="password" required minlength="10" autocomplete="new-password"></div>
        <button class="primary" :disabled="busy">{{isSignup?'Create account':'Sign in'}}</button>
        <p class="pad-top"><RouterLink :to="(isSignup?'/login':'/register')+qs({next:next()})">
          {{isSignup?'Already have an account? Sign in':'Create a researcher account'}}</RouterLink></p>
      </form>
      <aside><section class="card"><h2>Profile access</h2><p>Registration does not assign a portal or an administrator role. Evidence and approval are still required.</p></section></aside>
    </div>
  </div>
</template>
