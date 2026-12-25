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
  { id: 'manager', name: '沈知夏', role: 'DEPT_MANAGER', department: '产品设计部', enabled: true },
  { id: 'lin', name: '林予安', role: 'EMPLOYEE', department: '产品设计部', enabled: true },
  { id: 'zhou', name: '周一鸣', phone: '13800138002', gender: '其他', role: 'TEAM_LEAD', department: '产品设计部', enabled: true },
  { id: 'chen', name: '陈嘉宁', role: 'EMPLOYEE', department: '市场运营部', enabled: false },
  { id: 'shareholder', name: '张股东', role: 'SHAREHOLDER', department: '董事会', enabled: true },
  { id: 'partnerPlain', name: '王合伙人', role: 'PARTNER', department: '运营一部', enabled: true },
  { id: 'partnerFin', name: '李合伙人', role: 'PARTNER', department: '渠道合作部', enabled: true }
];

const staffList = users.map(u => ({
  id: u.id, name: u.name, role: u.role, department: u.department,
  positionName: u.role === 'PARTNER' ? '战略合伙人' : '成员',
  hiredOn: '2024-03-01', phone: u.phone || '13900139000', gender: u.gender || '女',
  idNumber: '11010119900101001X', enabled: u.enabled,
  contractStatus: u.id === 'lin' ? 'MISSING' : 'ACTIVE',
  missingContractPdf: u.id === 'lin',
  jobs: []
}));

const highlights = [];
const customers = [
  { id: 'customer-1', type: 'PERSON', tier: 'VIP', department: '产品设计部', assigned: true },
  { id: 'customer-2', type: 'COMPANY', tier: 'NORMAL', department: '渠道合作部', assigned: false }
];
const serviceItems = [
  { id: 'biz-salon-1', itemNumber: 'SX-SALON1', customerId: 'customer-1', kind: 'SALON', status: 'COMPLETED', businessDate: '2026-10-23', department: '产品设计部', title: '会员线下沙龙' }
];
const mallOrders = [
  {
    id: 'business-2', itemNumber: 'SX-MALL2', customerId: 'customer-1', kind: 'MALL_ORDER', status: 'COMPLETED',
    businessDate: '2026-10-23', department: '产品设计部', title: '限定联名礼盒 x1',
    storeOrder: {
      businessId: 'business-2', orderNo: 'ORD-WEB-001', tradeNo: 'TR-WEB-001',
      expressCompany: '顺丰速运', trackingNo: 'SF88001122', productInfo: '限定联名礼盒 x1',
      orderAmount: 299.00, paidAmount: 249.00, orderStatusRaw: '已完成', paymentStatusRaw: '已支付',
      orderedAt: '2026-10-23T10:15:00'
    }
  }
];
const serviceOverview = [
  { kind: 'TICKETING', total: 0, planned: 0, inProgress: 0, completed: 0, cancelled: 0 },
  { kind: 'PRIVATE_BANQUET', total: 0, planned: 0, inProgress: 0, completed: 0, cancelled: 0 },
  { kind: 'BUSINESS_VISIT', total: 0, planned: 0, inProgress: 0, completed: 0, cancelled: 0 },
  { kind: 'SALON', total: 1, planned: 0, inProgress: 0, completed: 1, cancelled: 0 },
  { kind: 'MEMBER_SERVICE', total: 0, planned: 0, inProgress: 0, completed: 0, cancelled: 0 },
  { kind: 'OTHER', total: 0, planned: 0, inProgress: 0, completed: 0, cancelled: 0 }
];
const memberMetrics = {
  memberCount: 1, totalActivityCount: 9, totalMissedPrizeCount: 2, totalSavedAmount: 360.00,
  page: { items: [{ customerId: 'customer-1', customerType: 'PERSON', department: '产品设计部', customerTier: 'VIP', membershipTier: '年度金卡', endsOn: '2026-12-31', active: true, activityCount: 9, missedPrizeCount: 2, savedAmount: 360.00 }], total: 1, page: 1, size: 10, totalPages: 1 }
};
const storeSync = {
  enabled: true, endpointConfigured: true, running: false,
  recentBatches: [{ id: 'batch-failed-001', status: 'FAILED', trigger: 'SCHEDULED', staged: false, pages: 1, itemCount: 2, appliedCount: 0, skippedCount: 0, error: '同步未完成，请检查商城配置或稍后重试', startedAt: '2026-10-23T09:00:00+08:00', finishedAt: '2026-10-23T09:01:00+08:00' }]
};
const assignedGrants = new Map();
let grantDelta;
const customerGrants = new Map([['customer-1', [{ id: 'lin', name: '林予安', department: '产品设计部' }]]]);
const revenue = [], contracts = [], logQueries = [], staffExportQueries = [], revenueExportQueries = [], handovers = [], offboards = [];
const revenueWriteKeys = [], revenueReceipts = new Map();
let dropRevenueResponse = false;
let uploadedContract = false, currentUser = users[0], failLoad = false, unauthorized = false;
const tasks = [{ id: 'task-1', title: '客户方案评审', detail: '确认方案与验收标准', dueAt: '2026-10-27T15:00', owners: ['lin'], ownerNames: ['林予安'] }];

