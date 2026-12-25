import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir } from 'node:fs/promises';
import { chromium, browserChannel } from '../../scripts/browser-test.mjs';

const browser = await chromium.launch({ channel: browserChannel, headless: true });
const page = await browser.newPage({ viewport: { width: 390, height: 844 }, locale: 'zh-CN', isMobile: true, hasTouch: true });
const errors = [];
page.on('pageerror', error => errors.push(error.message));
await page.addInitScript(() => {
  window.PandoraCrmDevice = {
    attest(challenge) { return JSON.stringify({ challenge, signature: 'fixture' }); },
    activate() { return true; },
    proof(method, path, digest, key) { return JSON.stringify({ session: 'fixture', nonce: method + ':' + path, signature: digest + ':' + key }); },
    clear() { window.fixtureClearedCount = (window.fixtureClearedCount || 0) + 1; },
    saveTemplate(base64) {
      if (arguments.length !== 1) throw new Error('saveTemplate expects 1 argument, got ' + arguments.length);
      window.fixtureTemplate = base64;
    },
    saveExport(base64, name) { window.fixtureExport = { base64, name }; }
  };
});

const founder = { id: 'founder', name: '许文清', department: '管理中心', role: 'FOUNDER' };
const admin = { id: 'admin', name: '系统管理员', department: '管理中心', role: 'ADMIN' };
const operator = { id: 'lin', name: '林予安', department: '产品设计部', role: 'EMPLOYEE' };
const employee = { id: 'ordinary', name: '普通员工', department: '市场运营部', role: 'EMPLOYEE' };
let current = admin, count = 16, invalidUpload = true, dropped = true, authorizationExpired = false;
let failCrmAccess = false, failAuthMe = false, failDirectory = false;
const customers = [{
  id: 'id-1', name: '<img src=x onerror=alert(1)> 参访客户', type: 'PERSON', tier: 'VIP',
  department: '产品设计部', phone: '01234567', ownerName: '林予安',
  grantedUsers: [{ id: 'lin', name: '林予安', department: '产品设计部' }],
  hasExpiringMembership: true
}];
const mallOrder = {
  id: 'biz-mall-1', customerId: 'id-1', customerName: customers[0].name,
  kind: 'MALL_ORDER', title: '联名限定礼盒 x1', businessDate: '2026-12-04',
  status: 'COMPLETED', department: '产品设计部', recordedBy: 'lin', recordedByName: '林予安',
  ownerId: 'lin', ownerName: '林予安', notes: '', imported: true, itemNumber: 'SX-MALL01'
};
const salon = {
  id: 'biz-salon', customerId: null, customerName: null,
  kind: 'SALON', title: '会员交流会', businessDate: '2026-12-04',
  status: 'PLANNED', department: '产品设计部', recordedBy: 'lin', recordedByName: '林予安',
  ownerId: 'lin', ownerName: '林予安', notes: '', imported: false, itemNumber: 'SX-SALON1'
};
const serviceItems = [salon];
const mallOrders = [mallOrder];
const receipts = new Map();
const handoverCalls = [];

