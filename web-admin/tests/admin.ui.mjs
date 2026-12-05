import assert from 'node:assert/strict';
import { mkdir, readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import http from 'node:http';

import { chromium, browserChannel } from '../../scripts/browser-test.mjs';
const webRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const artifacts = path.join(webRoot, 'tests/artifacts');
await mkdir(artifacts, { recursive: true });
const server = http.createServer(async (req, res) => {
  try {
    const name = new URL(req.url, 'http://localhost').pathname;
    const file = path.resolve(webRoot, '.' + (name === '/' ? '/index.html' : name));
    if (!file.startsWith(webRoot + path.sep)) { res.writeHead(403).end(); return; }
    const body = await readFile(file);
    res.writeHead(200, { 'Content-Type': file.endsWith('.js') ? 'text/javascript' : file.endsWith('.css') ? 'text/css' : 'text/html' }).end(body);
  } catch { res.writeHead(404).end(); }
});
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
const url = 'http://127.0.0.1:' + server.address().port;
const browser = await chromium.launch({ channel: browserChannel, headless: true });
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, locale: 'zh-CN', timezoneId: 'Asia/Shanghai' });
const page = await context.newPage(), errors = [], checks = [], requests = [], mutations = [];
page.on('pageerror', error => errors.push(error.message));
await page.clock.setFixedTime(new Date('2026-10-23T10:00:00+08:00'));
const users = [
  { id: 'admin', name: '系统管理员', role: 'ADMIN', department: '管理中心', enabled: true },
  { id: 'founder', name: '许文清', role: 'FOUNDER', department: '管理中心', enabled: true },
  { id: 'lin', name: '林予安', role: 'EMPLOYEE', department: '产品设计部', enabled: true },
  { id: 'zhou', name: '周一鸣', phone: '13800138002', gender: '其他', role: 'TEAM_LEAD', department: '产品设计部', enabled: true },
  { id: 'chen', name: '陈嘉宁', role: 'EMPLOYEE', department: '市场运营部', enabled: false },
  { id: 'shareholder', name: '张股东', role: 'SHAREHOLDER', department: '董事会', enabled: true }
];
const highlights = [];
const customers = [{id:'customer-1',type:'PERSON',assigned:true},{id:'customer-2',type:'COMPANY',assigned:false}];
const business = [
  {id:'business-1',customerId:'customer-1',kind:'SALON',status:'COMPLETED',businessDate:'2026-10-23',storeOrder:null},
  {id:'business-2',customerId:'customer-1',kind:'MALL_ORDER',status:'COMPLETED',businessDate:'2026-10-23',storeOrder:{
    businessId:'business-2',orderNo:'ORD-WEB-001',tradeNo:'TR-WEB-001',expressCompany:'顺丰速运',trackingNo:'SF88001122',
    productInfo:'限定联名礼盒 x1',orderAmount:299.00,paidAmount:249.00,orderStatusRaw:'已完成',paymentStatusRaw:'已支付',orderedAt:'2026-10-23T10:15:00'
  }}
];
const businessOverview = [
  {kind:'MALL_ORDER',total:0,planned:0,inProgress:0,completed:0,cancelled:0},
  {kind:'TICKETING',total:0,planned:0,inProgress:0,completed:0,cancelled:0},
  {kind:'PRIVATE_BANQUET',total:0,planned:0,inProgress:0,completed:0,cancelled:0},
  {kind:'BUSINESS_VISIT',total:0,planned:0,inProgress:0,completed:0,cancelled:0},
  {kind:'SALON',total:1,planned:0,inProgress:0,completed:1,cancelled:0},
  {kind:'MEMBER_SERVICE',total:0,planned:0,inProgress:0,completed:0,cancelled:0}
];
const storeSync = {enabled:true,endpointConfigured:true,running:false,recentBatches:[
  {id:'batch-failed-001',status:'FAILED',trigger:'SCHEDULED',staged:false,pages:1,itemCount:2,appliedCount:0,skippedCount:0,error:'同步未完成，请检查商城配置或稍后重试',startedAt:'2026-10-23T09:00:00+08:00',finishedAt:'2026-10-23T09:01:00+08:00'}
]};
const assignedJobs = new Map(), revenue = [], contracts = [];
const staffRecord = {id:'lin',name:'林予安',department:'产品设计部',positionName:'业务专员',hiredOn:'2024-03-01',phone:'13900139000',enabled:true,contractStatus:'MISSING',jobs:['OPERATIONS']};
let uploadedContract = false;
const tasks = [{id:'task-1', title:'客户方案评审', detail:'确认方案与验收标准', dueAt:'2026-10-27T15:00', owners:['lin'], ownerNames:['林予安']}];
let currentUser = users[0], failLoad = false, unauthorized = false;
await page.route('**/api/**', async route => {
  const req = route.request(), p = new URL(req.url()).pathname.slice(4), method = req.method();
  const multipart = req.headers()['content-type']?.startsWith('multipart/form-data');
  const body = req.postData() && !multipart ? req.postDataJSON() : null;
  const send = (data, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) });
  if (p === '/auth/login') {
    currentUser = users.find(u => u.name === body.identifier || u.phone === body.identifier) || users[2];
    return send({ token: 'test-token', user: currentUser });
  }
  if (unauthorized) return send({ error: '登录已过期' }, 401);
  if (p === '/auth/me') return send(currentUser);
  if (method === 'GET') {
    requests.push(p);
    if (failLoad && p === '/admin/users') return send({ error: '测试数据加载失败' }, 500);
    if(p==='/crm/access') {
      if(currentUser.role==='SHAREHOLDER') return send({management:false,managementRead:true,managementWrite:false,assignJobs:false,jobs:[]});
      return send({management:false,managementRead:false,managementWrite:false,assignJobs:false,jobs:assignedJobs.get(currentUser.id)||[]});
    }
    if(p.startsWith('/admin/crm/roles/')) return send(assignedJobs.get(p.split('/').at(-1))||[]);
    if(p==='/admin/operations/search') return send({items:[],total:0,page:1,today:0,week:0,actors:0});
    if(p==='/crm/staff/lin') return send({staff:currentUser.role==='SHAREHOLDER'?{...staffRecord,phone:null}:staffRecord,contracts,participation:[],summary:{total:0,responsibleCount:0,participantCount:0,completedCount:0,byKind:{}}});
    if(p==='/crm/contracts/contract-1/file') return route.fulfill({status:200,body:'%PDF-1.7',contentType:'application/octet-stream'});
    if(p==='/crm/revenue/export' || p==='/crm/staff/participation/export' || p==='/crm/store/template') {
      return route.fulfill({status:200,body:'PK-export',contentType:'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'});
    }
    if(p==='/crm/revenue/business') return send([{id:'business-1',businessNumber:'YW-BUSINESS',kind:'SALON',businessDate:'2026-10-23'}]);
    if(p==='/crm/revenue') {
      const sp = new URL(req.url()).searchParams;
      const pageNum = Number(sp.get('page') || 0);
      const size = Number(sp.get('size') || 20);
      const kw = (sp.get('keyword') || '').toLowerCase();
      const kind = sp.get('kind') || '';
      const st = sp.get('status') || '';
      const filtered = revenue.filter(r => (!kind || r.kind === kind) && (!st || r.status === st)
        && (!kw || [r.businessNumber, r.businessId, r.referenceNo, r.orderNo].some(v => String(v || '').toLowerCase().includes(kw))));
      if (pageNum > 0) {
        const start = (pageNum - 1) * size;
        return send({entries: filtered.slice(start, start + size), totals: [], total: filtered.length, page: pageNum, size, totalPages: Math.max(1, Math.ceil(filtered.length / size))});
      }
      return send({entries: filtered, totals: []});
    }
    const data = { '/admin/users': users, '/admin/highlights':highlights, '/admin/tasks':tasks, '/admin/operations':[],
      '/crm/summary/customers':(currentUser.role==='ADMIN'||currentUser.role==='SHAREHOLDER')?customers:customers.slice(0,1),
      '/crm/summary/business':business,'/crm/overview/business':businessOverview,'/crm/store/sync':storeSync,
      '/crm/staff':[staffRecord],'/crm/contracts/expiring':[] }[p];
    return data ? send(data) : send({ error: '未知请求' }, 404);
  }
  mutations.push({ p, method, body });
  if(p==='/crm/store/import-excel'&&method==='POST') {
    return send({membersCreated:2,membersUpdated:1,ordersCreated:3,ordersUpdated:0});
  }
  if(p==='/crm/store/sync'&&method==='POST') {
    storeSync.recentBatches.unshift({id:'batch-manual-002',status:'SUCCEEDED',trigger:'MANUAL',staged:false,pages:1,itemCount:4,appliedCount:4,skippedCount:0,error:null,startedAt:'2026-10-23T10:00:00+08:00',finishedAt:'2026-10-23T10:00:05+08:00'});
    return send(storeSync.recentBatches[0]);
  }
  if(p==='/crm/store/sync/batch-failed-001/retry'&&method==='POST') {
    storeSync.recentBatches[0].status='SUCCEEDED'; storeSync.recentBatches[0].error=null;
    return send(storeSync.recentBatches[0]);
  }
  if(p.startsWith('/admin/crm/roles/')&&method==='PUT') {
    assignedJobs.set(p.split('/').at(-1),body.jobs);
    return send(body.jobs);
  }
  if(p==='/crm/revenue'&&method==='POST') {
    revenue.push({...body,id:'revenue-1',kind:'SALON',businessNumber:'YW-BUSINESS'});
    return send({id:'revenue-1'});
  }
  if(p==='/crm/staff/lin/contracts'&&method==='POST') {
    contracts.push({...body,id:'contract-1',userId:'lin'});
    return send({id:'contract-1'});
  }
  if(p==='/crm/contracts/contract-1/file'&&method==='PUT') {
    uploadedContract=multipart && req.postData().includes('%PDF-1.7');
    contracts[0].fileName='合同测试.pdf';
    return send({id:'contract-1'});
  }
  if(p==='/admin/highlights'&&method==='POST') {
    if(highlights.some(h=>h.kind===body.kind&&h.audience===body.audience&&h.position===body.position)) return send({error:'该展示位置已被占用'},400);
    highlights.push({...body,id:'h'+(highlights.length+1)});return send(highlights.at(-1));
  }
  if(p.startsWith('/admin/highlights/')) {
    const index=highlights.findIndex(h=>h.id===p.split('/').at(-1));
    if(method==='DELETE') {highlights.splice(index,1);return send({ok:true});}
    Object.assign(highlights[index],body);return send(highlights[index]);
  }
  if (p === '/admin/users' && method === 'POST') {
    assert.equal(Object.hasOwn(body, 'login'), false);
    users.push({ ...body, id: 'test-member', enabled: true }); return send({...users.at(-1),temporaryPassword:'Ab2!GeneratedPass78'});
  }
  if (/\/admin\/users\/[^/]+$/.test(p) && method === 'PUT') {
    const user = users.find(user => user.id === decodeURIComponent(p.split('/').at(-1))); Object.assign(user, body); return send(user);
  }
  if (p.endsWith('/password')) return send({ message: '密码已重置' });
  return send({ error: '未实现的测试请求' }, 404);
});
const go = async name => {
  await page.locator('#navigation').getByRole('link', { name: new RegExp('^' + name) }).click();
  await page.locator('#page-title').getByText(name, { exact: true }).waitFor();
};
const close = () => page.locator('#detail-dialog').getByRole('button', { name: '关闭', exact: true }).click();
const waitReload = async () => { await page.locator('.loading-state').waitFor({ state: 'hidden' }); await page.locator('#refresh-btn:not([disabled])').waitFor(); };
const login = async name => {
  await page.locator('#login-form [name=identifier]').fill(name);
  await page.locator('#login-form [name=password]').fill(name);
  await page.getByRole('button', { name: '登录管理端' }).click();
};
try {
  await page.goto(url+'/#announcements');
  await page.locator('#login-view').waitFor({ state: 'visible' });
  await page.screenshot({ path: path.join(artifacts, 'login.png'), fullPage: true });
  await login('林予安');
  await page.locator('#login-error').getByText('当前账号未获授权访问管理端').waitFor();
  assert.equal(await page.evaluate(() => localStorage.getItem('pandora.admin.token')), null);
  await login('系统管理员'); await waitReload();
  assert.deepEqual([...new Set(requests)].sort(), ['/admin/highlights','/admin/operations','/admin/tasks','/admin/users','/crm/access','/crm/contracts/expiring']);
  assert.deepEqual(await page.locator('#navigation a').allTextContents(),['组织与账号','系统日志','十大内容','客户档案','业务记录','营收台账','员工档案','商城同步与导入']);
  assert.equal(new URL(page.url()).hash,'#users');
  assert.doesNotMatch(await page.locator('body').innerText(),/公司公告/);
  assert.equal(await page.locator('#page-title').textContent(), '组织与账号');
  await page.screenshot({ path: path.join(artifacts, 'organization.png'), fullPage: true });
  checks.push('默认进入组织与账号，支持十大内容管理');

  assert.equal(await page.locator('#filter-form button[type=submit]').count(),0);
  const query=page.locator('#filter-form [name=q]');
  await query.pressSequentially('林');
  assert.equal(await page.locator('tbody tr').count(),1);
  assert.match(await page.locator('tbody').innerText(),/林予安/);
  await query.pressSequentially('予');
  assert.equal(await query.inputValue(),'林予');
  assert.equal(await query.evaluate(el=>el===document.activeElement),true);
  await query.fill('没有这个账号');
  assert.equal(await page.locator('tbody tr').count(),0);
  await query.fill('');
  assert.equal(await page.locator('tbody tr').count(),6);
  await query.evaluate(input=>{
    input.focus(); input.dispatchEvent(new CompositionEvent('compositionstart',{bubbles:true}));
    input.value='林'; input.dispatchEvent(new InputEvent('input',{bubbles:true,isComposing:true}));
    if(document.querySelector('#filter-form [name=q]')!==input) throw new Error('Composition replaced the account search input');
    input.dispatchEvent(new CompositionEvent('compositionend',{bubbles:true,data:'林'}));
  });
  assert.equal(await page.locator('tbody tr').count(),1);
  await page.locator('#filter-form [name=role]').selectOption('EMPLOYEE');
  assert.equal(await query.inputValue(),'林');
  assert.equal(await page.locator('tbody tr').count(),1);
  await page.locator('[data-action=reset-filters]').click();
  assert.equal(await page.locator('tbody tr').count(),6);
  checks.push('组织账号输入即搜索，支持中文输入、清空、组合筛选与重置');

  await page.locator('#filter-form [name=department]').selectOption('产品设计部');
  assert.equal(await page.locator('tbody tr').count(), 2);
  await page.locator('#filter-form [name=department]').selectOption('');
  await page.getByRole('button', { name: '添加成员', exact: true }).click();
  const gender = page.locator('#user-form [name=gender]');
  assert.deepEqual(await gender.locator('option').allTextContents(), ['未填写','男','女']);
  await page.locator('#user-form [name=name]').fill('测试成员');
  assert.equal(await page.locator('#user-form [name=login]').count(), 0);
  await page.locator('#user-form [name=phone]').fill('13800138001');
  await page.locator('#user-form [name=gender]').selectOption('女');
  await page.locator('#user-form [name=idNumber]').fill('11010119900101001X');
  await page.locator('#user-form [name=department]').fill('研发部');
  await page.getByRole('button', { name: '创建成员', exact: true }).click();
  await page.locator('#temporary-password').waitFor();
  assert.equal(await page.locator('#temporary-password').inputValue(), 'Ab2!GeneratedPass78');
  assert.equal(users.at(-1).gender,'女'); assert.equal(users.at(-1).phone,'13800138001');
  await page.getByRole('button', { name: '已保存密码', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();
  await page.locator('#temporary-password').waitFor({ state: 'detached' });
  assert.equal(await page.locator('#temporary-password').count(),0);
  await page.locator('[data-action=edit-user][data-id=test-member]').click();
  assert.deepEqual(await gender.locator('option').allTextContents(), ['未填写','男','女']);
  assert.equal(await gender.inputValue(), '女');
  await page.locator('#user-form [name=enabled]').uncheck();
  await page.getByRole('button', { name: '保存修改', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();
  assert.equal(users.at(-1).enabled, false);

  const legacyMember = users.find(user => user.id === 'zhou');
  await page.locator('[data-action=edit-user][data-id=zhou]').click();
  assert.deepEqual(await gender.locator('option').allTextContents(), ['保留原值','男','女']);
  await page.getByRole('button', { name: '保存修改', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();
  assert.equal(legacyMember.gender, '其他');
  await page.locator('[data-action=edit-user][data-id=zhou]').click();
  await gender.selectOption('男');
  await page.getByRole('button', { name: '保存修改', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();
  assert.equal(legacyMember.gender, '男');
  checks.push('性别只提供男、女，已有其他值可保留或改选');

  await page.locator('[data-action=reset-password][data-id=lin]').click();
  await page.locator('#password-form [name=password]').fill('new-password-123');
  await page.locator('#password-form [name=confirmPassword]').fill('wrong-password');
  await page.getByRole('button', { name: '确认重置密码', exact: true }).click();
  await page.locator('#form-error').getByText('两次输入的密码不一致').waitFor();
  await page.locator('#password-form [name=confirmPassword]').fill('new-password-123');
  await page.getByRole('button', { name: '确认重置密码', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();
  assert.equal(mutations.at(-1).body.password, 'new-password-123');
  checks.push('组织成员筛选、账号创建停用与密码重置');

  await page.evaluate(()=>{location.hash='announcements';});
  await page.waitForURL('**/#users');
  assert.equal(await page.locator('#page-title').textContent(),'组织与账号');
  assert.equal(requests.some(p=>p.includes('announcements')),false);
  checks.push('公司公告栏目已移除，旧链接回到组织与账号，管理端不请求公告数据');

  await go('十大内容');
  assert.equal(await page.getByText('个人事项',{exact:true}).count(),0);
  for(const [kind,title] of [['company','公司年度重点'],['dispatch','重点派发任务']]) {
    await page.getByRole('button',{name:'录入十大内容',exact:true}).click();
    await page.locator('#highlight-form [name=kind]').selectOption(kind);
    if(kind==='dispatch') {
      await page.locator('#highlight-form [name=taskId]').selectOption('task-1');
      assert.equal(await page.locator('#highlight-form [name=title]').inputValue(),tasks[0].title);
    }
    await page.locator('#highlight-form [name=title]').fill(title);
    await page.locator('#highlight-form [name=content]').fill('具体事务与详细工作安排');
    await page.getByRole('button',{name:'保存内容',exact:true}).click();
    await page.locator('#detail-dialog').waitFor({state:'hidden'});await waitReload();
    assert.equal(highlights.at(-1).kind,kind);
  }
  assert.equal(await page.locator('.slot-board').count(),2);
  assert.equal(await page.locator('.slot-card').count(),20);
  assert.equal(await page.locator('.slot-card:not(.is-empty)').count(),2);
  await page.locator('[data-action=edit-highlight][data-id=h1]').click();
  await page.locator('#highlight-form [name=position]').selectOption('3');
  await page.locator('#highlight-form [name=content]').fill('已修改的公司事务详情');
  await page.getByRole('button',{name:'保存修改',exact:true}).click();
  await page.locator('#detail-dialog').waitFor({state:'hidden'});await waitReload();
  assert.equal(highlights[0].position,3);
  await page.locator('[data-action=toggle-highlight][data-id=h1]').click();await waitReload();
  assert.equal(highlights[0].enabled,false);
  await page.locator('[data-action=toggle-highlight][data-id=h1]').click();await waitReload();
  await page.locator('[data-action=highlight-detail][data-id=h1]').click();
  await page.locator('#dialog-content').getByText('已修改的公司事务详情',{exact:true}).waitFor();await close();
  await page.screenshot({path:path.join(artifacts,'highlights.png'),fullPage:true});
  await page.locator('[data-action=delete-highlight][data-id=h1]').click();
  await page.locator('#confirm-submit').click();await waitReload();assert.equal(highlights.length,1);
  checks.push('两类十大内容录入、关联任务、位置调整、详情、发布停用和删除；个人事项已下线');

  await go('组织与账号');
  await page.locator('[data-action=crm-roles][data-id=lin]').click();
  await page.locator('#crm-form [name=OPERATIONS]').check();
  await page.locator('#crm-form').getByRole('button',{name:'保存',exact:true}).click();
  await waitReload();
  assert.deepEqual(assignedJobs.get('lin'),['OPERATIONS']);
  await go('客户档案'); await waitReload();
  await page.locator('tbody').getByText('customer-1',{exact:true}).waitFor();
  assert.deepEqual(await page.locator('thead th').allTextContents(),['客户编号','类型','归属状态']);
  assert.equal(await page.getByRole('button',{name:/添加客户|导入商城/}).count(),0);
  await go('业务记录'); await waitReload();
  assert.equal(await page.locator('.crm-overview-card').count(),6);
  assert.deepEqual(await page.locator('thead th').allTextContents(),['业务编号','客户编号','类型','日期','状态','商城脱敏明细']);
  assert.equal(await page.getByRole('button',{name:'登记业务',exact:true}).count(),0);
  await page.locator('[data-action=crm-store-order-detail][data-id=business-2]').click();
  await page.locator('#dialog-content').getByText('ORD-WEB-001',{exact:true}).waitFor();
  await page.locator('#dialog-content').getByText('SF88001122',{exact:true}).waitFor();
  assert.doesNotMatch(await page.locator('#dialog-content dl').innerText(),/收货人|手机号|收货地址/);
  await close();
  await go('商城同步与导入'); await waitReload();
  await page.locator('#crm-store-upload [name=file]').setInputFiles({name:'mall.csv',mimeType:'text/csv',buffer:Buffer.from('序号,用户名称\n')});
  await page.getByRole('button',{name:'上传并脱敏导入',exact:true}).click();
  await page.locator('#crm-store-import-result').getByText(/新增会员 2 条.*新增订单 3 条/).waitFor();
  await page.locator('#crm-store-upload [name=file]').setInputFiles({name:'mall.xlsx',mimeType:'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',buffer:Buffer.from('PK sample')});
  await page.getByRole('button',{name:'上传并脱敏导入',exact:true}).click();
  await page.locator('#crm-store-import-result').getByText(/新增会员 2 条.*新增订单 3 条/).waitFor();
  await page.getByRole('button',{name:'立即同步线上商城',exact:true}).click(); await waitReload();
  await page.locator('[data-action=logout]').click(); await login('张股东'); await waitReload();
  assert.deepEqual(await page.locator('#navigation a').allTextContents(),['客户档案','业务记录','营收台账','员工档案','商城同步与导入']);
  await go('营收台账'); await waitReload();
  assert.equal(await page.getByRole('button',{name:'登记营收',exact:true}).count(),0);
  await go('商城同步与导入'); await waitReload();
  assert.equal(await page.getByRole('button',{name:'立即同步线上商城',exact:true}).count(),0);
  await page.locator('[data-action=logout]').click(); await login('林予安'); await waitReload();
  assert.deepEqual(await page.locator('#navigation a').allTextContents(),['客户档案','业务记录']);
  await page.locator('tbody').getByText('customer-1',{exact:true}).waitFor();
  assert.equal(await page.locator('tbody').getByText('customer-2',{exact:true}).count(),0);
  await page.locator('[data-action=logout]').click(); await login('系统管理员'); await waitReload();
  checks.push('Web 客户和业务只展示规定的摘要字段，运营只显示授权客户');

  await go('营收台账'); await waitReload();
  await page.getByRole('button',{name:'登记营收',exact:true}).click();
  await page.locator('#crm-form [name=businessId]').selectOption('business-1');
  await page.locator('#crm-form [name=amount]').fill('128.50');
  await page.locator('#crm-form [name=status]').selectOption('RECEIVED');
  await page.locator('#crm-form [name=referenceNo]').fill('BANK-2026-001');
  await page.locator('#crm-form').getByRole('button',{name:'保存',exact:true}).click();
  await page.locator('tbody').getByText('YW-BUSINESS',{exact:true}).waitFor();
  await page.locator('tbody').getByText('BANK-2026-001',{exact:true}).waitFor();
  await page.locator('#crm-revenue-range [name=from]').fill('2026-10-20');
  await page.getByRole('button',{name:'查询时段',exact:true}).click();
  await waitReload();
  assert.equal(await page.locator('#crm-revenue-range [name=from]').inputValue(),'2026-10-20');
  await page.locator('#filter-form [name=status]').selectOption('REFUNDED');
  await waitReload();
  assert.equal(await page.locator('tbody tr').count(), 0);
  await page.locator('[data-action=reset-filters]').click();
  await waitReload();
  await page.locator('tbody').getByText('BANK-2026-001',{exact:true}).waitFor();

  await go('员工档案'); await waitReload();
  await page.locator('tbody').getByText('未登记',{exact:true}).waitFor();
  await page.locator('tbody').getByText('业务运营',{exact:true}).waitFor();
  await page.locator('[data-action=crm-staff][data-id=lin]').click();
  await page.getByRole('button',{name:'登记合同',exact:true}).click();
  await page.locator('#crm-form [name=title]').fill('劳动合同测试');
  await page.locator('#crm-form [name=startsOn]').fill('2026-11-01');
  await page.locator('#crm-form [name=endsOn]').fill('2026-11-16');
  await page.locator('#crm-form').getByRole('button',{name:'保存',exact:true}).click();
  await page.getByRole('row').filter({hasText:'劳动合同测试'}).getByText('尚未生效',{exact:true}).waitFor();
  await page.getByRole('button',{name:'上传 PDF',exact:true}).click();
  await page.locator('#crm-form [name=file]').setInputFiles({name:'合同测试.pdf',mimeType:'application/pdf',buffer:Buffer.from('%PDF-1.7')});
  await page.locator('#crm-form').getByRole('button',{name:'保存',exact:true}).click();
  const downloadButton=page.getByRole('button',{name:'下载 PDF',exact:true});
  await downloadButton.waitFor();
  assert.equal(uploadedContract,true);
  const [download]=await Promise.all([page.waitForEvent('download'),downloadButton.click()]);
  assert.equal(download.suggestedFilename(),'合同测试.pdf');
  await close();

  await go('组织与账号'); await waitReload();
  assert.equal(await page.locator('main').count(), 1, 'Web admin page must expose exactly one <main> landmark');
  checks.push('营收业务短编号、日期筛选、合同状态、CRM 岗位与合同 PDF 上传下载');

  failLoad = true; await page.getByRole('button', { name: '刷新', exact: true }).click();
  await page.getByText('数据加载失败', { exact: true }).waitFor();
  failLoad = false; await page.getByRole('button', { name: '重新加载', exact: true }).click(); await waitReload();
  await page.locator('[data-action=logout]').click(); await login('许文清'); await waitReload();
  await go('组织与账号');
  assert.equal(await page.getByRole('button', { name: '添加成员', exact: true }).count(), 0);
  assert.equal(await page.locator('[data-action=edit-user]').count(), 0);
  await page.setViewportSize({ width: 390, height: 844 });
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await page.waitForTimeout(250);
  assert.equal(await page.evaluate(() => document.querySelector('#sidebar').getBoundingClientRect().right <= 0), true);
  await page.screenshot({ path: path.join(artifacts, 'mobile-organization.png'), fullPage: true });
  await page.locator('[data-action=menu]').click();
  assert.equal(await page.locator('#app-view').evaluate(el => el.classList.contains('menu-open')), true);
  await go('系统日志');
  assert.equal(await page.locator('#app-view').evaluate(el => el.classList.contains('menu-open')), false);
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await page.locator('[data-action=menu]').click();await go('十大内容');
  await page.waitForFunction(()=>document.querySelector('#sidebar').getBoundingClientRect().right<=0);
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await page.screenshot({path:path.join(artifacts,'mobile-highlights.png'),fullPage:true});
  unauthorized = true; await page.getByRole('button', { name: '刷新', exact: true }).click();
  await page.locator('#login-view').waitFor({ state: 'visible' });
  checks.push('加载失败重试、创始人只读权限、移动布局与登录失效');
  assert.deepEqual(errors, []);
  console.log(JSON.stringify({ passed: checks, screenshots: artifacts }, null, 2));
} catch (error) {
  await page.screenshot({ path: path.join(artifacts, 'failure.png'), fullPage: true });
  console.error('Completed checks:', checks);
  throw error;
} finally {
  await browser.close(); await new Promise(resolve => server.close(resolve));
}
