import {referenceName,type RecordItem} from '../api'
import {words,type Graph} from './data'

export const kinds = [
  {type:'PAPER', name:'Paper', color:'#5cb5ff'},
  {type:'PATENT', name:'Patent', color:'#ffba60'},
  {type:'PROJECT', name:'Project', color:'#4ddfb0'},
  {type:'AWARD', name:'Award', color:'#ff74aa'},
]
export interface Point {x:number; y:number}
interface Disc extends Point {radius:number; stars:Star[]}
export interface Cluster extends Disc {topic:string}
export interface Link {other:Star; reason:string; weight:number}
export interface Star extends Point {
  id:number; key:string; title:string; area:string; kind:number; year:number; size:number
  cluster:Cluster; links:Link[]; simulated:boolean
}
export interface Field extends Disc {name:string; clusters:Cluster[]}
export const recordName=(s:Star)=>s.title
export const explanations:Record<string,string>={
  CONTENT_SIMILARITY:'Similar content',SHARED_CONTRIBUTORS:'Shared contributors',SHARED_FIELDS:'Shared fields'
}

function connect(a:Star,b:Star,reason:string,weight:number){
  if(a===b)return
  a.links.push({other:b,reason,weight})
  b.links.push({other:a,reason,weight})
}

// Place groups next to their strongest neighbors without overlapping their field boundaries.
// A link crossing two groups contributes exactly once to the affinity between them.
function pack(discs:Disc[],aspect:number){
  const owner=new Map<Star,number>()
  const weights=discs.map(()=>discs.map(()=>0))
  discs.forEach((d,i)=>{
    d.radius=Math.sqrt(d.stars.length)+1
    for(const s of d.stars)owner.set(s,i)
  })
  discs.forEach((d,i)=>{
    for(const s of d.stars)for(const edge of s.links){
      const j=owner.get(edge.other)
      if(j!=null&&i!==j)weights[i][j]+=edge.weight
    }
  })
  const placed:number[]=[]
  const remaining=new Set(discs.map((_,i)=>i))
  while(remaining.size){
    let next=0,best=-1
    for(const i of remaining){
      const priority=discs[i].radius+placed.reduce((v,j)=>v+weights[i][j],0)
      if(priority>best){next=i;best=priority}
    }
    const node=discs[next]
    let cost=Infinity
    for(const anchor of placed){
      const p=discs[anchor],d=(node.radius+p.radius)*1.09
      for(let k=0;k<32;k++){
        const angle=k*Math.PI/16+(aspect===1?discs[next].stars[0].id%29*.07:0)
        const x=p.x+d*Math.cos(angle),y=p.y+d*Math.sin(angle)
        let value=aspect===1?x*x+y*y:(Math.abs(x)+node.radius)**2/aspect**2+(Math.abs(y)+node.radius)**2
        for(const j of placed){
          const other=discs[j],distance=Math.hypot(x-other.x,y-other.y)
          if(distance<(node.radius+other.radius)*1.07){value=Infinity;break}
          value+=Math.log1p(weights[next][j])*Math.max(0,distance-node.radius-other.radius)**2
        }
        if(value<cost){node.x=x;node.y=y;cost=value}
      }
    }
    placed.push(next)
    remaining.delete(next)
  }
}

// Breadth-first layers follow the actual local adjacency list. Stronger neighbors
// are visited first, siblings remain together. Unlinked components start new roots.
function spread(cluster:Cluster){
  const unplaced=new Set(cluster.stars)
  const order=[...unplaced].sort((a,b)=>b.links.length-a.links.length||a.id-b.id)
  const levels:Star[][]=[]
  for(const root of order){
    if(!unplaced.delete(root))continue
    let wave=[root],depth=0
    while(wave.length){
      const next:Star[]=[]
      if(!levels[depth])levels.push([])
      levels[depth].push(...wave)
      for(const s of wave)for(const {other} of s.links)if(unplaced.delete(other))next.push(other)
      depth++
      wave=next
    }
  }
  const offset=levels[0].length===1?0:1
  let used=0
  for(const [depth,layer] of levels.entries()){
    const radius=Math.sqrt((used+layer.length*.5)/order.length)
    for(const [i,s] of layer.entries()){
      const a=(i+.5*(depth%2))*Math.PI*2/layer.length-.65
      const distance=depth+offset===0?0:radius*cluster.radius
      s.x=cluster.x+Math.cos(a)*distance
      s.y=cluster.y+Math.sin(a)*distance
    }
    used+=layer.length
  }
  if(order.length<3)return
  // Pull connected records together, then resolve local collisions with a spatial grid.
  const spacing=cluster.radius*1.15/Math.sqrt(order.length)
  for(let step=0;step<16;step++){
    const grid=new Map<number,Star[]>()
    for(const s of order){
      let dx=0,dy=0,weight=0
      for(const edge of s.links){
        if(edge.other.cluster!==cluster)continue
        dx+=(edge.other.x-s.x)*edge.weight
        dy+=(edge.other.y-s.y)*edge.weight
        weight+=edge.weight
      }
      if(weight){
        const pull=.16*(1-step/16)/weight
        s.x+=dx*pull;s.y+=dy*pull
      }
      const key=Math.floor(s.x/spacing)+4096*Math.floor(s.y/spacing)
      for(let i=-1;i<=1;i++)for(let j=-1;j<=1;j++){
        const bucket=grid.get(key+i+4096*j)
        if(!bucket)continue
        for(const t of bucket){
          const x=s.x-t.x,y=s.y-t.y,d=Math.hypot(x,y)
          if(d>=spacing||!d)continue
          const shift=.47*(spacing-d)/d
          s.x+=x*shift;s.y+=y*shift;t.x-=x*shift;t.y-=y*shift
        }
      }
      if(!grid.has(key))grid.set(key,[])
      grid.get(key)!.push(s)
    }
  }
  const extent=Math.max(...order.map(s=>Math.hypot(s.x-cluster.x,s.y-cluster.y)))
  for(const s of order){
    s.x=cluster.x+(s.x-cluster.x)*cluster.radius/extent
    s.y=cluster.y+(s.y-cluster.y)*cluster.radius/extent
  }
}

