import assert from 'node:assert/strict';
import { mkdir } from 'node:fs/promises';
import path from 'node:path';

import { chromium, browserChannel } from '../../scripts/browser-test.mjs';
const browser = await chromium.launch({ channel: browserChannel, headless: true });
const context = await browser.newContext({ viewport: { width: 390, height: 844 }, locale: 'zh-CN', timezoneId: 'Asia/Shanghai', isMobile: true, hasTouch: true });
const page = await context.newPage(), errors = [];
page.on('pageerror', e => errors.push(e.message));
await page.clock.install({ time: new Date('2026-10-23T10:00:00+08:00') });
const members = [{ id: 'manager', name: '沈知夏', phone:'13800138000',gender:'女',idNumber:'11010119900101001X', role: 'DEPT_MANAGER', roleName: '部门负责人', department: '产品设计部', avatar: '夏', color: 'green' },
  { id: 'lin', name: '林予安', role: 'EMPLOYEE', roleName: '员工', department: '产品设计部' }];
const makeLog = (id, date, author = 'manager') => ({ id, date, author, title: `${date} 工作日志`, content: `${date} 完成客户需求整理`, versions: [], updatedAt: `${date}T18:00:00`, taskId: '' });
const logs = [
  { ...makeLog('today', '2026-10-23'), content: '【今日完成】\n完成主流程\n\n【下一步计划】\n准备验收\n\n【问题与协助】\n无', taskId: 't1', versions: [
    { title: '第一版', content: '【今日完成】\n初稿\n\n【下一步计划】\n补充细节\n\n【问题与协助】\n无', at: '2026-10-23T12:00:00', actor: 'manager' },
    { title: '第二版', content: '【今日完成】\n修订稿\n\n【下一步计划】\n准备提测\n\n【问题与协助】\n无', at: '2026-10-23T16:00:00', actor: 'manager' }
  ] },
  makeLog('before', '2026-10-21'), makeLog('month', '2026-10-05'), makeLog('other', '2026-10-23', 'lin')
];
const history = [makeLog('old', '2026-09-05'), makeLog('other-old', '2026-09-05', 'lin')];
const db = { logs, members, tasks: [
  { id: 't1', title: '需求整理', detail: '', owners: ['manager'], creator: 'manager', dueAt: '2026-10-24T18:00', status: 'doing', priority: 'medium', history: [] },
  { id: 't2', title: '客户会议', detail: '', owners: ['manager'], creator: 'manager', dueAt: '2026-10-20T18:00', status: 'done', completedAt: '2026-10-20T17:00:00', priority: 'medium', history: [] }
], requests: [], announcements: [], pins: {} };
let historyRequests = 0, failHistory = false, releaseHistory;
let historyGate = null, passwordCalls = 0;
await page.route('**/api/**', async route => {
  const calendarUrl = new URL(route.request().url());
  if (calendarUrl.pathname === '/api/calendar/metadata') return route.fulfill({json:{year:Number(calendarUrl.searchParams.get('year')),published:false,source:'',holidays:{},solarTerms:{}}});
  const request = route.request(), url = new URL(request.url());
  const respond = (body, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
  if (url.pathname.endsWith('/auth/login')) return respond({ token: 'personal-ui-token', user: members[0] });
  if (url.pathname.endsWith('/workspace')) return respond({ user: members[0], db });
  if (url.pathname.endsWith('/auth/profile/avatar')) {
    members[0].avatarData = request.postDataJSON().avatarData;
    assert.match(members[0].avatarData, /^data:image\/jpeg;base64,/);
    return respond(members[0]);
  }
  if (url.pathname.endsWith('/logs/history')) {
    historyRequests++;
    if (historyGate) await historyGate;
    return failHistory ? respond({ error: '测试加载失败' }, 500) : respond(history);
  }
  if (url.pathname.endsWith('/auth/password')) {
    passwordCalls++;
    return request.postDataJSON().currentPassword === 'incorrect' ? respond({ error: '原密码不正确' }, 400) : respond({ message: '密码已修改' });
  }
  if (url.pathname.endsWith('/logs') && request.method() === 'POST') {
    const body = request.postDataJSON();
    const log = makeLog('saved', body.values.date);
    log.content = body.values.content;
    logs.push(log);
    return respond(log);
  }
  if (/\/logs\/[^/]+\/comments$/.test(url.pathname)) return respond([]);
  return respond({ error: 'unexpected request' }, 404);
});
const checks = [];
const go = route => page.locator(`.nav [data-route="${route}"]`).click();
const close = () => page.getByRole('button', { name: '关闭', exact: true }).click();
const range = async (value, count) => {
  await page.locator(`[data-log-range="${value}"]`).click();
  await page.waitForFunction(({ value, count }) => document.querySelector(`[data-log-range="${value}"]`)?.getAttribute('aria-pressed') === 'true'
    && document.querySelectorAll('.log-results .log-card').length === count, { value, count });
};
try {
  await page.goto(process.env.PANDORA_URL || 'http://127.0.0.1:5173');
  await page.locator('[name="identifier"]').fill('沈知夏');
  await page.locator('[name="password"]').fill('manager');
  await page.getByRole('button', { name: '登录', exact: true }).click();
  await go('logs');
  assert.equal(await page.locator('[name="author"]').count(), 0);
  assert.equal(await page.locator('.log-results .log-card').count(), 2);
  checks.push('管理角色日志页只展示本人日志');
  historyGate = new Promise(resolve => { releaseHistory = resolve; });
  await page.locator('[data-log-range="30"]').click();
  await page.getByText('正在加载历史日志…', { exact: true }).waitFor();
  await page.locator('[data-log-range="all"]').click();
  releaseHistory(); historyGate = null;
  await page.waitForFunction(() => document.querySelectorAll('.log-results .log-card').length === 4);
  await range('7', 2); await range('30', 3); await range('all', 4); await range('30', 3); await range('all', 4);
  assert.equal(historyRequests, 1);
  checks.push('加载中切换及加载后反复切换7天、30天、全部均高亮并更新结果');
  await page.getByRole('searchbox').fill('2026-09-05');
  assert.equal(await page.getByRole('button', { name: '搜索', exact: true }).count(), 0);
  assert.equal(await page.locator('.log-results .log-card').count(), 1);
  await page.getByRole('button', { name: '清除筛选', exact: true }).click();
  await page.reload(); await go('logs'); failHistory = true;
  await page.locator('[data-log-range="all"]').click();
  await page.getByText('历史日志加载失败，请重试', { exact: true }).waitFor();
  failHistory = false;
  await page.getByRole('button', { name: '重新加载', exact: true }).click();
  await page.waitForFunction(() => document.querySelectorAll('.log-results .log-card').length === 4);
  checks.push('关键词搜索、清除搜索、历史加载失败提示及重试通过');
  await go('mine');
  assert.equal(await page.locator('.mine-page [data-route]').count(), 0);
  assert.deepEqual(await page.locator('.profile-stats dd').allTextContents(), ['1', '1', '3']);
  assert.equal(await page.locator('.journal-day.is-written').count(), 2);
  await page.locator('.journal-day:not(.is-written)').click();
  assert.equal(await page.locator('[name="date"]').inputValue(), '2026-10-22');
  await page.locator('[name="content"]').fill('补写昨天的工作记录');
  await page.getByRole('button', { name: '保存日志', exact: true }).click();
  await page.locator('.journal-day.is-written').nth(2).waitFor();
  await page.locator('.journal-day').first().click();
  assert.equal(await page.locator('[name="content"]').inputValue(), '完成主流程');
  assert.equal(await page.locator('[name="plan"]').inputValue(), '准备验收');
  assert.equal(await page.locator('[name="taskId"]').inputValue(), 't1');
  await close();
  await go('logs');
  await page.locator('.log-results [data-action="log"][data-id="today"]').click();
  const summaries = await page.locator('#modal .version-item summary').allTextContents();
  assert.equal(summaries.length, 2);
  assert.match(summaries[0], /^历史版本 2 · /);
  assert.match(summaries[1], /^历史版本 1 · /);
  assert.equal(await page.locator('#modal .report-sections').count(), 3);
  await close();
  await go('mine');
  checks.push('本月统计准确、无重复导航、最近三天可直接补写及编辑');
  await page.locator('.settings-list [data-action="profile-details"]').click();
  assert.match(await page.locator('#modal').innerText(), /性别[\s\S]*女[\s\S]*身份证号[\s\S]*11010119900101001X[\s\S]*手机号[\s\S]*13800138000/);
  await close();
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a5WQAAAAASUVORK5CYII=', 'base64');
  await page.locator('#avatar-file').setInputFiles({name:'avatar.png',mimeType:'image/png',buffer:png});
  await page.locator('.profile-avatar img').waitFor();
  await page.reload(); await go('mine');
  assert.match(await page.locator('.profile-avatar img').getAttribute('src'),/^data:image\/jpeg;base64,/);
  checks.push('性别、身份证号、手机号可见；头像压缩上传并在刷新后保留');
  for (const action of ['profile-details','help','about']) {
    await page.locator(`.settings-list [data-action="${action}"]`).click();
    assert.equal(await page.locator('#modal').evaluate(el => el.open), true);
    await close();
  }
  await page.locator('[data-action="password-form"]').click();
  await page.locator('[name="currentPassword"]').fill('incorrect');
  await page.locator('[name="newPassword"]').fill('new-password-123');
  await page.locator('[name="confirmPassword"]').fill('mismatched-password');
  await page.getByRole('button', { name: '确认修改', exact: true }).click();
  assert.equal(passwordCalls, 0);
  await page.locator('[name="confirmPassword"]').fill('new-password-123');
  await page.getByRole('button', { name: '确认修改', exact: true }).click();
  await page.getByText('原密码不正确', { exact: true }).waitFor();
  await page.locator('[name="currentPassword"]').fill('correct-password');
  await page.getByRole('button', { name: '确认修改', exact: true }).click();
  await page.locator('[data-form="login"]').waitFor();
  assert.equal(await page.evaluate(() => localStorage.getItem('pandora.token')), null);
  checks.push('个人资料、帮助、版本可查看；密码确认、原密码错误和修改后退出通过');
  await page.locator('[name="identifier"]').fill('沈知夏'); await page.locator('[name="password"]').fill('manager');
  await page.getByRole('button', { name: '登录', exact: true }).click();
  for (const width of [360,390,412,1280]) {
    await page.setViewportSize({ width, height: 844 });
    for (const route of ['logs','mine']) {
      await go(route);
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false, `${width} ${route}`);
    }
  }
  await page.setViewportSize({ width: 390, height: 844 });
  await page.clock.fastForward(3500);
  const output = path.resolve('deliverables/verification'); await mkdir(output, { recursive: true });
  await page.screenshot({ path: path.join(output, 'mine-personal.png'), fullPage: true });
  await go('logs'); await page.screenshot({ path: path.join(output, 'logs-personal.png'), fullPage: true });
  checks.push('360/390/412/1280宽度无横向溢出');
  assert.deepEqual(errors, []);
  console.log(JSON.stringify({ passed: true, checks, errors }, null, 2));
} finally { await browser.close(); }
