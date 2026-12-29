import {chromium} from 'playwright-core'
import {discover} from './discover.mjs'
import assert from 'node:assert/strict'
import {join} from 'node:path'
const origin='http://127.0.0.1:25441'
const browser=await chromium.launch({channel:process.platform==='win32'?'msedge':'chrome',headless:true})
try{
  const page=await browser.newPage()
  const errors=[]
  page.on('pageerror',err=>errors.push(err.message))
  page.on('console',msg=>{if(msg.type()==='error')console.error(msg.text().slice(0,190))})
  await page.route('**/*',r=>new URL(r.request().url()).origin===origin?r.continue():r.abort())
  page.setDefaultTimeout(10000)
  const snapshots=process.env.DISCOVERY_SCREENSHOTS
  const capture=async name=>{
    if(snapshots)await page.screenshot({path:join(snapshots,name+'.png'),fullPage:false})
  }
  try{
    await page.goto(origin+'/#/stats')
    await page.getByRole('heading',{name:'Paper metadata coverage'}).waitFor()
    await page.locator('.coverage li').filter({hasText:'Institution linked'}).getByText('16 · 50%').waitFor()
    await page.getByRole('heading',{name:'Records by type'}).waitFor()
    await page.goto(origin+'/#/search')
    await page.getByText('Record type',{exact:true}).first().waitFor()
    await page.getByText('Patent',{exact:true}).first().waitFor()
    await discover(page,origin,true,capture)
    // Additional synthetic histograms exercise the evidence thresholds independently of the 32-row index.
    const end=new Date().getFullYear()-1
    const series=new Map([['testing',[1000,2000]],['testing growing',[5,12]],
      ['testing sparse',[1,10]],['testing shrinking',[12,10]],['testing changed',[5,12]],
      ['scale',[250000,250000]],['scale slow',[100000,100002]]])
    await page.route(origin+'/api/v1/discovery/timeline?*',async route=>{
      const term=new URL(route.request().url()).searchParams.get('q')
      const counts=series.get(term)
      if(!counts)return route.fallback()
      return route.fulfill({json:{code:0,data:{total:counts[0]+counts[1],dataVersion:term==='testing changed'?'other':'test',
        byYear:[{year:end-3,count:counts[0]},{year:end,count:counts[1]}]}}})
    })
    await page.goto(origin+'/#/discover/gaps?q=testing&topics=growing,sparse,shrinking')
    await page.getByText('Small, growing share',{exact:true}).waitFor()
    await page.getByText('Limited evidence',{exact:true}).waitFor()
    await page.getByText('Declining share',{exact:true}).waitFor()
    assert.equal(await page.locator('.gap-rows article h3').first().textContent(),'growing')
    await page.getByText('0.60%',{exact:true}).waitFor()
    await page.goto(origin+'/#/discover/gaps?q=scale&topics=slow')
    await page.getByText('2 more papers · <0.1% growth').waitFor()
    await page.goto(origin+'/#/discover/gaps?q=testing&topics=changed')
    await page.getByRole('alert').filter({hasText:'The index changed'}).waitFor()
    assert.equal(await page.locator('.gap-rows article').count(),0)
    console.log('PASS gap thresholds, sample size and mixed snapshot rejection')
  }
  catch(err){await capture('failed');throw err}
  assert.deepEqual(errors,[])
}finally{
  await browser.close()
}
