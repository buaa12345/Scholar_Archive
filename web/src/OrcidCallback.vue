<script setup lang="ts">
import {onMounted,ref} from 'vue'
import {useRoute,useRouter} from 'vue-router'
import {api} from './api'
import {claimProgress,claimProgressKey} from './claims'
import {message} from './workflow'

const route=useRoute(),router=useRouter(),error=ref('')
onMounted(async()=>{
  const pending=claimProgress()
  if(!pending||!/^\/(profile-claim\/new|claim\/[\w.:-]+)(?:\?|$)/.test(pending.returnTo)){
    error.value='The authorization session is unavailable. Open the claim form again.'
    return
  }
  try{
    if(typeof route.query.code!=='string'||typeof route.query.state!=='string')throw Error('ORCID authorization was not completed.')
    const result=await api<{orcidVerificationId:string}>('/claim-orcid-verifications',{method:'POST',body:{
      scholarId:pending.scholarId,authorizationId:pending.authorizationId,redirectUri:pending.redirectUri,
      authorizationCode:route.query.code,state:route.query.state,
    }})
    pending.orcidProof=result.orcidVerificationId
  }catch(e){pending.error=message(e)}
  sessionStorage.setItem(claimProgressKey,JSON.stringify(pending))
  await router.replace(pending.returnTo)
})
</script>

<template><div class="wrap"><h1>ORCID verification</h1>
  <p v-if="error" class="errorbox" role="alert">{{error}} <RouterLink to="/profile-claim">Find my profile</RouterLink></p>
  <p v-else role="status">Verifying ORCID authorization…</p>
</div></template>
