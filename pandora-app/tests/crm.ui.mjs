import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdir} from 'node:fs/promises';
import {chromium,browserChannel} from '../../scripts/browser-test.mjs';

const browser = await chromium.launch({channel:browserChannel,headless:true});
const page = await browser.newPage({viewport:{width:390,height:844},locale:'zh-CN',isMobile:true,hasTouch:true});
const errors = [];
page.on('pageerror',error=>errors.push(error.message));
await page.addInitScript(()=>{
  window.PandoraCrmDevice = {
    attest(challenge) {return JSON.stringify({challenge,signature:'fixture'});},
    activate() {return true;},
    proof(method,path,digest,key) {return JSON.stringify({session:'fixture',nonce:method+':'+path,signature:digest+':'+key});},
    clear() {},
    saveTemplate(base64) {window.fixtureTemplate=base64;},
    saveExport(base64, name) {window.fixtureExport={base64, name};}
  };
});
const admin = {id:'admin',name:'系统管理员',department:'管理中心',role:'ADMIN'};
const operator = {id:'lin',name:'业务运营',department:'产品设计部',role:'EMPLOYEE'};
const employee = {id:'ordinary',name:'普通员工',department:'市场运营部',role:'EMPLOYEE'};
let current = admin, count = 16, invalidUpload = true, dropped = true, authorizationExpired = false;
const customers = [{id:'id-1',name:'<img src=x onerror=alert(1)> 参访客户',type:'PERSON',tier:'VIP',phone:'01234567',ownerName:'业务运营',hasExpiringMembership:true}];
const receipts = new Map();
await page.route('**/api/**',async route=>{
  const req = route.request(), url = new URL(req.url());
  const path = url.pathname.slice(4);
  const json = (data,status=200)=>route.fulfill({json:data,status});
  if (path==='/auth/login') return json({token:'test-'+current.id,user:current});
  if (path==='/auth/me') return json(current);
  if (path==='/workspace') return json({user:current,db:{members:[admin,operator,employee],requests:[],tasks:[],todos:[],
    logs:[],notifications:[],announcements:[],highlights:[],allowedAssignees:[],tags:[],pins:{}}});
  if (path==='/calendar/metadata') return json({year:Number(url.searchParams.get('year')),published:false,holidays:{},solarTerms:{}});
  if (path==='/crm/access') return json({management:current===admin,jobs:current===operator?['OPERATIONS']:[]});
  if (path==='/crm/participation/me') return json([{businessId:'sample-order',kind:'SALON',status:'COMPLETED',businessDate:'2026-12-04'}]);
  if (path==='/app/crm/session/challenge') return json({challenge:'fixture'});
  if (path==='/app/crm/session/enroll') return json({session:'fixture'});
  if (path==='/app/crm/session/revoke') return json({});
  if (path.startsWith('/app/crm/')) {
    const digest = createHash('sha256').update(req.postDataBuffer() || Buffer.alloc(0)).digest('hex');
    assert.equal(req.headers()['x-pandora-app-signature'],digest+':'+(req.headers()['x-pandora-write-key'] || ''));
    assert.equal(req.headers()['x-pandora-app-nonce'],req.method()+':'+url.pathname);
    if (authorizationExpired) return json({error:'App 授权已失效',code:'APP_AUTH'},403);
  }
  if (path==='/app/crm/customers' && req.method()==='POST') {
    const key=req.headers()['x-pandora-write-key'];
    const id=receipts.get(key) || 'id-'+(customers.length+1);
    if (!receipts.has(key)) customers.push({...req.postDataJSON(),id,ownerName:'业务运营'});
    receipts.set(key,id);
    if(dropped) {dropped=false; return route.abort('failed');}
    return json({id});
  }
  if (path==='/app/crm/customers/check-duplicate' && req.method()==='POST') {
    const body = req.postDataJSON();
    const hit = body.phone === '01234567';
    return json({hasDuplicate: hit, accessibleMatches: hit ? [{id:'id-1',name:customers[0].name,phone:'01234567',company:''}] : [], hiddenCount: 0});
  }
  if (path==='/app/crm/customers/query' && req.method()==='POST') {
    const q = req.postDataJSON() || {};
    const filtered = customers.filter(c => {
      if (q.customerType && c.type !== q.customerType) return false;
      if (q.customerTier && (c.tier || 'NORMAL') !== q.customerTier) return false;
      if (q.expiringOnly && !c.hasExpiringMembership) return false;
      if (q.keyword) {
        const kw = q.keyword.toLowerCase();
        return [c.id,c.name,c.phone,c.company,c.ownerName].some(v=>v?.toLowerCase().includes(kw));
      }
      return true;
    });
    return json({items:filtered,total:filtered.length,page:q.page||1,size:q.size||50,totalPages:1});
  }
  if (path==='/app/crm/customers') return json(customers);
  if (path==='/app/crm/overview/business') return json([
    {kind:'MALL_ORDER',total:2,planned:0,inProgress:1,completed:1,cancelled:0},
    {kind:'TICKETING',total:1,planned:1,inProgress:0,completed:0,cancelled:0},
    {kind:'PRIVATE_BANQUET',total:0,planned:0,inProgress:0,completed:0,cancelled:0},
    {kind:'BUSINESS_VISIT',total:0,planned:0,inProgress:0,completed:0,cancelled:0},
    {kind:'SALON',total:1,planned:0,inProgress:0,completed:1,cancelled:0},
    {kind:'MEMBER_SERVICE',total:0,planned:0,inProgress:0,completed:0,cancelled:0}
  ]);
  if (path==='/app/crm/membership-templates') return json([
    {code:'TICKET_ANNUAL_STD',kind:'TICKET_ANNUAL',label:'线下演艺票务年卡（标准）',tier:'演出年卡',durationMonths:12,defaultEntitlements:[{name:'演艺票务兑换',quantity:6}]}
  ]);
  const bigExportBytes = Buffer.alloc(100_000, 0x41);
  if (path==='/app/crm/export') return route.fulfill({body:bigExportBytes,contentType:'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'});
  if (path==='/app/crm/participation/me') return json([{businessId:'sample-order',businessNumber:'YW-SAMPLE',kind:'SALON',status:'COMPLETED',businessDate:'2026-12-04',responsible:true,title:'线下沙龙专场',canOpenDetail:true}]);
  if (path==='/app/crm/customer-owners') return json([operator]);
  if (path.startsWith('/app/crm/customers/')) return json({customer:customers.find(c=>c.id===path.split('/').at(-1)),
    memberships:[{id:'member-1',kind:'MALL',tier:'年度会员',startsOn:'2026-01-01',endsOn:'2026-12-31',active:true,
      notes:'高价值老客',savedAmount:288.50,activityCount:6,missedPrizeCount:1}],
    entitlements:[{id:'ent-1',name:'参访',membershipId:'member-1',used:1,quantity:5}],usage:[],business:[]});
  if (path==='/app/crm/business/query' && req.method()==='POST') {
    const items = [{id:'biz-mall-1',customerId:'id-1',customerName:customers[0].name,kind:'MALL_ORDER',title:'联名限定礼盒 x1',businessDate:'2026-12-04',status:'COMPLETED',ownerId:'lin',ownerName:'业务运营',notes:'',imported:true}];
    return json({items,total:items.length,page:1,size:50,totalPages:1});
  }
  if (path==='/app/crm/business/biz-mall-1') return json({
    business:{id:'biz-mall-1',customerId:'id-1',customerName:customers[0].name,kind:'MALL_ORDER',title:'联名限定礼盒 x1',businessDate:'2026-12-04',status:'COMPLETED',ownerId:'lin',ownerName:'业务运营',notes:'',imported:true},
    participants:[],canEdit:true,canViewCustomer:true,payments:[{status:'RECEIVED',amount:249.00}],responsible:operator,
    storeOrder:{businessId:'biz-mall-1',orderNo:'ORD-APP-001',tradeNo:'TR-APP-001',consignee:'张收货',phone:'13800138888',shippingAddress:'上海市静安区南京西路100号',expressCompany:'顺丰速运',trackingNo:'SF778899',productInfo:'联名限定礼盒 x1',orderAmount:299.00,paidAmount:249.00,orderStatusRaw:'已完成',paymentStatusRaw:'已支付',orderedAt:'2026-12-04T12:30:00'}
  });
  if (path==='/app/crm/business') return json([]);
  if (path==='/app/crm/employees') return json(Array.from({length:count},(_,id)=>({id:'person-'+id,name:'员工 '+id,department:id%2?'运营部':'行政部'})));
  if (path==='/app/crm/store/template') return route.fulfill({body:Buffer.from('PK fixture'),contentType:'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'});
  if (path==='/app/crm/store/import') {
    const ct = req.headers()['content-type'] || '';
    assert.ok(ct.includes('spreadsheetml') || ct.includes('text/csv'), 'unexpected import content-type: ' + ct);
    return invalidUpload?json({error:'第 3 行「实付金额」不能为负数'},400):
      json({membersCreated:1,ordersCreated:1,membersUpdated:0,ordersUpdated:0});
  }
  return json({error:'Unexpected '+path},404);
});

