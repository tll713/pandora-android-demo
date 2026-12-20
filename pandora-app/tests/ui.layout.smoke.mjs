import assert from 'node:assert/strict';

import { chromium, browserChannel } from '../../scripts/browser-test.mjs';
import { serveAndroid } from './android-assets.mjs';
const browser = await chromium.launch({ channel: browserChannel, headless: true });
const context = await browser.newContext({ viewport: { width: 390, height: 844 }, timezoneId: 'Asia/Shanghai', locale: 'zh-CN', isMobile: true, hasTouch: true });
const page = await context.newPage();
const today = await page.evaluate(() => {
  const d = new Date();
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
});
const tasks = Array.from({ length: 5 }, (_, i) => ({
  id: `layout-${i}`, title: `密集任务 ${i + 1}`, detail: '', owners: ['lin'], priority: ['high', 'medium', 'low'][i % 3],
  dueAt: `${today}T${String(9 + i).padStart(2, '0')}:30`, status: 'todo', creator: 'manager', createdAt: `${today}T08:00:00Z`,
  revision: 1, deleted: false, history: []
}));
const recentLog = { id:'layout-log', author:'lin', date:today, title:'个人日志', content:'仅首页显示', versions:[] };
const todos = Array.from({length:12}, (_, i) => ({id:`layout-todo-${i}`,date:today,title:`事项 ${i + 1}`}));
const highlights = Array.from({length:10}, (_, i) => ({id:`layout-event-${i}`,kind:'company',position:i+1,title:`事件 ${i + 1}`,content:'事件详细信息'.repeat(20)}));
const requests = [{id:'layout-review',kind:'edit',status:'pending',proposer:'manager',reviewers:['lin'],createdAt:`${today}T09:00:00`,
  before:tasks[0],after:{...tasks[0],detail:'审核任务详细信息'.repeat(130)}}];
const db = { version:2,members:[{id:'lin',name:'林予安',role:'EMPLOYEE',department:'产品设计部'}],requests,tasks,logs:[recentLog],
  announcements:[{id:'layout-news',title:'公司重要展示项',content:'首页信息',category:'通知'}],todos,highlights,pins:{lin:['layout-0']},allowedAssignees:[] };
const modal = page.locator('#modal[open]');
const close = () => modal.locator('[data-close]').click();

async function checkDialog(dialog, name, scrollRegion) {
  await dialog.waitFor();
  const box = await dialog.evaluate(el => {
    const {top,bottom} = el.getBoundingClientRect();
    return {top,bottom,bottomGap:innerHeight-bottom};
  });
  assert.ok(box.top >= 36 && box.bottomGap >= 20, `${name} stays within mobile dialog bounds: ${JSON.stringify(box)}`);
  const closeButton = dialog.locator('[data-close],[data-picker-close]').first();
  if (scrollRegion) {
    const scrolled = await scrollRegion.evaluate(el => {
      el.scrollTop = el.scrollHeight;
      return el.scrollTop;
    });
    assert.ok(scrolled > 0, `${name} scrolls inside the dialog`);
  }
  const closeBox = await closeButton.boundingBox();
  assert.ok(closeBox && closeBox.y >= box.top && closeBox.y + closeBox.height <= box.bottom, `${name} close button remains visible`);
}

try {
  await serveAndroid(context, 'https://appassets.androidplatform.net/api');
  await page.route('**/api/workspace?*', route => route.fulfill({ json: { user: { id: 'lin', name: '林予安', role: '员工', department: '产品设计部' }, db } }));
  await page.route('**/api/calendar/metadata?*', route => route.fulfill({json:{year:Number(new URL(route.request().url()).searchParams.get('year')),published:false,source:'',holidays:{},solarTerms:{}}}));
  await page.goto('https://appassets.androidplatform.net/index.html');
  await page.evaluate(() => localStorage.setItem('pandora.token', 'layout-test'));
  await page.reload();
  await page.locator('.dashboard-page').waitFor();
  assert.equal(await page.locator('.dashboard-tile').count(), 3);
  assert.equal(await page.locator('[data-action=announcements-open]').count(),0);
  assert.doesNotMatch(await page.locator('.dashboard-page').innerText(),/公司公告/);
  assert.equal(await page.locator('[data-route="tasks"]').count(), 0, 'standalone task navigation should be removed');
  await page.locator('.dashboard-tile').first().locator('.tile-open').click();
  assert.match(await modal.innerText(), /事件纪/);
  await checkDialog(modal, '事件纪', modal);
  await close();

  await page.locator('[data-action=messages-open]').click();
  await checkDialog(page.locator('dialog[data-messages=list][open]'), '消息');
  await modal.locator('[data-action=request][data-id=layout-review]').click();
  await checkDialog(page.locator('dialog.request-dialog--review[open]'), '审核', modal.locator('.request-dialog-scroll'));
  await close();

  await page.locator('[data-action=todo-jump]').click();
  const picker = page.locator('dialog.date-picker[open]');
  await checkDialog(picker, '日期选择');
  await picker.locator('[data-picker-close]').first().click();
  await page.locator('[data-action=todo-calendar]').click();
  await page.locator(`[data-action=todo-overflow][data-id="${today}"]`).click();
  await checkDialog(page.locator('dialog.todo-dialog[open]'), '每日事项', modal.locator('.todo-list'));
  await close();

  await page.locator('[data-route="calendar"]').click();
  assert.equal(await page.locator('.month-task-span').count(),3);
  await page.locator('.calendar-day.is-today .day-date').click();
  await page.locator('.calendar-mode-tabs [data-mode=week]').click();
  assert.equal(await page.locator('.timeline-item:not(.event--todo)').count(),6);
  assert.equal(await page.locator('.timeline-item.event--log').count(),1);
  await page.locator('.timeline-item[data-action=task]').first().click();
  await checkDialog(modal, '任务详情');
  await close();
  await page.locator('[data-task-view="list"]').click();
  assert.equal(await page.locator('.task-table tbody tr').count(),5);
  await page.locator('[data-task-view="calendar"]').click();
  await page.locator('.calendar-mode-tabs [data-mode=month]').click();
  await page.locator('.calendar-day.is-today .day-date').click();
  await page.locator('.calendar-mode-tabs [data-mode=week]').click();
  assert.equal(await page.locator('.timeline-item:not(.event--todo)').count(),6);
  await page.setViewportSize({width:360,height:430});
  await page.locator('.nav [data-route=mine]').click();
  await page.locator('.journal-day').first().click();
  await checkDialog(modal, '写日志（短视口）', modal);
  await close();
  for (const viewport of [{ width: 360, height: 640 }, { width: 390, height: 844 }, { width: 1280, height: 900 }]) {
    await page.setViewportSize(viewport);
    await page.locator('[data-route="dashboard"]').click();
    await page.locator('.dashboard-tile').last().scrollIntoViewIfNeeded();
    assert.ok(await page.locator('.nav').evaluate(el=>el.getBoundingClientRect().bottom<=innerHeight), 'navigation remains reachable');
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false, `${viewport.width}px home should not overflow horizontally`);
  }
  console.log('UI layout smoke passed: Android assets, mobile dialog bounds and scrolling, and reachable dashboard and calendar content.');
} finally {
  await browser.close();
}
