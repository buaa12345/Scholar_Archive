import {kinds,type Field,type Point,type Star} from './atlasModel'

export interface Region extends Point {field:Field; radius:number; stars:Star[]}
export interface Camera extends Point {zoom:number}
export interface Hit {region:Region; star?:Star}
const tau = Math.PI*2

// Leave room for the floating controls. Rotate the layout, never the text, on phones.
export function placeFields(fields:Field[],width:number,height:number):Region[] {
  const portrait = width < height*.93
  const sx = (width-16)/(portrait?700:1440)
  const sy = Math.max(height-(width<660?200:148),160)/(portrait?1440:700)
  const radius = Math.min(sx,sy)
  return fields.map(field=>({
    field,stars:field.stars, radius:field.radius*radius,
    x:width/2+((portrait?field.y:field.x)-(portrait?350:720))*sx,
    y:height/2-(width<660?19:0)+((portrait?field.x:field.y)-(portrait?720:350))*sy
  }))
}
export function project(r:Region,c:Camera):Region {
  return {...r,x:r.x*c.zoom+c.x,y:r.y*c.zoom+c.y,radius:r.radius*c.zoom}
}
export function pick(regions:Region[],p:Point,range:number):Hit|undefined {
  for(const region of regions) {
    if(!region.stars.length||Math.hypot(p.x-region.x,p.y-region.y)>region.radius)continue
    let star:Star|undefined
    for(const s of region.stars) {
      const d=Math.hypot(region.x+s.x*region.radius-p.x,region.y+s.y*region.radius-p.y)
      if(d<range){range=d;star=s}
    }
    return {region,star}
  }
}

type Ctx = CanvasRenderingContext2D
function glow(ctx:Ctx,x:number,y:number,r:number,color:string) {
  const g=ctx.createRadialGradient(x,y,0,x,y,r)
  g.addColorStop(0,color)
  g.addColorStop(1,color.slice(0,7)+'00')
  ctx.fillStyle=g
  ctx.fillRect(x-r,y-r,r*2,r*2)
}

// Reusable point sprites avoid rebuilding thousands of gradients on zoom.
function sprite({color,type}:typeof kinds[number]) {
  const tile=document.createElement('canvas')
  tile.width=tile.height=48
  const ctx=tile.getContext('2d')!
  glow(ctx,24,24,24,color+'28')
  glow(ctx,24,24,11,color+'60')
  ctx.beginPath()
  if(type==='PAPER')ctx.arc(24,24,5.5,0,tau)
  else if(type==='PROJECT')ctx.rect(18.5,18.5,11,11)
  else if(type==='PATENT'){
    ctx.moveTo(24,16);ctx.lineTo(32,24);ctx.lineTo(24,32);ctx.lineTo(16,24)
  }else{
    ctx.moveTo(24,13);ctx.lineTo(27,21);ctx.lineTo(35,24);ctx.lineTo(27,27)
    ctx.lineTo(24,35);ctx.lineTo(21,27);ctx.lineTo(13,24);ctx.lineTo(21,21)
  }
  ctx.closePath()
  ctx.fillStyle=color
  ctx.fill()
  ctx.strokeStyle='#ffffff7a'
  ctx.lineWidth=.85
  ctx.stroke()
  return tile
}

