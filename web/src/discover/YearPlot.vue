<script setup lang="ts">
import {computed} from 'vue'
import type {YearCount} from '../analytics'
import {fmt} from './data'
const props=defineProps<{years:YearCount[];selected:number}>()
const emit=defineEmits<{pick:[year:number]}>()
const start=computed(()=>props.years[0].year)
const end=computed(()=>props.years[props.years.length-1].year)
const counts=computed(()=>new Map(props.years.map(x=>[x.year,x.count])))
const focus=computed(()=>props.selected||end.value)
const windowStart=computed(()=>Math.max(start.value,Math.min(focus.value-19,end.value-39)))
const bars=computed(()=>Array.from({length:Math.min(40,end.value-start.value+1)},(_,i)=>{
  const year=windowStart.value+i
  return {year,count:counts.value.get(year)??0}
}))
const peak=computed(()=>Math.max(1,...bars.value.map(b=>b.count)))
const prior=computed(()=>counts.value.get(focus.value-1)??0)
const count=computed(()=>counts.value.get(focus.value)??0)
const change=computed(()=>prior.value?new Intl.NumberFormat('en-US',{style:'percent',signDisplay:'exceptZero',maximumFractionDigits:1}).format(count.value/prior.value-1):'')
</script>
<template>
  <section class="chart-box" aria-label="Publication history">
    <div class="chart-top">
      <div><h2>Papers by publication year</h2><span class="small muted">{{bars[0].year}} – {{bars[bars.length-1].year}} · Highest bar {{fmt(peak)}}</span></div>
      <div class="step-year">
        <button aria-label="Previous year" :disabled="selected===start" @click="emit('pick',selected?selected-1:end)">←</button>
        <select aria-label="Publication year" :value="selected" @change="emit('pick',Number(($event.target as HTMLSelectElement).value))">
          <option :value="0">All years</option>
          <option v-for="n in end-start+1" :key="n" :value="end+1-n">{{end+1-n}}</option>
        </select>
        <button aria-label="Next year" :disabled="selected===end" @click="emit('pick',selected?selected+1:start)">→</button>
      </div>
    </div>
    <div class="year-bars">
      <button v-for="bar in bars" :key="bar.year" :aria-pressed="bar.year===selected"
        :aria-label="bar.year+' · '+fmt(bar.count)+' papers'" :title="bar.year+' · '+fmt(bar.count)+' papers'"
        @click="emit('pick',bar.year)">
        <span :style="{height:bar.count?Math.max(2,100*bar.count/peak)+'%':'0'}"></span>
      </button>
    </div>
    <div class="axis"><span v-for="b in bars.filter((x,i)=>i===0||i===bars.length-1||bars.length>=10&&i===Math.floor(bars.length/2))" :key="b.year">{{b.year}}</span></div>
    <template v-if="end>start&&selected">
      <input type="range" :min="start" :max="end" :value="focus" aria-label="Travel through publication years" @input="emit('pick',Number(($event.target as HTMLInputElement).value))">
      <div class="axis"><span>{{start}}</span><span>Full time range</span><span>{{end}}</span></div>
    </template>
    <p v-if="!selected" class="small muted method">All years included. Choose a bar or a year to narrow the results.</p>
    <div v-if="selected" class="chart-readout" aria-live="polite">
      <strong>{{fmt(count)}}</strong> {{count===1?'paper':'papers'}} in {{selected}}
      <span v-if="change" class="small">{{change}} vs. {{selected-1}}</span>
    </div>
  </section>
</template>
