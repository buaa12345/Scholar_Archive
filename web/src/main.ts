import { createApp } from 'vue'
import { createRouter, createWebHashHistory } from 'vue-router'
import App from './App.vue'
import Search from './Search.vue'
import Profiles from './Profiles.vue'
import SignIn from './SignIn.vue'
import Jobs from './Jobs.vue'

const router=createRouter({history:createWebHashHistory(),routes:[
  {path:'/',redirect:'/search'},
  {path:'/search',component:Search},
  {path:'/record/:id',component:Search},
  {path:'/stats',component:Search},
  {path:'/scholar',component:Profiles},
  {path:'/scholar/:id',component:Profiles},
  {path:'/profile-claim',component:Profiles},
  {path:'/login',component:SignIn},
  {path:'/register',component:SignIn},
  {path:'/admin/tasks',component:Jobs},
  {path:'/admin/tasks/:id',component:Jobs},
  {path:'/:pathMatch(.*)*',redirect:'/search'}
]})
createApp(App).use(router).mount('#app')
