/** A deterministic teaching dataset, entirely separate from the public catalog. */
export const kinds = [
  {type:'PAPER', name:'Paper', color:'#5cb5ff'},
  {type:'PATENT', name:'Patent', color:'#ffba60'},
  {type:'PROJECT', name:'Project', color:'#4ddfb0'},
  {type:'AWARD', name:'Award', color:'#ff74aa'},
]
export interface Point {x:number; y:number}
export interface Cluster extends Point {radius:number; topic:string; kind:number}
export interface Star extends Point {
  id:number; cluster:Cluster; kind:number; year:number; views:number; size:number
}
export interface Field extends Point {
  name:string; radius:number; clusters:Cluster[]; stars:Star[]
}

// Editorial coordinates keep landmarks stable across filters and sessions.
// Locations inside a ring are relative to its radius. Every star belongs to one topic.
const layout:[string,number,number,number,number,string][] = [
  ['Computer Science',655,339,164,0,'Machine learning|Computer vision|Data systems|Language models|Cryptography|Robotics|Knowledge graphs'],
  ['Medicine',947,198,131,2,'Immunology|Oncology|Precision medicine|Cardiology|Medical imaging'],
  ['Engineering',977,500,134,1,'Autonomous systems|Aerodynamics|Fluid mechanics|Control theory|Microelectronics|Smart manufacturing'],
  ['Life Sciences',352,246,123,2,'Cell biology|Genomics|Botany|Molecular biology|Biochemistry'],
  ['Physics',414,536,120,0,'Quantum optics|Particle physics|Condensed matter|Thermodynamics|Photonics'],
  ['Materials Science',1219,327,103,1,'Polymers|Nanomaterials|Ceramics|Metallurgy'],
  ['Chemistry',109,361,88,3,'Catalysis|Organic synthesis|Spectroscopy|Electrochemistry'],
  ['Astronomy',679,609,75,0,'Exoplanets|Cosmology|Stellar evolution'],
  ['Earth Science',115,127,77,2,'Geology|Climate dynamics|Oceanography'],
  ['Energy',1324,114,77,1,'Solar cells|Grid storage|Hydrogen power'],
  ['Economics',1276,574,78,0,'Econometrics|Market design|Development economics'],
  ['Neuroscience',729,79,67,3,'Brain mapping|Neural circuits|Cognition'],
  ['Education',176,580,72,2,'Learning analytics|Science education|Digital literacy'],
  ['Mathematics',434,60,51,0,'Algebra|Geometry'],
  ['Ecology',1141,94,56,2,'Biodiversity|Conservation'],
  ['Linguistics',571,105,51,3,'Phonetics|Semantics'],
  ['Psychology',265,61,45,0,'Memory|Perception'],
  ['Law',251,417,46,1,'Privacy law|Intellectual property'],
  ['Design',1370,432,49,3,'Interaction design|Industrial design'],
  ['Agriculture',1137,617,48,2,'Soil science|Crop genetics'],
  ['Optics',802,517,43,1,'Laser systems|Imaging optics'],
]
export function randomSource(seed:number) {
  return () => {
    seed = Math.imul(1664525,seed) + 1013904223 | 0
    return (seed >>> 0) / 4294967296
  }
}

export function makeFields():Field[] {
  const rng = randomSource(12835)
  const turn = Math.PI*2
  let id = 0
  return layout.map(([name,x,y,radius,primary,subjects])=>{
    const topics = subjects.split('|')
    const phase = rng()*turn
    const clusters:Cluster[] = topics.map((topic,i)=>{
      const angle = phase + (i-1)*turn/(topics.length-1)
      const offset = i ? .71+rng()*.028 : 0
      return {topic, x:Math.cos(angle)*offset, y:Math.sin(angle)*offset,
        radius:i ? .145+rng()*.108 : .51+rng()*.12,
        kind:i ? (primary+i)%4 : primary}
    })
    const stars:Star[] = []
    for (const c of clusters) {
      const angle = turn*rng(), cos = Math.cos(angle), sin = Math.sin(angle)
      const tilt = .52+rng()*.44, arms = 2+Math.floor(rng()*3)
      const twist = (rng()>.5?-1:1)*(3.3+rng()*3)
      const count = Math.round(90+radius*radius*(c===clusters[0] ? .082 : c.radius*.069))
      for (let i=0; i<count; i++) {
        // A dense nucleus, curved arms and scattered stars in the outer halo.
        const halo = c===clusters[0] && rng()<.29
        const t = Math.pow(rng(),.78)
        const a = halo ? turn*rng() : turn*(i%arms)/arms+twist*t+(rng()+rng()-1)*(.67+.44*t)
        const r = halo ? Math.sqrt(rng())*.97 : t*c.radius
        const u = r*Math.cos(a), v = r*Math.sin(a)*(halo?1:tilt)
        const kind = rng()<.74 ? c.kind : Math.floor(rng()*4)
        const year=2000+Math.floor(rng()*26)
        const views=1+Math.round(Math.pow(rng(),5)*1450)+(rng()<.012?1600:0)
        stars.push({id:++id,cluster:c,kind,year,views,
          x:c.x+u*cos-v*sin, y:c.y+u*sin+v*cos, size:.34+views/1000})
      }
    }
    return {name,x,y,radius,clusters,stars}
  })
}

export function recordName(star:Star) {
  return star.cluster.topic+' · '+kinds[star.kind].name+' #'+star.id
}