function layout(stars:Star[]):Field[]{
  // Keep layout cost bounded even when every search hit lists a different field.
  const counts=new Map<string,number>()
  for(const s of stars)counts.set(s.area,(counts.get(s.area)??0)+1)
  const names=[...counts.keys()].sort((a,b)=>counts.get(b)!-counts.get(a)!)
  const index=new Map<string,Field>()
  for(const s of stars){
    const name=names.indexOf(s.area)<24?s.area:'Other fields'
    if(!index.has(name))index.set(name,{name,x:0,y:0,radius:0,stars:[],clusters:[]})
    const f=index.get(name)!
    s.links.sort((a,b)=>b.weight-a.weight||a.other.id-b.other.id)
    s.size+=1+Math.log2(1+s.links.length)
    f.stars.push(s)
    s.cluster.stars.push(s)
    if(!f.clusters.includes(s.cluster))f.clusters.push(s.cluster)
  }
  const fields=[...index.values()]
  if(!fields.length)return []
  pack(fields,2)
  const left=Math.min(...fields.map(f=>f.x-f.radius)),right=Math.max(...fields.map(f=>f.x+f.radius))
  const top=Math.min(...fields.map(f=>f.y-f.radius)),bottom=Math.max(...fields.map(f=>f.y+f.radius))
  const scale=Math.min(1380/(right-left),650/(bottom-top))
  for(const f of fields){
    f.x=720+(f.x-(left+right)/2)*scale
    f.y=350+(f.y-(top+bottom)/2)*scale
    f.radius*=scale
    pack(f.clusters,1)
    const cx=(Math.min(...f.clusters.map(c=>c.x-c.radius))+Math.max(...f.clusters.map(c=>c.x+c.radius)))/2
    const cy=(Math.min(...f.clusters.map(c=>c.y-c.radius))+Math.max(...f.clusters.map(c=>c.y+c.radius)))/2
    for(const c of f.clusters){c.x-=cx;c.y-=cy}
    const extent=Math.max(...f.clusters.map(c=>Math.hypot(c.x,c.y)+c.radius))/.89
    for(const c of f.clusters){
      c.x/=extent;c.y/=extent;c.radius/=extent
      spread(c)
    }
  }
  return fields
}

function cluster(topic:string):Cluster{return {topic,x:0,y:0,radius:0,stars:[]}}
export function indexedFields(records:RecordItem[],graph?:Graph){
  const unique=new Map<string,RecordItem>()
  for(const row of [...(graph?[graph.center,...graph.items]:[]),...records]){
    if(kinds.some(k=>k.type===row.type)&&!unique.has(row.achievementId))unique.set(row.achievementId,row)
  }
  const rows=[...unique.values()].slice(0,151)
  const groups=new Map<string,Cluster>()
  const stars:Star[]=rows.map((row,id)=>{
    const area=row.fields?.[0]?.name?referenceName(row.fields[0]):'Unclassified'
    if(!groups.has(area))groups.set(area,cluster(area))
    const citations=row.citationCount??(typeof row.paper?.citationCount==='number'?row.paper.citationCount:0)
    return {id,key:row.achievementId,title:row.title,area,cluster:groups.get(area)!,
      kind:kinds.findIndex(k=>k.type===row.type),year:row.year??0,simulated:!!row.isSimulated,
      x:0,y:0,links:[],size:Math.log10(1+Math.max(0,citations))}
  })
  const info=rows.map(row=>({
    authors:new Set(row.authors?.map(a=>a.scholarId).filter(Boolean)),
    terms:new Set(words(row.title).slice(0,18)),
    fields:new Set(row.fields?.map(f=>f.fieldId).filter(Boolean))
  }))
  // Two generic words repeated across the result set do not establish a link.
  const frequency=new Map<string,number>()
  for(const {terms} of info)for(const term of terms)frequency.set(term,(frequency.get(term)??0)+1)
  const reasons=new Map(graph?.explanations?.map(e=>[e.achievementId,e.reasons]))
  for(let i=0;i<stars.length;i++)for(let j=0;j<i;j++){
    const a=info[i],b=info[j],evidence:string[]=[]
    let weight=0
    if(j===0&&reasons.has(stars[i].key)){
      const why=reasons.get(stars[i].key)!.map(r=>explanations[r]).filter(Boolean)
      if(why.length){evidence.push('Index · '+why.join(', '));weight+=3}
    }
    if([...a.authors].some(id=>b.authors.has(id))){evidence.push('Shared contributor ID');weight+=3}
    const common=[...a.terms].filter(t=>b.terms.has(t))
    if(common.length>=2&&common.some(t=>frequency.get(t)!<=Math.max(3,rows.length/4))){
      evidence.push('Title terms · '+common.slice(0,3).join(', '));weight+=2
    }
    if(stars[i].area!==stars[j].area&&[...a.fields].some(id=>b.fields.has(id))){
      evidence.push('Overlapping fields');weight++
    }
    if(weight)connect(stars[i],stars[j],evidence.join(' / '),weight)
  }
  return layout(stars)
}

