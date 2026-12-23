<script setup lang="ts">
import {useRoute} from 'vue-router'
defineProps<{page:number;pageSize:number;total:number}>()
const route=useRoute()
const to=(page:number)=>({path:route.path,query:{...route.query,page}})
</script>

<template>
  <nav class="pager" aria-label="Pagination">
    <span>Page {{page}} of {{Math.max(1,Math.ceil(total/pageSize))}}</span>
    <div class="row"><RouterLink v-if="page>1" class="pager-link" :to="to(page-1)">Previous</RouterLink>
      <RouterLink v-if="page*pageSize<total" class="pager-link" :to="to(page+1)">Next</RouterLink></div>
  </nav>
</template>
