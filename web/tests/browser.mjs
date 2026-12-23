import assert from 'node:assert/strict'
import {chromium} from 'playwright-core'

// Only the disposable test runner supplies the origin. Never log in to an existing deployment.
const origin=process.env.ASAP_CI_SITE
assert.match(origin??'',/^http:\/\/127\.0\.0\.1:\d+$/)
const browser=await chromium.launch({channel:process.platform==='win32'?'msedge':'chrome',headless:true})
const errors=[]
async function session(){
  const context=await browser.newContext()
  await context.route('**/*',route=>new URL(route.request().url()).origin===origin?route.continue():route.abort())
  const page=await context.newPage()
  page.setDefaultTimeout(15000)
  page.on('pageerror',err=>errors.push(err.message))
  return page
}
async function login(page,user,password){
  await page.goto(origin+'/#/admin/governance')
  await page.getByLabel('Username or email').fill(user)
  await page.getByLabel('Password *').fill(password)
  await page.getByRole('button',{name:'Sign in',exact:true}).click()
}
try{
  const guest=await session()
  await guest.goto(origin)
  const title='Knowledge Graphs for Academic Discovery'
  await guest.getByLabel('Search keywords').fill(title)
  await guest.getByLabel('Search keywords').press('Enter')
  await guest.getByRole('link',{name:title,exact:true}).click()
  await guest.getByRole('heading',{level:1,name:title}).waitFor()
  await guest.getByRole('heading',{name:'Source and dates'}).waitFor()
  await guest.goto(origin+'/#/stats')
  await guest.getByRole('heading',{name:'Records by year'}).waitFor()
  console.log('PASS Vue search, details and statistics')
  const scholar=await session()
  await login(scholar,'researcher','ScholarDemo!24')
  await scholar.getByRole('heading',{name:'Access required'}).waitFor()
  const admin=await session()
  await login(admin,'admin','AdminDemo!24')
  await admin.getByRole('heading',{name:'Data Governance'}).waitFor()
  await admin.getByLabel('Status').selectOption('PENDING_REVIEW')
  await admin.getByRole('button',{name:'Filter',exact:true}).click()
  const row=admin.getByRole('row').filter({hasText:'Synthetic without a valid field'})
  await row.getByRole('button',{name:'Review',exact:true}).click()
  await admin.getByRole('heading',{name:'Review record'}).waitFor()
  const job=row.getByRole('link').first()
  const jobPath=await job.getAttribute('href')
  assert.ok(jobPath.includes('/admin/tasks/'))
  await admin.goto(new URL(jobPath+'?report=1',origin).href)
  await admin.getByText(/Unclassified records\s*·\s*1$/).waitFor()
  console.log('PASS Vue sign-in, scholar access restriction, admin governance and quality report')
  assert.deepEqual(errors,[])
}finally{
  await browser.close()
}