const modal = page.locator('#modal');
const crmRoot = page.locator('#crm-root');
const crm = name=>crmRoot.getByRole('button',{name,exact:true});
const crmTab = name=>crmRoot.getByRole('tab',{name,exact:true});
const login = async scope=>{
  current = scope;
  await page.locator('[name=identifier]').fill(current.name);
  await page.locator('[name=password]').fill('fixture');
  await page.getByRole('button',{name:'登录',exact:true}).click();
  await page.locator('.dashboard-page').waitFor();
  await page.locator('.nav [data-route=calendar]').click();
};
const enter = ()=>page.locator('[data-task-view=crm]').click();
try {
  const url = process.env.PANDORA_URL || 'http://127.0.0.1:5173';
  await page.goto(url);
  await login(admin);
  await page.locator('[data-action=calendar-back]').waitFor();
  const before = await page.locator('.ios-month-title').innerText();
  assert.equal(await page.locator('.nav button').count(),4);
  await page.setViewportSize({width:320,height:780});
  assert.ok(await page.locator('[data-task-view=crm]').evaluate(button=>button.getBoundingClientRect().right<=innerWidth));
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false,'320px company nav must not overflow');
  await page.setViewportSize({width:390,height:844});
  await enter();
  await crmTab('客户档案').waitFor();
  await crmTab('导入 Excel').waitFor();
  // Main CRM renders in-page without modal white overlay
  assert.equal(await modal.evaluate(el=>el.open),false);
  assert.equal(await crmRoot.locator('img').count(),0);
  // Multi-dimensional customer filter & reset
  await crmRoot.locator('[data-crm-filters] [name=customerTier]').selectOption('CONFIDENTIAL');
  await crmRoot.getByText('没有符合条件的记录',{exact:true}).waitFor();
  await crmRoot.locator('[data-crm-reset-filters]').click();
  await crm(customers[0].name).waitFor();
  // App ledger export via native bridge (100 KB chunked base64 matches exact payload)
  await crm('导出台账 Excel').click();
  await page.waitForFunction(()=>window.fixtureExport?.base64?.length === Math.ceil(100000/3)*4);
  assert.equal(await page.evaluate(()=>window.fixtureExport.base64), Buffer.alloc(100_000, 0x41).toString('base64'));
  await crm(customers[0].name).click();
  await crmRoot.getByText('01234567',{exact:true}).waitFor();
  await crmRoot.getByText('年度会员 · 商城会员',{exact:true}).waitFor();
  await crmRoot.getByText('高价值老客',{exact:true}).waitFor();
  await crmRoot.getByText('6 次',{exact:true}).waitFor();
  await crmRoot.getByText('业务运营负责人',{exact:true}).waitFor();
  await crm('核销').click();
  assert.equal(await crmRoot.locator('[name=quantity]').getAttribute('max'),'4');
  assert.equal(await crmRoot.locator('[name=usedOn]').getAttribute('min'),'2026-01-01');
  // Step-by-step back: form -> customer detail -> list -> calendar
  await page.evaluate(()=>window.pandoraBack());
  await crmRoot.getByText('年度会员 · 商城会员',{exact:true}).waitFor();
  await page.evaluate(()=>window.pandoraBack());
  await crm('录入客户').waitFor();
  await page.evaluate(()=>window.pandoraBack());
  await page.locator('.ios-month-title').waitFor();
  assert.equal(await page.locator('.ios-month-title').innerText(),before);
  await enter();
  await crm('录入客户').click();
  await crmRoot.locator('[name=phone]').fill('01234567');
  await crmRoot.locator('[name=phone]').blur();
  await crmRoot.locator('[data-crm-dup]').getByText(/检测到已有相似客户档案/).waitFor();
  await crmRoot.locator('[name=phone]').fill('');
  await crm('保存').click();
  assert.equal(await crmRoot.locator('[name=name]').evaluate(el=>el.validity.valueMissing),true);
  await crmRoot.locator('[name=name]').fill('团队验收客户');
  await crm('保存').click();
  await crmRoot.getByRole('alert').getByText(/连接服务失败/).waitFor();
  assert.equal(await crmRoot.locator('[name=name]').inputValue(),'团队验收客户');
  await crm('保存').click();
  await crmRoot.getByRole('heading',{name:'团队验收客户',exact:true}).waitFor();
  assert.equal(customers.filter(c=>c.name==='团队验收客户').length,1);
  await crm('登记业务').click();
  await crmRoot.getByText('已选 0 / 16 人',{exact:true}).waitFor();
  assert.equal(await crmRoot.locator('[name=customerId]').inputValue(), 'id-2');
  await crmRoot.locator('[data-crm-picker-search=customerId]').fill('01234567');
  await crmRoot.locator('[data-crm-picker-hint=customerId]').getByText(/共匹配/).waitFor();
  await crm('返回客户档案').click();
  count=101;
  await crm('登记业务').click();
  const participants=crmRoot.locator('[name=participants]');
  await crmRoot.getByText('已选 0 / 101 人（最多可选 100 人）',{exact:true}).waitFor();
  await participants.evaluateAll(boxes=>boxes.slice(0,100).forEach(box=>box.click()));
  assert.equal(await participants.last().isDisabled(),true);
  await participants.nth(99).uncheck();
  assert.equal(await participants.last().isDisabled(),false);
  await crmTab('导入 Excel').click();
  await crm('下载 Excel 模板').click();
  await page.waitForFunction(()=>window.fixtureTemplate==='UEsgZml4dHVyZQ==');
  await crmRoot.locator('[name=file]').setInputFiles({name:'商城数据.csv',mimeType:'text/csv',buffer:Buffer.from('序号,用户名称\n')});
  await crm('开始导入').click();
  await crmRoot.getByRole('alert').getByText(/第 3 行.*实付金额/).waitFor();
  invalidUpload=false;
  await crmRoot.locator('[name=file]').setInputFiles({name:'商城数据.xlsx',mimeType:'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',buffer:Buffer.from('PK sample')});
  await crm('开始导入').click();
  await crmRoot.getByRole('heading',{name:'导入完成'}).waitFor();
  await crmRoot.getByRole('status').getByText(/新增会员 1 条.*新增订单 1 条/s).waitFor();
  await mkdir('output/playwright',{recursive:true});
  await page.screenshot({path:'output/playwright/crm-excel-result.png'});
  // APP_AUTH expiry shows in-place error & re-auth button without crashing/closing CRM
  authorizationExpired=true;
  await crm('查看业务记录').click();
  await crmRoot.getByRole('alert').getByText(/授权已失效/).first().waitFor();
  await crmTab('导入 Excel').waitFor();
  authorizationExpired=false;
  await crm('重新授权并重试').click();
  await crm('登记业务').waitFor();
  assert.equal(await crmRoot.locator('.crm-overview-card').count(),6);
  // Open imported mall order detail and verify full 20-col fields (including consignee/phone/address)
  await crm('联名限定礼盒 x1').click();
  await crmRoot.getByText('ORD-APP-001',{exact:true}).waitFor();
  await crmRoot.getByText('张收货',{exact:true}).waitFor();
  await crmRoot.getByText('13800138888',{exact:true}).waitFor();
  await crmRoot.getByText('上海市静安区南京西路100号',{exact:true}).waitFor();
  await crmRoot.getByText('SF778899',{exact:true}).waitFor();
  await page.evaluate(()=>localStorage.clear());
  await page.reload();
  await login(operator);
  await enter();
  await crm('录入客户').waitFor();
  assert.equal(await crmTab('导入 Excel').count(),0);
  await page.evaluate(()=>localStorage.clear());
  await page.reload();
  await login(employee);
  assert.equal(await page.locator('[data-task-view=crm]').count(),0);
  await page.locator('.nav [data-route=mine]').click();
  await page.getByRole('button',{name:/我的业务参与/}).click();
  await modal.getByText('sample-order',{exact:true}).waitFor();
  assert.deepEqual(errors,[]);
  console.log('CRM App browser flow passed: unified nav, full-screen page, step back, in-place APP_AUTH recovery, top-level Excel tab, write retry, participant limits and permissions');
} finally {
  await browser.close();
}