/** Offline network fixture. Topics recur across fields so shared work can bridge
 * them. Only metadata and reference targets are generated, never coordinates. */
const topics:Record<string,string>={
  'Computer Science':'Machine learning|Computer vision|Data systems|Language models|Robotics|Knowledge graphs',
  'Medicine':'Medical imaging|Machine learning|Immunology|Genomics|Neural circuits',
  'Engineering':'Robotics|Fluid mechanics|Control systems|Solar cells|Photonics',
  'Life Sciences':'Genomics|Cell biology|Immunology|Biodiversity|Biochemistry',
  'Physics':'Quantum optics|Fluid mechanics|Particle physics|Thermodynamics|Photonics',
  'Materials Science':'Polymers|Nanomaterials|Photonics|Solar cells',
  'Chemistry':'Catalysis|Polymers|Spectroscopy|Biochemistry',
  'Astronomy':'Exoplanets|Spectroscopy|Particle physics',
  'Earth Science':'Climate dynamics|Biodiversity|Oceanography',
  'Energy':'Solar cells|Catalysis|Thermodynamics',
  'Economics':'Market design|Data systems|Decision theory',
  'Neuroscience':'Neural circuits|Medical imaging|Cognition',
  'Education':'Learning analytics|Cognition|Knowledge graphs',
  'Mathematics':'Decision theory|Control systems',
  'Ecology':'Biodiversity|Climate dynamics',
  'Linguistics':'Language models|Cognition',
  'Psychology':'Cognition|Decision theory',
  'Law':'Privacy|Market design',
  'Design':'Computer vision|Robotics',
  'Agriculture':'Crop genetics|Genomics',
  'Optics':'Photonics|Quantum optics',
}
export function sampleFields(){
  let seed=12835
  const random=()=>{seed=(Math.imul(1664525,seed)+1013904223)|0;return (seed>>>0)/4294967296}
  const stars:Star[]=[],cross=new Map<string,Star[]>()
  for(const [area,list] of Object.entries(topics)){
    const subjects=list.split('|'),fieldPapers:Star[]=[]
    for(const [i,topic] of subjects.entries()){
      const c=cluster(topic),papers:Star[]=[],prior=cross.get(topic)??[]
      const count=Math.round((i===0?36:9)*subjects.length**2+random()*80)
      for(let n=0;n<count;n++){
        const main=i%4
        const kind=n===0?0:random()<.58?main:Math.floor(random()*4)
        const year=2000+Math.floor(26*n/count),id=stars.length+1
        const title=topic+' · '+kinds[kind].name+' #'+id
        const s:Star={key:'DEMO-'+id,id,title,area,cluster:c,kind,year,simulated:true,x:0,y:0,size:0,links:[]}
        if(papers.length){
          const parent=papers[Math.floor(random()**1.75*papers.length)]
          connect(s,parent,kind===0?'Simulated reference':'Simulated supporting paper',3)
        }
        if(prior.length&&random()<.09){
          const other=prior[Math.floor(random()*prior.length)]
          if(other.year<year)connect(s,other,'Simulated cross-field reference · '+topic,2)
        }
        if(i&&fieldPapers.length&&random()<.12){
          const other=fieldPapers[Math.floor(random()*fieldPapers.length)]
          if(other.year<year)connect(s,other,'Simulated cross-topic reference',1)
        }
        if(kind===0)papers.push(s)
        stars.push(s)
      }
      fieldPapers.push(...papers)
      cross.set(topic,[...prior,...papers])
    }
  }
  return layout(stars)
}