export function painter(canvas:HTMLCanvasElement) {
  const ctx=canvas.getContext('2d',{alpha:false})!
  const sprites=kinds.map(sprite)
  const sky=document.createElement('canvas')
  // A dim, monochrome backdrop is clipped out of every data region.
  // It never enters the node collection, picking, evidence or counts.
  const tile=document.createElement('canvas')
  tile.width=tile.height=512
  const dust=tile.getContext('2d')!
  let seed=981
  const rand=()=>{seed=(Math.imul(seed,1664525)+1013904223)|0;return (seed>>>0)/4294967296}
  for(let i=0;i<520;i++){
    const size=.45+rand()*.65
    dust.fillStyle='rgba(181,194,206,'+(.13+rand()*.34)+')'
    dust.fillRect(rand()*512,rand()*512,size,size)
  }
  const background=ctx.createPattern(tile,'repeat')!
  let width=0,height=0
  function resize(w:number,h:number) {
    width=w; height=h
    const ratio=Math.min(window.devicePixelRatio||1,2,Math.sqrt(6500000/(w*h)))
    canvas.width=sky.width=Math.round(w*ratio)
    canvas.height=sky.height=Math.round(h*ratio)
    ctx.setTransform(ratio,0,0,ratio,0,0)
    const bg=sky.getContext('2d')!
    bg.scale(ratio,ratio)
    bg.fillStyle='#050913'
    bg.fillRect(0,0,w,h)
    glow(bg,w*.49,h*.52,w*.58,'#12346550')
    glow(bg,w*.18,h*.64,w*.35,'#083e472e')
    glow(bg,w*.88,h*.2,w*.3,'#54245921')
  }
  function paint(regions:Region[], zoom:number, selected?:Star,labels=true,demo=false) {
    ctx.drawImage(sky,0,0,width,height)
    ctx.beginPath()
    ctx.rect(0,0,width,height)
    for(const r of regions){
      ctx.moveTo(r.x+r.radius,r.y)
      ctx.arc(r.x,r.y,r.radius,0,tau)
    }
    ctx.fillStyle=background
    ctx.fill('evenodd')
    const magnification=Math.pow(zoom,.46)*(width<650 ? .7 : 1)
    const points=new Map<Star,Point>()
    for(const r of regions)for(const s of r.stars){
      points.set(s,{x:r.x+s.x*r.radius,y:r.y+s.y*r.radius})
    }
    // Every segment ends on a visible record. Never draw placeholder stars,
    // and never project a connection whose other endpoint is filtered out.
    const sparse=points.size<=180
    const segment=(a:Point,b:Point)=>{
      ctx.moveTo(a.x,a.y)
      ctx.lineTo(b.x,b.y)
    }
    ctx.beginPath()
    const bridges:Point[][]=[]
    for(const [s,a] of points)for(const {other} of s.links){
      const b=points.get(other)
      if(!b||s.id>=other.id)continue
      if(other.area!==s.area)bridges.push([a,b])
      else segment(a,b)
    }
    ctx.strokeStyle=sparse?'#65a8ec83':'#5ba6ff29'
    ctx.lineWidth=sparse?1.4:.65
    ctx.stroke()
    ctx.beginPath()
    for(const [a,b] of bridges)segment(a,b)
    ctx.strokeStyle=sparse?'#5ce5ceaa':'#68c4d32b'
    ctx.lineWidth=sparse?1.8:.85
    ctx.stroke()
    if(selected&&points.has(selected)){
      ctx.beginPath()
      for(const {other} of selected.links){
        if(points.has(other))segment(points.get(selected)!,points.get(other)!)
      }
      ctx.strokeStyle='#cef9ff'
      ctx.lineWidth=1.8
      ctx.stroke()
    }
    const size=(s:Star)=>Math.min(20,(demo ? .19+s.size**1.6*.10:(3+s.size*1.8)*Math.min(1,Math.sqrt(32/points.size)))*magnification)
    for(const {x,y,radius,field,stars} of regions) {
      if(!stars.length||x+radius<0||x-radius>width||y+radius<0||y-radius>height)continue
      ctx.lineWidth=1
      ctx.strokeStyle='#81a7daba'
      ctx.setLineDash([4,4])
      ctx.beginPath()
      ctx.arc(x,y,radius,0,tau)
      ctx.stroke()
      ctx.setLineDash([])
      ctx.globalAlpha=.98
      for(const star of stars){
        const px=x+star.x*radius, py=y+star.y*radius
        const r=size(star)
        if(px<-20||py<-20||px>width+20||py>height+20)continue
        ctx.drawImage(sprites[star.kind],px-r*4,py-r*4,r*8,r*8)
      }
      ctx.globalAlpha=1
      if(!demo&&labels&&points.size<=9){
        ctx.font='500 13px "Segoe UI",sans-serif'
        ctx.strokeStyle='#050913'
        ctx.lineWidth=4
        ctx.textAlign='center'
        ctx.fillStyle='#e1efff'
        for(const s of stars){
          const p=points.get(s)!
          const title=s.title.length>36?s.title.slice(0,34)+'…':s.title
          const w=ctx.measureText(title).width/2+5
          const u=Math.min(width-w,Math.max(w,p.x)),v=p.y+size(s)+19
          ctx.strokeText(title,u,v)
          ctx.fillText(title,u,v)
        }
      }
      if(selected&&stars.includes(selected)){
        const s=selected
        ctx.beginPath()
        ctx.arc(x+s.x*radius,y+s.y*radius,Math.max(7,size(s)+4),0,tau)
        ctx.strokeStyle='#fff'
        ctx.lineWidth=1.4
        ctx.stroke()
      }
      if(demo&&labels&&(radius>188||(radius>135&&regions.length===1))){
        ctx.font='500 12px "Segoe UI",sans-serif'
        ctx.textAlign='center'
        ctx.strokeStyle='#050913'
        ctx.lineWidth=4
        ctx.fillStyle='#e1efff'
        for(const c of field.clusters){
          if(!stars.some(s=>s.cluster===c))continue
          const u=x+c.x*radius, v=y+(c.y-c.radius*.68)*radius
          ctx.strokeText(c.topic,u,v)
          ctx.fillText(c.topic,u,v)
        }
      }
    }
  }
  return {resize,paint}
}
