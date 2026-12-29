import { createApp } from 'vue'
import { createRouter, createWebHashHistory } from 'vue-router'
import App from './App.vue'
import Search from './Search.vue'
import Profiles from './Profiles.vue'
import SignIn from './SignIn.vue'
import Jobs from './Jobs.vue'
import Record from './Record.vue'
import Statistics from './Statistics.vue'
import ClaimForm from './ClaimForm.vue'
import Claims from './Claims.vue'
import OrcidCallback from './OrcidCallback.vue'
import Workspace from './Workspace.vue'
import ChangeForm from './ChangeForm.vue'
import RecordChanges from './RecordChanges.vue'
import Notifications from './Notifications.vue'
import AdminData from './AdminData.vue'
import AccessRequired from './AccessRequired.vue'
import Reconciliation from './Reconciliation.vue'
import {current,initializeAccount} from './api'

const router=createRouter({history:createWebHashHistory(),routes:[
  {path:'/',redirect:'/search'},
  {path:'/search',component:Search},
  {path:'/discover',redirect:'/discover/time'},
  {path:'/discover/:tool(time|intersections|gaps|galaxy)',component:()=>import('./discover/Discover.vue')},
  {path:'/record/:id',name:'record',component:Record},
  {path:'/stats',component:Statistics},
  {path:'/scholar',component:Profiles},
  {path:'/scholar/:id',component:Profiles},
  {path:'/profile-claim',component:Profiles},
  {path:'/login',component:SignIn},
  {path:'/register',component:SignIn},
  {path:'/claim/:scholarId',component:ClaimForm,meta:{role:'SCHOLAR'}},
  {path:'/profile-claim/new',component:ClaimForm,meta:{role:'SCHOLAR'}},
  {path:'/claims/:id?',component:Claims,meta:{role:'SCHOLAR'}},
  {path:'/orcid-callback',component:OrcidCallback},
  {path:'/workspace/:scholarId?',component:Workspace,meta:{role:'SCHOLAR'}},
  {path:'/change/new',component:ChangeForm,meta:{role:'SCHOLAR'}},
  {path:'/changes/:id/edit',component:ChangeForm,meta:{role:'SCHOLAR'}},
  {path:'/changes/:id?',component:RecordChanges,meta:{role:'SCHOLAR'}},
  {path:'/notifications',component:Notifications,meta:{signedIn:true}},
  {path:'/admin/tasks/:id?',component:Jobs,meta:{role:'ADMIN'}},
  {path:'/admin/claims/:id?',component:Claims,meta:{role:'ADMIN'}},
  {path:'/admin/changes/:id?',component:RecordChanges,meta:{role:'ADMIN'}},
  {path:'/admin/governance',component:AdminData,meta:{role:'ADMIN'}},
  {path:'/admin/index-reconciliation',component:Reconciliation,meta:{role:'ADMIN'}},
  {path:'/admin/network',component:Statistics,meta:{role:'ADMIN'}},
  {path:'/admin/audit',component:AdminData,meta:{role:'ADMIN'}},
  {path:'/access',component:AccessRequired},
  {path:'/:pathMatch(.*)*',redirect:'/search'}
],scrollBehavior:(_to,_from,saved)=>saved??{top:0}})
router.beforeEach(async to=>{
  if(import.meta.env.VITE_READ_ONLY==='1'&&import.meta.env.VITE_FULL_INDEX==='1'&&to.path.startsWith('/scholar'))return '/search'
  if(import.meta.env.VITE_FULL_INDEX==='1'&&to.path.startsWith('/discover/'))return
  if(import.meta.env.VITE_READ_ONLY==='1'&&!/^\/(search|stats|record|scholar)(\/|$)/.test(to.path))return '/search'
  if(!to.meta.role&&!to.meta.signedIn)return
  await initializeAccount()
  if(!current.value)return {path:'/login',query:{next:to.fullPath}}
  if(typeof to.meta.role==='string'&&!current.value.roles.includes(to.meta.role))return '/access'
})
createApp(App).use(router).mount('#app')
