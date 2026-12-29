<script setup lang="ts">
import {referenceName,type Page} from './api'
import type {Rank} from './analytics'
import type {LocationQueryRaw} from 'vue-router'
import {typeLabel} from './catalog'

defineProps<{title:string;list:Page<Rank>;query:LocationQueryRaw;pageKey:string;routeQuery:LocationQueryRaw}>()
function bucket(row:Rank){return row.fieldId?{fieldBucket:row.fieldId}:{institutionIds:row.institutionId}}
</script>

<template>
  <section class="card analytics-ranking">
    <h2>{{title}}</h2>
    <p v-if="!list.list.length" class="empty">No records in this ranking.</p>
    <ul v-else class="rowlist">
      <li v-for="row in list.list" :key="row.fieldId??row.institutionId">
        <div class="between">
          <RouterLink :to="{path:'/search',query:{...query,...bucket(row)}}">{{row.rank}}. {{referenceName(row)}}</RouterLink>
          <strong>{{row.achievementCount.toLocaleString('en-US')}}</strong>
        </div>
        <details class="pad-top">
          <summary>Breakdown</summary>
          <ul class="analytics-breakdown">
            <li v-for="item in row.byType" :key="item.type">
              <RouterLink v-if="item.count" :to="{path:'/search',query:{...query,...bucket(row),types:item.type}}">{{typeLabel(item.type)}}</RouterLink>
              <span v-else>{{typeLabel(item.type)}}</span> {{item.count}}
            </li>
          </ul>
          <p class="small muted">{{row.paperCitationCount}} paper citations</p>
          <ul v-if="row.trend.length" class="analytics-breakdown">
            <li v-for="item in row.trend" :key="item.year">
              <RouterLink :to="{path:'/search',query:{...query,...bucket(row),yearFrom:item.year,yearTo:item.year}}">{{item.year}}</RouterLink> {{item.count}}
            </li>
          </ul>
        </details>
      </li>
    </ul>
    <nav v-if="list.total>list.pageSize" class="pager" :aria-label="title+' pages'">
      <RouterLink v-if="list.page>1" :to="{query:{...routeQuery,[pageKey]:list.page-1}}">Previous</RouterLink>
      <span>Page {{list.page}} of {{Math.ceil(list.total/list.pageSize)}}</span>
      <RouterLink v-if="list.page*list.pageSize<list.total" :to="{query:{...routeQuery,[pageKey]:list.page+1}}">Next</RouterLink>
    </nav>
  </section>
</template>

<style scoped>
.analytics-breakdown{display:flex;flex-wrap:wrap;gap:.4rem 1rem;list-style:none;padding:.45rem 0;margin:0;font-size:.88rem}
summary{cursor:pointer;font-size:.88rem}
</style>