let usage = [];
let failQuery = '', paging = false, releaseLastMonth;
const queries = [], ranges = [];
await page.route('**/api/**', async route => {
  const req = route.request(), url = new URL(req.url());
  const path = url.pathname.slice(4);
  const json = (data, status = 200) => route.fulfill({ json: data, status });
  if (path === '/auth/login') return json({ token: 'test-' + current.id, user: current });
  if (path === '/auth/me') return failAuthMe ? json({ error: '登录已过期' }, 401) : json(current);
  if (path === '/workspace') {
    return json({
      user: current,
      db: {
        members: [founder, admin, operator, employee], requests: [], tasks: [], todos: [],
        logs: [], notifications: [], announcements: [], highlights: [], allowedAssignees: [], tags: [], pins: {}
      }
    });
  }
  if (path === '/calendar/metadata') return json({ year: Number(url.searchParams.get('year')), published: false, holidays: {}, solarTerms: {} });
  if (path === '/crm/access') {
    if (failCrmAccess) return json({ error: '服务暂不可用' }, 500);
    if (current === founder) {
      return json({
        managementWrite: true, managementRead: true, canManagePermissions: true, canDelegateDepartment: false,
        canHandover: true, canSeeLotteryMetrics: true, canSeeRebateAmount: true,
        permissions: ['CUSTOMER_MANAGE', 'CONFIDENTIAL_CUSTOMER_VIEW', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW', 'MALL_IMPORT', 'REBATE_AMOUNT_VIEW', 'LOTTERY_METRICS_VIEW'],
        scopes: { CUSTOMER_MANAGE: 'ALL', SERVICE_ITEM_MANAGE: 'ALL', MALL_ORDER_VIEW: 'ALL' }
      });
    }
    if (current === admin) {
      return json({
        managementWrite: true, managementRead: true, canManagePermissions: true, canDelegateDepartment: false,
        canHandover: true, canSeeLotteryMetrics: false, canSeeRebateAmount: true,
        permissions: ['CUSTOMER_MANAGE', 'CONFIDENTIAL_CUSTOMER_VIEW', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW', 'MALL_IMPORT', 'REBATE_AMOUNT_VIEW'],
        scopes: { CUSTOMER_MANAGE: 'ALL', SERVICE_ITEM_MANAGE: 'ALL', MALL_ORDER_VIEW: 'ALL' }
      });
    }
    if (current === operator) {
      return json({
        managementWrite: false, managementRead: false, canManagePermissions: false, canDelegateDepartment: false,
        canHandover: false, canSeeLotteryMetrics: false, canSeeRebateAmount: false,
        permissions: ['CUSTOMER_MANAGE', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW'],
        scopes: { CUSTOMER_MANAGE: 'ASSIGNED', SERVICE_ITEM_MANAGE: 'ASSIGNED', MALL_ORDER_VIEW: 'ASSIGNED' }
      });
    }
    return json({ permissions: [], scopes: {} });
  }
  if (path === '/directory') return failDirectory ? json({ error: '登录已过期' }, 401) : json([founder, admin, operator, employee]);
  if (path === '/crm/participation/me') {
    return json([{ businessId: 'biz-salon', businessNumber: 'SX-SAMPLE', kind: 'SALON', status: 'COMPLETED', businessDate: '2026-12-04', responsible: true, title: '线下沙龙专场', canOpenDetail: false }]);
  }
  if (path === '/app/crm/session/challenge') return json({ challenge: 'fixture' });
  if (path === '/app/crm/session/enroll') return json({ session: 'fixture' });
  if (path === '/app/crm/session/revoke') return json({});
  if (path.startsWith('/app/crm/')) {
    const digest = createHash('sha256').update(req.postDataBuffer() || Buffer.alloc(0)).digest('hex');
    assert.equal(req.headers()['x-pandora-app-signature'], digest + ':' + (req.headers()['x-pandora-write-key'] || ''));
    assert.equal(req.headers()['x-pandora-app-nonce'], req.method() + ':' + url.pathname);
    if (path.endsWith('/query')) {
      const q = req.postDataJSON();
      queries.push({ path, q });
      for (const field of ['customerType', 'customerTier', 'businessKind', 'businessStatus', 'orderStatus', 'paymentStatus', 'dateFrom', 'dateTo']) {
        assert.notEqual(q[field], '', field + ' should be omitted before signing');
      }
      if (failQuery === 'network') return route.abort('failed');
      if (failQuery) return json({ error: 'Bad Request', code: failQuery }, 400);
    }
    if (authorizationExpired) return json({ error: 'App 授权已失效，请重新打开客户管理', code: 'APP_AUTH' }, 403);
  }
  if (path === '/app/crm/customers' && req.method() === 'POST') {
    const key = req.headers()['x-pandora-write-key'];
    const id = receipts.get(key) || 'id-' + (customers.length + 1);
    if (!receipts.has(key)) customers.push({ ...req.postDataJSON(), id, ownerName: '林予安', department: '产品设计部', grantedUsers: [{ id: 'lin', name: '林予安', department: '产品设计部' }] });
    receipts.set(key, id);
    if (dropped) { dropped = false; return route.abort('failed'); }
    return json({ id });
  }
  if (path === '/app/crm/customers/check-duplicate' && req.method() === 'POST') {
    const body = req.postDataJSON();
    const hit = body.phone === '01234567';
    return json({ hasDuplicate: hit, accessibleMatches: hit ? [{ id: 'id-1', name: customers[0].name, phone: '01234567', company: '' }] : [], hiddenCount: 0 });
  }
  if (path === '/app/crm/customers/query' && req.method() === 'POST') {
    const q = req.postDataJSON() || {};
    const filtered = customers.filter(c => {
      if (q.customerType && c.type !== q.customerType) return false;
      if (q.customerTier && (c.tier || 'NORMAL') !== q.customerTier) return false;
      if (q.expiringOnly && !c.hasExpiringMembership) return false;
      if (q.keyword) {
        const kw = q.keyword.toLowerCase();
        return [c.id, c.name, c.phone, c.company, c.ownerName, c.department].some(v => v?.toLowerCase().includes(kw));
      }
      return true;
    });
    return json({ items: filtered, total: filtered.length, page: q.page || 1, size: q.size || 50, totalPages: paging ? 2 : 1 });
  }
  if (path === '/app/crm/customers') return json(customers);
  if (path === '/app/crm/overview/service-items') {
    return json([
      { kind: 'TICKETING', total: 1, planned: 1, inProgress: 0, completed: 0, cancelled: 0 },
      { kind: 'PRIVATE_BANQUET', total: 0, planned: 0, inProgress: 0, completed: 0, cancelled: 0 },
      { kind: 'BUSINESS_VISIT', total: 0, planned: 0, inProgress: 0, completed: 0, cancelled: 0 },
      { kind: 'SALON', total: 1, planned: 0, inProgress: 0, completed: 1, cancelled: 0 },
      { kind: 'MEMBER_SERVICE', total: 0, planned: 0, inProgress: 0, completed: 0, cancelled: 0 },
      { kind: 'OTHER', total: 0, planned: 0, inProgress: 0, completed: 0, cancelled: 0 }
    ]);
  }
  const bigExportBytes = Buffer.alloc(100_000, 0x41);
  if (path === '/app/crm/export') return route.fulfill({ body: bigExportBytes, contentType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' });
  if (path === '/app/crm/participation/me') {
    const range = req.postDataJSON();
    ranges.push(range);
    if (range.from === '2025-12-01') {
      await new Promise(resolve => { releaseLastMonth = resolve; });
      return json([]);
    }
    return json([
      { businessId: 'biz-salon', businessNumber: 'SX-SAMPLE', kind: 'SALON', status: 'COMPLETED', businessDate: '2026-01-04', responsible: true, title: '线下沙龙专场', canOpenDetail: true },
      { businessId: 'biz-other', businessNumber: 'SX-SECOND', kind: 'OTHER', status: 'PLANNED', businessDate: '2026-01-16', responsible: false, title: '隐藏名称', canOpenDetail: false }
    ]);
  }
  if (path === '/app/crm/customer-owners') return json([operator, employee]);
  if (path.endsWith('/entitlements/ent-1/usage') && req.method() === 'POST') {
    usage = [{ id: 'use-1', ...req.postDataJSON() }];
    return json({ id: 'use-1' });
  }
  if (path.endsWith('/usage/use-1') && req.method() === 'PUT') {
    Object.assign(usage[0], req.postDataJSON());
    if (usage[0].voided) usage[0].serviceStatus = 'CANCELLED';
    return json({ updated: true });
  }
  if (path.startsWith('/app/crm/customers/')) {
    const seeRebate = current === admin || current === founder;
    const seeLottery = current === founder;
    return json({
      customer: customers.find(c => c.id === path.split('/').at(-1)) || customers[0],
      memberships: [{
        id: 'member-1', kind: 'MALL', tier: '年度会员', startsOn: '2026-01-01', endsOn: '2026-12-31',
        active: true, notes: '高价值老客',
        savedAmount: seeRebate ? 288.50 : null,
        activityCount: seeLottery ? 6 : null,
        missedPrizeCount: seeLottery ? 1 : null
      }],
      stats: { businessCount: 1, completedBusinessCount: 0, receivedTotal: seeRebate ? 249.00 : null, totalEntitlements: 5, usedEntitlements: 1 },
      entitlements: [{ id: 'ent-1', name: '参访', membershipId: 'member-1', used: 1, quantity: 5 }],
      usage, serviceItems: [salon], mallOrders: [mallOrder], business: [salon, mallOrder]
    });
  }
  if (path === '/app/crm/service-items/query' && req.method() === 'POST') {
    const q = req.postDataJSON() || {};
    const items = serviceItems.filter(b =>
      (!q.businessKind || b.kind === q.businessKind)
      && (!q.businessStatus || b.status === q.businessStatus)
      && (!q.dateFrom || b.businessDate >= q.dateFrom)
      && (!q.dateTo || b.businessDate <= q.dateTo)
      && (!q.keyword || [b.title, b.ownerName, b.recordedByName, b.customerName, b.itemNumber].some(v => v?.includes(q.keyword))));
    return json({ items, total: items.length, page: 1, size: 50, totalPages: 1 });
  }
  if (path === '/app/crm/service-items/biz-salon') {
    return json({ business: salon, participants: [], canEdit: true, canViewCustomer: false, payments: [], responsible: operator });
  }
  if (path === '/app/crm/mall-orders/query' && req.method() === 'POST') {
    return json({ items: mallOrders, total: mallOrders.length, page: 1, size: 50, totalPages: 1 });
  }
  if (path === '/app/crm/mall-orders/biz-mall-1') {
    const seeRebate = current === admin || current === founder;
    return json({
      business: mallOrder, participants: [], canEdit: false, canViewCustomer: true,
      payments: seeRebate ? [{ status: 'RECEIVED', amount: 249.00 }] : [],
      responsible: operator,
      storeOrder: {
        businessId: 'biz-mall-1', orderNo: 'ORD-APP-001', tradeNo: 'TR-APP-001',
        consignee: '张收货', phone: '13800138888', shippingAddress: '上海市静安区南京西路100号',
        expressCompany: '顺丰速运', trackingNo: 'SF778899', productInfo: '联名限定礼盒 x1',
        orderAmount: seeRebate ? 299.00 : null,
        paidAmount: seeRebate ? 249.00 : null,
        orderStatusRaw: '已完成',
        paymentStatusRaw: seeRebate ? '已支付' : null,
        orderedAt: '2026-12-04T12:30:00'
      }
    });
  }
  if (path === '/app/crm/permissions/meta') {
    return json({
      templates: [{ code: 'OPS_BASIC', label: '一线客户与事项经办包', grants: [{ permission: 'CUSTOMER_MANAGE', dataScope: 'ASSIGNED' }] }],
      assignablePermissions: ['CUSTOMER_MANAGE', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW', 'REBATE_AMOUNT_VIEW'],
      assignableScopes: ['ALL', 'DEPARTMENT', 'ASSIGNED'],
      globalManager: true, departmentManager: false,
      manageableUsers: [operator, employee]
    });
  }
  if (path === '/app/crm/permissions/handover' && req.method() === 'POST') {
    handoverCalls.push(req.postDataJSON());
    return json({ transferredPermissions: 2, transferredCustomers: 1, cascadedRevocations: 0 });
  }
  if (path === '/app/crm/employees') return json(Array.from({ length: count }, (_, id) => ({ id: 'person-' + id, name: '员工 ' + id, department: id % 2 ? '运营部' : '行政部' })));
  if (path === '/app/crm/store/template') return route.fulfill({ body: Buffer.from('PK fixture'), contentType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' });
  if (path === '/app/crm/store/import') {
    const ct = req.headers()['content-type'] || '';
    assert.ok(ct.includes('spreadsheetml') || ct.includes('text/csv'), 'unexpected import content-type: ' + ct);
    return invalidUpload ? json({ error: '第 3 行「实付金额」不能为负数' }, 400)
      : json({ membersCreated: 1, ordersCreated: 1, membersUpdated: 0, ordersUpdated: 0 });
  }
  return json({ error: 'Unexpected ' + path }, 404);
});

const modal = page.locator('#modal');
const crmRoot = page.locator('#crm-root');
const crm = name => crmRoot.getByRole('button', { name, exact: true });
const crmTab = name => crmRoot.getByRole('tab', { name, exact: true });
const filterCard = crmRoot.locator('.crm-filter-card');
const countLabel = filterCard.locator('[data-crm-result-count]');
const resetFilters = filterCard.locator('[data-crm-reset-filters]');
const customerCard = crmRoot.locator('button.crm-item-card[data-action=crm-customer][data-id=id-1]');
const login = async scope => {
  current = scope;
  await page.locator('[name=identifier]').fill(current.name);
  await page.locator('[name=password]').fill('fixture');
  await page.getByRole('button', { name: '登录', exact: true }).click();
  await page.locator('.dashboard-page').waitFor();
  await page.locator('.nav [data-route=calendar]').click();
};
const enter = () => page.locator('[data-task-view=crm]').click();

try {
  const url = process.env.PANDORA_URL || 'http://127.0.0.1:5173';
  await page.goto(url);
  await login(admin);
  await page.locator('[data-action=calendar-back]').waitFor();
  const before = await page.locator('.ios-month-title').innerText();
  assert.equal(await page.locator('.nav button').count(), 4);
  await page.setViewportSize({ width: 320, height: 780 });
  assert.ok(await page.locator('[data-task-view=crm]').evaluate(b => b.getBoundingClientRect().right <= innerWidth));
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false, '320px company nav must not overflow');
  await page.setViewportSize({ width: 390, height: 844 });
  await enter();
  await crmTab('客户档案').waitFor();
  await crmTab('事项登记').waitFor();
  await crmTab('商城订单').waitFor();
  assert.equal(await crmTab('权限交接').count(),0);

  assert.equal(await modal.evaluate(el => el.open), false);
  assert.equal(await crmRoot.locator('img').count(), 0);
  assert.equal(await countLabel.innerText(), '共 1 条');
  assert.equal(queries.at(-1).q.expiringOnly, false);
  failQuery = 'INVALID_FILTER';
  await filterCard.locator('[name=customerType]').selectOption('PERSON');
  await crmRoot.getByText(/筛选条件无效/).waitFor();
  failQuery = 'UNKNOWN';
  await crm('重置筛选').click();
  await crmRoot.getByText(/未通过校验（400）/).waitFor();
  failQuery = 'network';
  await crm('重置筛选').click();
  await crmRoot.getByText(/请检查网络/).waitFor();
  failQuery = '';
  paging = true;
  await crm('重试').click();
  await crmRoot.getByText(/第 1 . 2 页/).waitFor();
  assert.equal(queries.at(-1).q.customerType, undefined);
  await crm('下一页').click();
  await crmRoot.getByText(/第 2 . 2 页/).waitFor();
  assert.equal(queries.at(-1).q.page, 2);
  paging = false;
  await crm('上一页').click();
  await crmRoot.getByText(/第 1 . 1 页/).waitFor();
  assert.equal(queries.at(-1).q.page, 1);
  await filterCard.locator('[name=customerType]').selectOption('PERSON');
  await filterCard.locator('[name=expiringOnly]').check();
  await filterCard.locator('[name=customerTier]').selectOption('CONFIDENTIAL');
  await crmRoot.getByText('没有符合条件的记录', { exact: true }).waitFor();
  await resetFilters.click();
  await customerCard.waitFor();

  await crm('导出台账 Excel').click();
  await page.waitForFunction(() => window.fixtureExport?.base64?.length === Math.ceil(100000 / 3) * 4);
  assert.equal(await page.evaluate(() => window.fixtureExport.base64), Buffer.alloc(100_000, 0x41).toString('base64'));

  // Tier 2 (ADMIN): sees savedAmount & receivedTotal, does NOT see lottery metrics
  await customerCard.locator('.crm-item-note').tap();
  await crmRoot.getByText('01234567', { exact: true }).waitFor();
  await crmRoot.getByText('¥288.50', { exact: true }).waitFor();
  await crmRoot.getByText(/高价值老客/).waitFor();
  assert.equal(await crmRoot.getByText('抽奖与活动次数').count(), 0);
  await crmRoot.locator('.crm-entitlement').getByRole('button', { name: '编辑', exact: true }).click();
  await crmRoot.locator('select[name=kind]').waitFor();
  assert.deepEqual(await crmRoot.locator('select[name=kind] option').evaluateAll(opts => opts.map(o => o.value)),
    ['MALL', 'TICKET_ANNUAL', 'SERVICE']);
  await page.evaluate(() => window.pandoraBack());
  await crm('核销').click();
  assert.equal(await crmRoot.locator('[name=quantity]').getAttribute('max'), '4');
  assert.equal(await crmRoot.locator('[name=usedOn]').getAttribute('min'), '2026-01-01');

  await crmRoot.locator('[name=serviceStatus]').selectOption({ label: '待安排' });
  await crm('确认核销').click();
  await crmRoot.locator('.crm-usage-row').filter({ hasText: '待安排' }).waitFor();
  assert.equal(usage[0].serviceStatus, 'SCHEDULED');
  await crm('标记完成').click();
  await crmRoot.locator('.crm-usage-row').filter({ hasText: '已完成' }).waitFor();
  await crm('撤销').click();
  await crmRoot.locator('.crm-usage-row').filter({ hasText: '已取消' }).waitFor();
  assert.equal(await crm('标记完成').count(), 0);
  await crm('核销').click();
  await crmRoot.locator('[name=usedOn]').waitFor();

  // Step-by-step back: form -> customer detail -> list -> calendar
  await page.evaluate(() => window.pandoraBack());
  await crmRoot.getByText('年度会员 · 商城会员', { exact: true }).waitFor();
  await page.evaluate(() => window.pandoraBack());
  await crm('录入客户').waitFor();
  await page.evaluate(() => window.pandoraBack());
  await page.locator('.ios-month-title').waitFor();
  assert.equal(await page.locator('.ios-month-title').innerText(), before);

  // Duplicate check + write-key retry
  await enter();
  await crm('录入客户').click();
  await crmRoot.locator('[name=phone]').fill('01234567');
  await crmRoot.locator('[name=phone]').blur();
  await crmRoot.locator('[data-crm-dup]').getByText(/检测到已有相似客户档案/).waitFor();
  await crmRoot.locator('[name=phone]').fill('');
  await crm('保存').click();
  assert.equal(await crmRoot.locator('[name=name]').evaluate(el => el.validity.valueMissing), true);
  await crmRoot.locator('[name=name]').fill('团队验收客户');
  await crm('保存').click();
  await crmRoot.getByRole('alert').getByText(/连接服务失败/).waitFor();
  await crm('保存').click();
  await crmRoot.getByRole('heading', { name: '团队验收客户', exact: true }).waitFor();

  // Optional customer + participant 100-cap in 事项登记 form
  count = 101;
  await crmTab('事项登记').click();
  await crmRoot.locator('.crm-overview-card').nth(5).waitFor();
  assert.equal(await crmRoot.locator('.crm-overview-card').count(), 6);
  await crm('登记事项').click();
  assert.equal(await crmRoot.locator('[name=customerId]').inputValue(), '');
  await crmRoot.locator('[data-crm-picker-search=customerId]').fill('01234567');
  await crmRoot.locator('[data-crm-picker-hint=customerId]').getByText(/共匹配/).waitFor();
  assert.equal(await crmRoot.locator('[name=recordedBy]').count(),0);
  const participants = crmRoot.locator('[name=participants]');
  await crmRoot.getByText('已选 0 / 101 人（最多可选 100 人）', { exact: true }).waitFor();
  await participants.evaluateAll(boxes => boxes.slice(0, 100).forEach(box => box.click()));
  assert.equal(await participants.last().isDisabled(), true);
  await participants.nth(99).uncheck();
  assert.equal(await participants.last().isDisabled(), false);

  // 商城订单 tab + in-tab Excel/CSV import + APP_AUTH recovery
  await crmTab('商城订单').click();
  await crm('导入商城 Excel / CSV').click();
  await crm('下载 Excel 模板').click();
  await page.waitForFunction(() => window.fixtureTemplate === 'UEsgZml4dHVyZQ==');
  await crmRoot.locator('[name=file]').setInputFiles({ name: '商城数据.csv', mimeType: 'text/csv', buffer: Buffer.from('序号,用户名称\n') });
  await crm('开始导入').click();
  await crmRoot.getByRole('alert').getByText(/第 3 行.*实付金额/).waitFor();
  invalidUpload = false;
  await crmRoot.locator('[name=file]').setInputFiles({ name: '商城数据.xlsx', mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', buffer: Buffer.from('PK sample') });
  await crm('开始导入').click();
  await crmRoot.getByRole('heading', { name: '导入完成' }).waitFor();
  await mkdir('output/playwright', { recursive: true });
  await page.screenshot({ path: 'output/playwright/crm-excel-result.png' });

  authorizationExpired = true;
  await crmTab('事项登记').click();
  await crmRoot.getByRole('alert').getByText(/授权已失效/).first().waitFor();
  authorizationExpired = false;
  await crm('重新授权并重试').click();
  await crm('登记事项').waitFor();
  await filterCard.locator('[name=businessKind]').selectOption('SALON');
  await filterCard.locator('[name=businessStatus]').selectOption('PLANNED');
  await crmRoot.getByRole('button', { name: /会员交流会/ }).waitFor();

  // Mall order detail shows logistics + orderAmount/paidAmount for ADMIN
  await crmTab('商城订单').click();
  const orderCard = crmRoot.locator('button.crm-item-card[data-action=crm-mall-order][data-id=biz-mall-1]');
  await orderCard.click();
  await crmRoot.getByText('ORD-APP-001', { exact: true }).waitFor();
  await crmRoot.getByText('张收货', { exact: true }).waitFor();
  await crmRoot.getByText('¥299.00', { exact: true }).waitFor();

  assert.equal(await crmTab('权限交接').count(),0);
  assert.equal(handoverCalls.length,0);

  await page.clock.setFixedTime(new Date(2026, 0, 15, 12));
  await page.locator('.nav [data-route=mine]').click();
  await page.getByRole('button', { name: /我的事项参与/ }).click();
  const part = modal.locator('[data-crm-part-form]');
  const keyword = part.locator('[name=keyword]');
  const choose = key => part.locator('[data-period=' + key + ']').click();
  const stats = async (label, own, co) => {
    await part.getByText(label, { exact: true }).waitFor();
    assert.deepEqual(await modal.locator('.crm-part-summary strong').allTextContents(), [own + ' 场', co + ' 场']);
    assert.equal(await modal.locator('.crm-item-card').count(), own + co);
  };
  await stats('共 2 条', 1, 1);
  assert.deepEqual(ranges[0], { from: '2026-01-01', to: '2026-12-31' });
  assert.equal(await modal.locator('button.crm-item-card').count(), 1);
  assert.equal(await modal.getByText(/隐藏名称/).count(), 0);
  await keyword.fill('专场');
  await stats('筛选结果 1 条', 1, 0);
  await part.locator('[name=role]').selectOption('co');
  await stats('筛选结果 0 条', 0, 0);
  await keyword.fill('');
  await stats('筛选结果 1 条', 0, 1);
  await part.locator('[name=kind]').selectOption('SALON');
  await stats('筛选结果 0 条', 0, 0);
  await part.locator('[name=role]').selectOption('');
  await stats('筛选结果 1 条', 1, 0);
  await part.locator('[name=status]').selectOption('PLANNED');
  await stats('筛选结果 0 条', 0, 0);
  assert.equal(ranges.length, 1);
  await part.locator('[data-crm-reset-filters]').click();
  await stats('共 2 条', 1, 1);
  await choose('month');
  await stats('筛选结果 2 条', 1, 1);
  assert.deepEqual(ranges.at(-1), { from: '2026-01-01', to: '2026-01-31' });
  await choose('last');
  for (let n = 0; n < 100 && !releaseLastMonth; n++) await page.waitForTimeout(20);
  assert.deepEqual(ranges.at(-1), { from: '2025-12-01', to: '2025-12-31' });
  await choose('quarter');
  await stats('筛选结果 2 条', 1, 1);
  assert.deepEqual(ranges.at(-1), { from: '2026-01-01', to: '2026-03-31' });
  const late = page.waitForResponse(res => res.url().endsWith('/participation/me'));
  releaseLastMonth();
  await (await late).finished();
  await page.waitForTimeout(100);
  await stats('筛选结果 2 条', 1, 1);
  await page.setViewportSize({ width: 320, height: 780 });
  await choose('custom');
  assert.ok(await part.evaluate(f => f.scrollWidth <= f.clientWidth + 1));
  const calls = ranges.length;
  const setDate = (name, date) => part.locator('[name=' + name + ']').evaluate((el, v) => {
    el.value = v;
    el.dispatchEvent(new Event('change', { bubbles: true }));
  }, date);
  await setDate('from', '2026-04-01');
  await modal.getByText(/开始日期不能晚于/).waitFor();
  await setDate('to', '');
  await modal.getByText(/请选择开始/).waitFor();
  assert.equal(ranges.length, calls);
  await setDate('from', '2026-01-03');
  await setDate('to', '2026-01-20');
  await stats('筛选结果 2 条', 1, 1);
  assert.deepEqual(ranges.at(-1), { from: '2026-01-03', to: '2026-01-20' });
  await keyword.fill('sx-second');
  await stats('筛选结果 1 条', 0, 1);
  await page.setViewportSize({ width: 390, height: 844 });

  // Switch to basic staff (operator): hides 导入, hides 权限交接, hides savedAmount & orderAmount
  await page.evaluate(() => localStorage.clear());
  await page.reload();
  await login(operator);
  await enter();
  await crmTab('客户档案').waitFor();
  assert.equal(await crmTab('权限交接').count(), 0);
  await customerCard.click();
  await crmRoot.getByText('01234567', { exact: true }).waitFor();
  assert.equal(await crmRoot.getByText('返还/已省金额').count(), 0);
  assert.equal(await crmRoot.getByText('抽奖与活动次数').count(), 0);
  await crmTab('商城订单').click();
  assert.equal(await crm('导入商城 Excel / CSV').count(), 0);
  await orderCard.click();
  await crmRoot.getByText('ORD-APP-001', { exact: true }).waitFor();
  assert.equal(await crmRoot.getByText('¥299.00').count(), 0);
  await crmRoot.getByText(/返还及订单金额字段已隐藏/).waitFor();

  // Verify 401 logout clears CRM accessInfo & Android KeyStore even without page reload
  await page.evaluate(() => { window.fixtureClearedCount = 0; });
  failDirectory = true;
  failAuthMe = true;
  failCrmAccess = true;
  await page.locator('.nav [data-route=calendar]').click();
  await page.locator('[data-task-view=directory]').click();
  await page.locator('[data-form=login]').waitFor({ state: 'visible' });
  assert.ok(await page.evaluate(() => window.fixtureClearedCount >= 1));
  failDirectory = false;
  failAuthMe = false;
  await login(employee);
  assert.equal(await page.locator('[data-task-view=crm]').count(), 0);
  failCrmAccess = false;

  // Switch to ordinary employee: no 客户管理 nav tab, 「我的事项参与」 shows SX-SAMPLE
  await page.evaluate(() => localStorage.clear());
  await page.reload();
  await login(employee);
  assert.equal(await page.locator('[data-task-view=crm]').count(), 0);
  await page.locator('.nav [data-route=mine]').click();
  await page.getByRole('button', { name: /我的事项参与/ }).click();
  await modal.getByText('SX-SAMPLE', { exact: true }).waitFor();
  assert.equal(await keyword.inputValue(), '');
  assert.equal(await part.locator('[aria-pressed=true]').innerText(), '本年');
  assert.equal(await modal.locator('button.crm-item-card').count(), 0);
  assert.equal(await modal.getByText(/线下沙龙专场/).count(), 0);
  await keyword.fill('专场');
  await stats('筛选结果 0 条', 0, 0);
  await keyword.fill('sx-sample');
  await stats('筛选结果 1 条', 1, 0);
  assert.deepEqual(errors, []);
  console.log('CRM App UI flow passed: 客户管理 3-tab layout, 4-tier hiding, optional customer SX- items, in-tab Excel import, no daily handover');
} finally {
  await browser.close();
}