const accessFor = u => {
  if (u.role === 'FOUNDER') {
    return {
      managementWrite: true, managementRead: true, canManagePermissions: true, canDelegateDepartment: false,
      canHandover: true, canSeeLotteryMetrics: true, canSeeRebateAmount: true, canOnboard: true,
      permissions: ['CUSTOMER_MANAGE', 'CONFIDENTIAL_CUSTOMER_VIEW', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW', 'MALL_IMPORT', 'REBATE_AMOUNT_VIEW', 'FINANCE_VIEW', 'FINANCE_MANAGE', 'HR_ONBOARDING', 'LOTTERY_METRICS_VIEW'],
      scopes: { CUSTOMER_MANAGE: 'ALL' }, role: 'FOUNDER', department: u.department
    };
  }
  if (u.role === 'ADMIN') {
    return {
      managementWrite: true, managementRead: true, canManagePermissions: true, canDelegateDepartment: false,
      canHandover: true, canSeeLotteryMetrics: false, canSeeRebateAmount: true, canOnboard: true,
      permissions: ['CUSTOMER_MANAGE', 'CONFIDENTIAL_CUSTOMER_VIEW', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW', 'MALL_IMPORT', 'REBATE_AMOUNT_VIEW', 'FINANCE_VIEW', 'FINANCE_MANAGE', 'HR_ONBOARDING'],
      scopes: { CUSTOMER_MANAGE: 'ALL' }, role: 'ADMIN', department: u.department
    };
  }
  if (u.role === 'SHAREHOLDER') {
    return {
      managementWrite: false, managementRead: true, canManagePermissions: false, canDelegateDepartment: false,
      canHandover: false, canSeeLotteryMetrics: false, canSeeRebateAmount: true, canOnboard: false,
      permissions: [], scopes: {}, role: 'SHAREHOLDER', department: u.department
    };
  }
  if (u.role === 'DEPT_MANAGER') {
    const g = assignedGrants.get(u.id) || [
      { permission: 'CUSTOMER_MANAGE', dataScope: 'DEPARTMENT' },
      { permission: 'SERVICE_ITEM_MANAGE', dataScope: 'DEPARTMENT' }
    ];
    return {
      managementWrite: false, managementRead: false, canManagePermissions: true, canDelegateDepartment: true,
      canHandover: true, canSeeLotteryMetrics: false, canSeeRebateAmount: false, canOnboard: false,
      permissions: g.map(x => x.permission), scopes: Object.fromEntries(g.map(x => [x.permission, x.dataScope])),
      role: 'DEPT_MANAGER', department: u.department
    };
  }
  const g = assignedGrants.get(u.id) || [];
  const perms = g.map(x => x.permission);
  return {
    managementWrite: false, managementRead: false, canManagePermissions: false, canDelegateDepartment: false,
    canHandover: false, canSeeLotteryMetrics: false,
    canSeeRebateAmount: perms.some(p => ['REBATE_AMOUNT_VIEW', 'FINANCE_VIEW', 'FINANCE_MANAGE'].includes(p)),
    canOnboard: perms.includes('HR_ONBOARDING'),
    permissions: perms, scopes: Object.fromEntries(g.map(x => [x.permission, x.dataScope])),
    role: u.role, department: u.department
  };
};

await page.route('**/api/**', async route => {
  const req = route.request(), p = new URL(req.url()).pathname.slice(4), method = req.method();
  const multipart = req.headers()['content-type']?.startsWith('multipart/form-data');
  const body = req.postData() && !multipart ? req.postDataJSON() : null;
  const send = (data, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) });

  if (p === '/auth/login') {
    currentUser = users.find(u => u.name === body.identifier || u.phone === body.identifier) || users[3];
    return send({ token: 'test-token', user: currentUser });
  }
  if (unauthorized) return send({ error: '登录已过期' }, 401);
  if (p === '/auth/me') return send(currentUser);

  if (p.endsWith('/offboard') && method === 'GET') return send({tasks:2,items:1,pending:0,contracts:1});
  if (method === 'GET') {
    requests.push(p);
    if (failLoad && p === '/crm/staff') return send({ error: '测试数据加载失败' }, 500);
    if (p === '/crm/access') return send(accessFor(currentUser));
    if (p === '/crm/permissions/meta') {
      const globalMgr = ['ADMIN', 'FOUNDER'].includes(currentUser.role);
      const perms = ['CUSTOMER_MANAGE', 'CONFIDENTIAL_CUSTOMER_VIEW', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW', 'MALL_IMPORT', 'REBATE_AMOUNT_VIEW', 'FINANCE_VIEW', 'FINANCE_MANAGE', 'HR_ONBOARDING'];
      if (currentUser.role === 'FOUNDER') perms.push('LOTTERY_METRICS_VIEW');
      return send({
        templates: [
          { code: 'OPS_BASIC', label: '一线客户与事项经办包', description: '基础跟进', grants: [{ permission: 'CUSTOMER_MANAGE', dataScope: 'ASSIGNED' }, { permission: 'SERVICE_ITEM_MANAGE', dataScope: 'ASSIGNED' }] }
        ],
        assignablePermissions: globalMgr ? perms : ['CUSTOMER_MANAGE', 'SERVICE_ITEM_MANAGE'],
        assignableScopes: globalMgr ? ['ALL', 'DEPARTMENT', 'ASSIGNED'] : ['DEPARTMENT', 'ASSIGNED'],
        globalManager: globalMgr, departmentManager: currentUser.role === 'DEPT_MANAGER',
        manageableUsers: globalMgr ? users.filter(u => !['ADMIN', 'FOUNDER', 'SHAREHOLDER'].includes(u.role))
          : users.filter(u => u.department === currentUser.department && ['EMPLOYEE', 'TEAM_LEAD'].includes(u.role))
      });
    }
    if (p.startsWith('/crm/permissions/customers/') && p.endsWith('/grants')) {
      const cid = p.split('/')[4];
      return send(customerGrants.get(cid) || []);
    }
    if (p.startsWith('/crm/permissions/')) {
      const uid = decodeURIComponent(p.split('/').at(-1));
      const u = users.find(x => x.id === uid) || users[3];
      return send({ userId: u.id, name: u.name, department: u.department, role: u.role, enabled: u.enabled, grants: assignedGrants.get(u.id) || [], customerIds: ["before", "other-page"] });
    }
    if (p === '/admin/operations/search') {
      logQueries.push(new URL(req.url()).searchParams.getAll('actions'));
      return send({ items: [], total: 0, page: 1, today: 0, week: 0, actors: 0 });
    }
    if (p === '/crm/overview/member-metrics') return send(memberMetrics);
    if (p === '/crm/staff/lin') {
      const st = staffList.find(s => s.id === 'lin');
      return send({
        staff: currentUser.role === 'SHAREHOLDER' ? { ...st, phone: null, idNumber: null } : st,
        contracts, participation: [], summary: { total: 0, responsibleCount: 0, participantCount: 0, completedCount: 0, byKind: {} }
      });
    }
    if (p === '/crm/contracts/contract-1/file') return route.fulfill({ status: 200, body: '%PDF-1.7', contentType: 'application/octet-stream' });
    if (p === '/crm/staff/participation/export') {
      staffExportQueries.push(Object.fromEntries(new URL(req.url()).searchParams));
      return route.fulfill({ status: 200, body: 'PK-export', contentType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' });
    }
    if (p === '/crm/revenue/export' || p === '/crm/store/template') {
      if (p === '/crm/revenue/export') revenueExportQueries.push(Object.fromEntries(new URL(req.url()).searchParams));
      return route.fulfill({ status: 200, body: 'PK-export', contentType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' });
    }
    if (p === '/crm/revenue/business') return send([{ id: 'biz-salon-1', businessNumber: 'SX-SALON1', kind: 'SALON', businessDate: '2026-10-23' }]);
    if (p === '/crm/revenue') {
      const sp = new URL(req.url()).searchParams;
      const st = sp.get('status') || '';
      const srcType = sp.get('sourceType') || '';
      const filtered = revenue.filter(r => (!st || r.status === st) && (!srcType || r.sourceType === srcType));
      return send({ entries: filtered, totals: [], total: filtered.length, page: 1, size: 20, totalPages: 1 });
    }
    if (p === '/crm/summary/customers') {
      const sp = new URL(req.url()).searchParams;
      if (sp.get('size') === '30') {
        const page = Number(sp.get('page'));
        return send({ items: [{ id: page === 1 ? 'before' : 'after', type: 'PERSON' }], total: 31, page, size: 30, totalPages: 2 });
      }
      const list = (['ADMIN', 'FOUNDER', 'SHAREHOLDER'].includes(currentUser.role)) ? customers : customers.slice(0, 1);
      return send({ items: list, total: list.length, page: 1, size: 20, totalPages: 1 });
    }
    if (p === '/crm/summary/service-items') return send({ items: serviceItems, total: serviceItems.length, page: 1, size: 20, totalPages: 1 });
    if (p === '/crm/overview/service-items') return send(serviceOverview);
    if (p === '/crm/summary/mall-orders') {
      const visible = accessFor(currentUser).canSeeRebateAmount ? mallOrders : mallOrders.map(m => ({
        ...m, storeOrder: { ...m.storeOrder, orderAmount: null, paidAmount: null, paymentStatusRaw: null }
      }));
      return send({ items: visible, total: visible.length, page: 1, size: 20, totalPages: 1 });
    }
    const data = { '/admin/users': users, '/admin/highlights': highlights, '/admin/tasks': tasks, '/admin/operations': [], '/crm/store/sync': storeSync, '/crm/staff': staffList, '/crm/contracts/expiring': [] }[p];
    return data ? send(data) : send({ error: '未知请求 ' + p }, 404);
  }

  mutations.push({ p, method, body });

  if (p === '/hr/onboarding/preview') return send({name:'测试新合伙人',gender:'女',phone:'13800138099'});
  if (p === '/hr/onboarding' && method === 'POST') {
    const newId = 'onboard-' + (users.length + 1);
    const u = { id: newId, name: '测试新合伙人', role: 'PARTNER', department: '研发部', phone: '13800138099', gender: '女', enabled: true };
    users.push(u);
    staffList.push({ ...u, positionName: '运营合伙人', hiredOn: '2026-10-23', contractStatus: 'INDEFINITE', missingContractPdf: false, jobs: [] });
    return send({ userId: newId, name: u.name, phone: u.phone, department: u.department, role: u.role, contractId: 'c-onboard-1', temporaryPassword: 'Ab2!GeneratedPass78' });
  }
  if (/\/hr\/users\/[^/]+$/.test(p) && method === 'PUT') {
    const uid = decodeURIComponent(p.split('/').at(-1));
    const u = users.find(x => x.id === uid);
    Object.assign(u, body);
    const s = staffList.find(x => x.id === uid);
    if (s) Object.assign(s, body);
    return send(u);
  }
  if (/\/hr\/users\/[^/]+\/offboard$/.test(p) && method === 'POST') {
    const uid = p.split('/')[3];
    const u = users.find(x => x.id === uid);
    if (u) u.enabled = false;
    const s = staffList.find(x => x.id === uid);
    if (s) s.enabled = false;
    offboards.push({ uid, body });
    return send({ transferredPermissions: 1, transferredCustomers: 0, cascadedRevocations: 0 });
  }
  if (p.startsWith('/crm/permissions/customers/') && p.endsWith('/grants') && method === 'PUT') {
    const cid = p.split('/')[4];
    const list = (body.userIds || []).map(uid => { const u = users.find(x => x.id === uid); return { id: uid, name: u?.name || uid, department: u?.department || '' }; });
    customerGrants.set(cid, list);
    return send(list);
  }
  if (p === '/crm/permissions/handover' && method === 'POST') {
    handovers.push(body);
    return send({ transferredPermissions: 1, transferredCustomers: 1, cascadedRevocations: 0 });
  }
  if (p.startsWith('/crm/permissions/') && method === 'PUT') {
    const uid = decodeURIComponent(p.split('/').at(-1));
    assert.equal(body.customerIds, undefined, 'permission form must not replace customer assignments');
    grantDelta = body;
    assignedGrants.set(uid, body.grants || []);
    return send({ userId: uid, grants: body.grants || [], customerIds: body.customerIds || [] });
  }
  if (p === '/crm/store/import-excel' && method === 'POST') return send({ membersCreated: 2, membersUpdated: 1, ordersCreated: 3, ordersUpdated: 0 });
  if (p === '/crm/store/sync' && method === 'POST') {
    storeSync.recentBatches.unshift({ id: 'batch-manual-002', status: 'SUCCEEDED', trigger: 'MANUAL', staged: false, pages: 1, itemCount: 4, appliedCount: 4, skippedCount: 0, error: null, startedAt: '2026-10-23T10:00:00+08:00', finishedAt: '2026-10-23T10:00:05+08:00' });
    return send(storeSync.recentBatches[0]);
  }
  if (p === '/crm/revenue/mall/confirm-refund' && method === 'POST') {
    Object.assign(revenue[1], {confirmedRefund:Number(body.amount), status:'PARTIAL'});
    return send({});
  }
  if (p === '/crm/revenue' && method === 'POST') {
    const key = req.headers()['x-pandora-write-key'];
    revenueWriteKeys.push(key);
    if (revenueReceipts.has(key)) return send({ id: revenueReceipts.get(key) });
    const num = body.sourceType === 'MEMBERSHIP_FEE' ? '会费收款' : 'SX-SALON1';
    revenue.push({ ...body, id: 'revenue-' + (revenue.length + 1), kind: body.sourceType === 'SERVICE_ITEM' ? 'SALON' : null, businessNumber: num });
    const { id } = revenue.at(-1);
    if (key) revenueReceipts.set(key, id);
    if (dropRevenueResponse) {
      dropRevenueResponse = false;
      return route.abort('connectionreset');
    }
    return send({ id });
  }
  if (p === '/crm/staff/lin/contracts' && method === 'POST') {
    contracts.push({ ...body, id: 'contract-1', userId: 'lin', status: body.indefinite ? 'INDEFINITE' : 'PENDING' });
    return send({ id: 'contract-1' });
  }
  if (p === '/crm/contracts/contract-1/file' && method === 'PUT') {
    uploadedContract = multipart && req.postData().includes('%PDF-1.7');
    contracts[0].fileName = '合同测试.pdf';
    return send({ id: 'contract-1' });
  }
  if (p === '/admin/highlights' && method === 'POST') {
    highlights.push({ ...body, id: 'h' + (highlights.length + 1) });
    return send(highlights.at(-1));
  }
  if (p.startsWith('/admin/highlights/')) {
    const idx = highlights.findIndex(h => h.id === p.split('/').at(-1));
    if (method === 'DELETE') { highlights.splice(idx, 1); return send({ ok: true }); }
    Object.assign(highlights[idx], body);
    return send(highlights[idx]);
  }
  if (p.endsWith('/password')) return send({ message: '密码已重置' });
  return send({ error: '未实现的测试请求 ' + p }, 404);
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
  await page.goto(url + '/#announcements');
  await page.locator('#login-view').waitFor({ state: 'visible' });
  await page.screenshot({ path: path.join(artifacts, 'login.png'), fullPage: true });
  await login('林予安');
  await page.locator('#login-error').getByText('当前账号未获授权访问管理端').waitFor();
  assert.equal(await page.evaluate(() => localStorage.getItem('pandora.admin.token')), null);

  // Admin lands on merged 人事与账号 (#staff) with 8 split navigation items
  await login('系统管理员'); await waitReload();
  assert.deepEqual(await page.locator('#navigation a').allTextContents(), ['人事与账号', '客户档案', '事项登记', '商城订单', '营收台账', '商城同步与导入', '系统日志', '十大内容']);
  assert.equal(new URL(page.url()).hash, '#staff');
  assert.doesNotMatch(await page.locator('body').innerText(), /公司公告/);
  assert.equal(await page.locator('#page-title').textContent(), '人事与账号');
  await page.screenshot({ path: path.join(artifacts, 'organization.png'), fullPage: true });
  checks.push('默认进入合并后的人事与账号，导航与去业务化拆分完整');

  // Filter / IME composition on 人事与账号
  const query = page.locator('#filter-form [name=q]');
  await query.pressSequentially('林');
  assert.equal(await page.locator('tbody tr').count(), 1);
  assert.equal(await query.evaluate(el => el === document.activeElement), true);
  await page.locator('[data-action=reset-filters]').click();
  assert.equal(await page.locator('tbody tr').count(), 9);
  await page.locator('#filter-form [name=department]').selectOption('产品设计部');
  assert.equal(await page.locator('tbody tr').count(), 3);
  await page.locator('[data-action=reset-filters]').click();

  // Atomic onboarding with indefinite contract + mandatory PDF
  await page.getByRole('button', { name: '办理入职建号', exact: true }).click();
  await page.locator('#crm-onboard-form [name=contractFile]').setInputFiles({ name: '合伙协议.pdf', mimeType: 'application/pdf', buffer: Buffer.from('%PDF-1.7') });
  await page.locator('#crm-onboard-form [name=name]').waitFor();
  for (const [key,v] of Object.entries({name:'测试新合伙人',gender:'女',phone:'13800138099'}))
    assert.equal(await page.locator('#crm-onboard-form [name='+key+']').inputValue(),v);
  await page.locator('#crm-onboard-form [name=idNumber]').fill('000000199001010001');
  await page.locator('#crm-onboard-form [name=contractFile]').setInputFiles({ name: '更换.pdf', mimeType: 'application/pdf', buffer: Buffer.from('%PDF-1.7') });
  await page.locator('#crm-onboard-form [name=idNumber]').waitFor();
  assert.equal(await page.locator('#crm-onboard-form [name=idNumber]').inputValue(), '');
  await page.locator('#crm-onboard-form [name=idNumber]').fill('11010119900101001X');
  await page.locator('#crm-onboard-form [name=department]').fill('研发部');
  await page.locator('#crm-onboard-form [name=role]').selectOption('PARTNER');
  await page.locator('#crm-onboard-form [name=positionName]').fill('运营合伙人');
  await page.locator('#crm-onboard-form [name=hiredOn]').fill('2026-10-23');
  await page.locator('#crm-onboard-form [name=contractType]').selectOption('PARTNER');
  await page.locator('#crm-onboard-form [name=contractTitle]').fill('合伙合作协议');
  await page.locator('#crm-onboard-form [name=startsOn]').fill('2026-10-23');
  await page.locator('#crm-onboard-form [name=indefinite]').check();
  assert.equal(await page.locator('#crm-onboard-form [name=endsOn]').isDisabled(), true);

  await page.getByRole('button', { name: '确认入职建号', exact: true }).click();
  await page.locator('#temporary-password').waitFor();
  assert.equal(await page.locator('#temporary-password').inputValue(), 'Ab2!GeneratedPass78');
  await page.getByRole('button', { name: '已保存密码', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();

  // Offboard member handover modal (non-blocking)
  await page.locator('[data-action=crm-offboard][data-id=onboard-10]').click();
  await page.locator('#crm-offboard-form [name=archiveActiveContracts]').check();
  await page.getByRole('button', { name: '确认办理离职', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();
  assert.equal(offboards.length, 1);

  // Edit legacy member (preserve '其他' gender, then update to '男')
  const legacyMember = users.find(u => u.id === 'zhou');
  await page.locator('[data-action=crm-edit-member][data-id=zhou]').click();
  const genderSel = page.locator('#crm-member-form [name=gender]');
  assert.deepEqual(await genderSel.locator('option').allTextContents(), ['保留原值', '男', '女']);
  await page.getByRole('button', { name: '保存修改', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();
  assert.equal(legacyMember.gender, '其他');
  await page.locator('[data-action=crm-edit-member][data-id=zhou]').click();
  await genderSel.selectOption('男');
  await page.getByRole('button', { name: '保存修改', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();
  assert.equal(legacyMember.gender, '男');
  checks.push('一站式入职建号(无固定期限+必传PDF)、停用交接、性别保留与改选');

  // Dynamic permissions for lin + Admin cannot assign LOTTERY_METRICS_VIEW
  await page.locator('[data-action=crm-perms][data-id=lin]').click();
  assert.equal(await page.locator('#crm-perms-form [name="perm_LOTTERY_METRICS_VIEW"]').count(), 0);
  for (const p of ['FINANCE_VIEW', 'FINANCE_MANAGE', 'HR_ONBOARDING', 'MALL_IMPORT']) {
    assert.equal(await page.locator('#crm-perms-form [name="scope_' + p + '"]').inputValue(), 'ALL');
  }
  assert.equal(await page.locator('#crm-perms-form [name="scope_CUSTOMER_MANAGE"]').inputValue(), 'ASSIGNED');
  assert.equal(await page.locator('#crm-perms-form [name="scope_SERVICE_ITEM_MANAGE"]').inputValue(), 'ASSIGNED');
  await page.locator('#crm-perms-form [name="perm_CUSTOMER_MANAGE"]').check();
  await page.locator('#crm-perms-form [name="perm_SERVICE_ITEM_MANAGE"]').check();
  await page.locator('[name=cust_before]').uncheck();
  await page.locator('#crm-perms-form [data-next]').click();
  await page.locator('[name=cust_after]').check();
  await page.locator('#crm-perms-form [data-prev]').click();
  await page.locator('[name=cust_before]').waitFor();
  assert.equal(await page.locator('[name=cust_before]').isChecked(), false);
  await page.getByRole('button', { name: '保存权限', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();
  assert.deepEqual(grantDelta.addCustomerIds, ['after']);
  assert.deepEqual(grantDelta.removeCustomerIds, ['before']);
  checks.push('跨页勾选和取消客户仅提交变动');
  assert.deepEqual(assignedGrants.get('lin').map(g => g.permission).sort(), ['CUSTOMER_MANAGE', 'SERVICE_ITEM_MANAGE']);

  assert.equal(await page.locator('[data-action=crm-handover]').count(),0);
  assert.equal(handovers.length,0);
  // Staff export + contract upload/download with indefinite option
  const [annualDownload] = await Promise.all([page.waitForEvent('download'), page.locator('[data-action=crm-staff-export-year]').click()]);
  assert.match(annualDownload.suggestedFilename(), /^员工事项参与统计-2026-01-01_2026-12-31\.xlsx$/);
  await page.locator('#crm-staff-export-range [name=from]').fill('');
  const staffExport = page.locator('#crm-staff-export-range [data-action=crm-export-staff]');
  await Promise.all([page.waitForEvent('download'), staffExport.click()]);
  assert.deepEqual(staffExportQueries.at(-1), {to:'2026-12-31'});
  await page.locator('#crm-staff-export-range [name=to]').fill('');
  await Promise.all([page.waitForEvent('download'), staffExport.click()]);
  assert.deepEqual(staffExportQueries.at(-1), {});
  await page.locator('[data-action=crm-staff][data-id=lin]').click();
  await page.getByRole('button', { name: '登记合同', exact: true }).click();
  await page.locator('#crm-form [name=title]').fill('劳动合同测试');
  await page.locator('#crm-form [name=startsOn]').fill('2026-11-01');
  await page.locator('#crm-form [name=endsOn]').fill('2026-11-16');
  await page.locator('#crm-form').getByRole('button', { name: '保存', exact: true }).click();
  await page.getByRole('row').filter({ hasText: '劳动合同测试' }).getByText('尚未生效', { exact: true }).waitFor();
  await page.getByRole('button', { name: '上传 PDF', exact: true }).click();
  await page.locator('#crm-form [name=file]').setInputFiles({ name: '合同测试.pdf', mimeType: 'application/pdf', buffer: Buffer.from('%PDF-1.7') });
  await page.locator('#crm-form').getByRole('button', { name: '保存', exact: true }).click();
  const downloadBtn = page.getByRole('button', { name: '下载 PDF', exact: true });
  await downloadBtn.waitFor();
  assert.equal(uploadedContract, true);
  const [dl] = await Promise.all([page.waitForEvent('download'), downloadBtn.click()]);
  assert.equal(dl.suggestedFilename(), '合同测试.pdf');
  await close();

  revenue.push({id:'manual', amount:100, status:'RECEIVED', entryDate:'2026-01-01', sourceType:'OTHER'},
    {id:'mall', amount:1000, imported:true, status:'REVIEW', entryDate:'2026-01-01', sourceType:'MALL_ORDER'});
  await go('营收台账');
  await page.locator('#crm-revenue-range [name=from]').fill('2026-09-01');
  await page.locator('#crm-revenue-range [name=to]').fill('2026-09-30');
  const [revenueDownload] = await Promise.all([page.waitForEvent('download'), page.locator('[data-action=crm-export-revenue]').click()]);
  assert.deepEqual(revenueExportQueries.at(-1), {from:'2026-09-01',to:'2026-09-30'});
  assert.equal(revenueDownload.suggestedFilename(), '营收台账-2026-09-01_2026-09-30.xlsx');
  await page.locator('[data-action=crm-refund][data-id=mall]').click();
  await page.locator('#crm-form [name=amount]').fill('200');
  await page.locator('#crm-form [name=reason]').fill('平台凭证');
  await page.locator('#crm-form button[type=submit]').click();
  await page.locator('#detail-dialog').waitFor({ state:'hidden' }); await waitReload();
  assert.equal(revenue[1].confirmedRefund, 200);
  await page.locator('[data-action=crm-refund][data-id=manual]').click();
  await page.locator('#crm-form [name=amount]').fill('10');
  await page.locator('#crm-form [name=reason]').fill('退差价');
  dropRevenueResponse = true;
  await page.locator('#crm-form button[type=submit]').click();
  await page.locator('#form-error').getByText(/网络连接失败/).waitFor();
  await page.locator('#crm-form button[type=submit]').click();
  await page.locator('#detail-dialog').waitFor({ state:'hidden' }); await waitReload();
  assert.equal(revenue.at(-1).originalRevenueId, 'manual');
  assert.equal(revenue.filter(row => row.originalRevenueId === 'manual').length, 1);
  assert.match(revenueWriteKeys.at(-1), /^[a-f0-9]{32}$/);
  assert.equal(revenueWriteKeys.at(-1), revenueWriteKeys.at(-2));
  assert.equal(await page.locator('[data-action=crm-delete-revenue]').count(), 0);
  checks.push('手工退款回包丢失后重试复用提交标识，商城部分退款核对正常');

  // Top Ten Highlights
  await go('十大内容');
  await page.getByRole('button', { name: '录入十大内容', exact: true }).click();
  await page.locator('#highlight-form [name=kind]').selectOption('dispatch');
  await page.locator('#highlight-form [name=taskId]').selectOption('task-1');
  assert.equal(await page.locator('#highlight-form [name=title]').inputValue(), tasks[0].title);
  await page.locator('#highlight-form [name=content]').fill('具体事务与详细工作安排');
  await page.getByRole('button', { name: '保存内容', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();

  // Customers (grants dialog + zero PII + ADMIN hides lottery column in overview)
  await go('客户档案'); await waitReload();
  await page.locator('tbody').getByText('customer-1', { exact: true }).first().waitFor();
  assert.equal(await page.getByRole('heading', { name: /会员活动与返还概览/ }).count(), 1);
  assert.equal(await page.locator('th', { hasText: '活动次数' }).count(), 0);
  await page.locator('[data-action=crm-customer-grants][data-id=customer-1]').click();
  await page.getByRole('button', { name: '保存授权', exact: true }).click();
  await page.locator('#detail-dialog').waitFor({ state: 'hidden' }); await waitReload();

  // Service Items (6 cards, SX-) vs Mall Orders (separate view, zero PII)
  await go('事项登记'); await waitReload();
  assert.equal(await page.locator('.crm-overview-card').count(), 6);
  await page.locator('tbody').getByText('SX-SALON1', { exact: true }).waitFor();
  await go('商城订单'); await waitReload();
  await page.locator('[data-action=crm-store-order-detail][data-id=business-2]').click();
  await page.locator('#dialog-content').getByText('ORD-WEB-001', { exact: true }).waitFor();
  await page.locator('#dialog-content').getByText('SF88001122', { exact: true }).waitFor();
  assert.doesNotMatch(await page.locator('#dialog-content dl').innerText(), /收货人|手机号|收货地址/);
  await close();

  // Revenue 4 sources: SERVICE_ITEM (no title PII in choice list) + MEMBERSHIP_FEE
  await go('营收台账'); await waitReload();
  await page.getByRole('button', { name: '登记营收', exact: true }).click();
  await page.locator('#crm-form [name=businessId]').waitFor();
  const bizOptions = await page.locator('#crm-form [name=businessId] option').allTextContents();
  assert.ok(bizOptions.some(text => text.includes('SX-SALON1') && !/null|undefined/i.test(text)));
  await page.locator('#crm-form [name=sourceType]').selectOption('MEMBERSHIP_FEE');
  await page.locator('#crm-form [name=customerId]').fill('customer-1');
  await page.locator('#crm-form [name=amount]').fill('2980.00');
  await page.locator('#crm-form [name=referenceNo]').fill('FEE-2026-01');
  await page.locator('#crm-form').getByRole('button', { name: '保存', exact: true }).click();
  await page.locator('tbody').getByText('FEE-2026-01', { exact: true }).waitFor();

  // Store import & sync
  await go('商城同步与导入'); await waitReload();
  await page.locator('#crm-store-upload [name=file]').setInputFiles({ name: 'mall.xlsx', mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', buffer: Buffer.from('PK sample') });
  await page.getByRole('button', { name: '上传并脱敏导入', exact: true }).click();
  await page.locator('#crm-store-import-result').getByText(/新增会员 2 条.*新增订单 3 条/).waitFor();
  await page.getByRole('button', { name: '立即同步线上商城', exact: true }).click(); await waitReload();

  // Admin sees re-enable checkbox when editing a disabled member
  await go('人事与账号'); await waitReload();
  await page.locator('[data-action=crm-edit-member][data-id=chen]').click();
  assert.equal(await page.locator('#crm-member-form [name=enabled]').count(), 1);
  await close();

  assignedGrants.set('lin', [{ permission: 'HR_ONBOARDING', dataScope: 'ALL' }]);
  await page.locator('[data-action=logout]').click(); await login('林予安'); await waitReload();
  await page.locator('[data-action=crm-edit-member][data-id=zhou]').waitFor();
  for (const id of ['admin', 'founder', 'manager', 'shareholder', 'lin']) {
    assert.equal(await page.locator('[data-action=crm-edit-member][data-id=' + id + ']').count(), 0);
    assert.equal(await page.locator('[data-action=crm-suspend][data-id=' + id + ']').count(), 0);
    assert.equal(await page.locator('[data-action=crm-offboard][data-id=' + id + ']').count(), 0);
  }
  await page.locator('[data-action=crm-edit-member][data-id=chen]').click();
  assert.equal(await page.locator('#crm-member-form [name=enabled]').count(), 0);
  await close();
  await page.locator('[data-action=crm-edit-member][data-id=zhou]').click();
  assert.equal(await page.locator('#crm-member-form [name=department]').isEditable(), false);
  assert.deepEqual(await page.locator('#crm-member-form [name=role] option').allTextContents(),
    ['员工', '团队长', '合伙人']);
  await close();
  await page.locator('[data-action=crm-offboard][data-id=zhou]').click();
  await page.locator('#crm-offboard-form').waitFor();
  assert.equal(await page.locator('#crm-offboard-form [name=successorUserId]').count(), 0);
  await close();
  checks.push('普通人事不可编辑或停用受保护身份、跨部门调岗或代为移交权限');

  // Role Boundaries: PARTNER plain (zero hardcoded access), PARTNER with granted FINANCE_VIEW, SHAREHOLDER read-only, FOUNDER lottery overview
  await page.locator('[data-action=logout]').click(); await login('王合伙人');
  await page.locator('#login-error').getByText('当前账号未获授权访问管理端').waitFor();

  assignedGrants.set('partnerFin', [
    { permission: 'CUSTOMER_MANAGE', dataScope: 'ASSIGNED' },
    { permission: 'FINANCE_VIEW', dataScope: 'ASSIGNED' }
  ]);
  await login('李合伙人'); await waitReload();
  assert.deepEqual(await page.locator('#navigation a').allTextContents(), ['客户档案', '营收台账']);
  await go('营收台账'); await waitReload();
  assert.equal(await page.getByRole('button', { name: '登记营收', exact: true }).count(), 0);

  await page.locator('[data-action=logout]').click(); await login('张股东'); await waitReload();
  assert.deepEqual(await page.locator('#navigation a').allTextContents(), ['人事与账号', '客户档案', '事项登记', '商城订单', '营收台账', '商城同步与导入']);
  assert.equal(await page.getByRole('button', { name: '办理入职建号', exact: true }).count(), 0);

  await page.locator('[data-action=logout]').click(); await login('许文清'); await waitReload();
  await go('客户档案'); await waitReload();
  await page.getByText('会员活动与返还概览（脱敏编号）').waitFor();
  await page.locator('.highlight-summary').getByText(/360\.00/).waitFor();
  assert.equal(await page.locator('th', { hasText: '活动次数' }).count(), 1);
  checks.push('动态合伙人零硬编码、股东只读、创始人脱敏会员活动与返还概览');

  // System Logs new filter groups
  await go('系统日志'); await waitReload();
  await page.locator('#filter-form [name=group]').selectOption('人事与权限'); await waitReload();
  assert.equal(logQueries.at(-1).includes('入职建号并登记合同'), true);
  assert.equal(logQueries.at(-1).includes('权限移交'), true);

  // Error retry & mobile viewport check + 401 expiry
  await go('人事与账号'); await waitReload();
  failLoad = true; await page.getByRole('button', { name: '刷新', exact: true }).click();
  await page.getByText('数据加载失败', { exact: true }).waitFor();
  failLoad = false; await page.getByRole('button', { name: '重新加载', exact: true }).click(); await waitReload();

  await page.setViewportSize({ width: 390, height: 844 });
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  await page.locator('[data-action=menu]').click();
  await go('十大内容');
  await page.waitForFunction(() => document.querySelector('#sidebar').getBoundingClientRect().right <= 0);
  await page.screenshot({ path: path.join(artifacts, 'mobile-highlights.png'), fullPage: true });
  unauthorized = true; await page.getByRole('button', { name: '刷新', exact: true }).click();
  await page.locator('#login-view').waitFor({ state: 'visible' });

  checks.push('系统日志新分组、错误重试、移动端侧栏与登录失效');
  assert.deepEqual(errors, []);
  console.log(JSON.stringify({ passed: checks, screenshots: artifacts }, null, 2));
} catch (error) {
  await page.screenshot({ path: path.join(artifacts, 'failure.png'), fullPage: true });
  console.error('Completed checks:', checks);
  throw error;
} finally {
  await browser.close(); await new Promise(resolve => server.close(resolve));
}
