/**
 * 潘多拉 App 端「客户管理」模块：
 * - 四大动态权限标签：客户档案、事项登记、商城订单（含 Excel/CSV 导入）、权限交接（A->B 与快捷调权）；
 * - 去“业务”化：客户档案取消固定单一负责人、维护负责部门与动态授权人员；服务事项采用 SX- 编号与 6 类分类并允许不挂客户；
 * - 严格按后端返回的可空字段裁剪敏感数据（抽奖次数与返还/订单金额为 null 时完全不渲染）；
 * - 保持单页全屏交互、window.pandoraBack() 栈式返回、Write-Key 重试幂等及 APP_AUTH 就地重连。
 */

const CUSTOMER_TYPES = { PERSON: '个人', COMPANY: '企业' };
const CUSTOMER_TIERS = { NORMAL: '普通客户', VIP: 'VIP', CONFIDENTIAL: '机密客户' };
const KIND_LABELS = {
  TICKETING: '票务',
  PRIVATE_BANQUET: '私宴',
  BUSINESS_VISIT: '公司参访',
  SALON: '线下沙龙',
  MEMBER_SERVICE: '会员服务',
  OTHER: '其他',
  MALL_ORDER: '线上商城'
};
const SERVICE_KIND_KEYS = ['TICKETING', 'PRIVATE_BANQUET', 'BUSINESS_VISIT', 'SALON', 'MEMBER_SERVICE', 'OTHER'];
const STATUS_LABELS = {
  PLANNED: '待开始',
  IN_PROGRESS: '进行中',
  COMPLETED: '已完成',
  CANCELLED: '已取消'
};
const USAGE_SERVICE_STATUS = {
  SCHEDULED: '待安排',
  CANCELLED: '已取消',
  IN_PROGRESS: '服务中',
  COMPLETED: '已完成'
};
const MEMBERSHIP_KIND_LABELS = {
  MALL: '商城会员',
  TICKET_ANNUAL: '票务年卡',
  SERVICE: '服务会员'
};
const REVENUE_STATUS_LABELS = {
  RECEIVED: '已实收',
  PENDING: '待结算',
  REFUNDED: '已退款',
  REVIEW: '实付金额（部分退款待核对）'
};
const PERMISSION_LABELS = {
  CUSTOMER_MANAGE: '客户档案管理',
  CONFIDENTIAL_CUSTOMER_VIEW: '机密客户查看',
  SERVICE_ITEM_MANAGE: '服务事项登记',
  MALL_ORDER_VIEW: '商城订单查看',
  MALL_IMPORT: '商城导入/同步',
  REBATE_AMOUNT_VIEW: '返还/金额查看',
  FINANCE_VIEW: '营收台账查看',
  FINANCE_MANAGE: '营收入账管理',
  HR_ONBOARDING: '人事入职合同',
  LOTTERY_METRICS_VIEW: '抽奖指标查看'
};
const SCOPE_LABELS = { ALL: '全公司', DEPARTMENT: '本部门', ASSIGNED: '指定授权' };

const MAX_PARTICIPANTS = 100;
const EXPORT_CHUNK_BYTES = 24576; // 3 的倍数，分片 btoa 无填充边界误差

const randomWriteKey = () => {
  const bytes = new Uint8Array(16);
  crypto.getRandomValues(bytes);
  return Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('');
};

const fmtMoney = value => {
  if (value === null || value === undefined || value === '') return '';
  const num = Number(value);
  return Number.isFinite(num) ? num.toFixed(2) : String(value);
};

const encodeBase64Chunks = bytes => {
  let out = '';
  for (let i = 0; i < bytes.length; i += EXPORT_CHUNK_BYTES) {
    const slice = bytes.subarray(i, Math.min(bytes.length, i + EXPORT_CHUNK_BYTES));
    let bin = '';
    for (let j = 0; j < slice.length; j += 1) {
      bin += String.fromCharCode(slice[j]);
    }
    out += btoa(bin);
  }
  return out;
};

async function sha256Hex(bytes) {
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('');
}

export function createMobileCrm({ api, apiBase, token, user, open, refresh, notify, button, esc, dateKey }) {
  const value = (s = '') => esc(s);
  const control = (label, actionName, id = '', cls = 'soft-button') => button(label, `crm-${actionName}`, id, cls);

  let rootEl = null;
  let accessInfo = null;
  let sessionId = '';
  let enrolling = null;
  let navStack = [];
  let activeTab = '';
  let lastFailedAction = null;
  let activeWriteKeys = new Map();
  let customerCache = [];
  let employeeCache = [];
  let ownerCache = [];
  let permissionMeta = null;

  const defaultCustomerFilter = () => ({ page: 1, size: 50, keyword: '', customerType: '', customerTier: '', expiringOnly: false, department: '' });
  let customerFilter = defaultCustomerFilter();
  const defaultItemFilter = () => ({ page: 1, size: 50, keyword: '', businessKind: '', businessStatus: '', dateFrom: '', dateTo: '' });
  let itemFilter = defaultItemFilter();
  const defaultMallFilter = () => ({ page: 1, size: 50, keyword: '', orderStatus: '', paymentStatus: '', dateFrom: '', dateTo: '' });
  let mallFilter = defaultMallFilter();

  let rendered = { heading: '客户管理', body: '', bind: null };

  const deviceBridge = () => typeof window !== 'undefined' ? window.PandoraCrmDevice : null;

  function normalizeAccess(raw) {
    if (!raw || typeof raw !== 'object') return null;
    const perms = new Set(Array.isArray(raw.permissions) ? raw.permissions : []);
    if (perms.size === 0) {
      if (raw.management || raw.managementWrite) {
        ['CUSTOMER_MANAGE', 'CONFIDENTIAL_CUSTOMER_VIEW', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW', 'MALL_IMPORT', 'REBATE_AMOUNT_VIEW', 'FINANCE_VIEW', 'FINANCE_MANAGE', 'HR_ONBOARDING'].forEach(p => perms.add(p));
      } else {
        const jobs = Array.isArray(raw.jobs) ? raw.jobs : [];
        if (jobs.includes('OPERATIONS')) {
          ['CUSTOMER_MANAGE', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW'].forEach(p => perms.add(p));
        }
        if (jobs.includes('FINANCE')) {
          ['FINANCE_VIEW', 'FINANCE_MANAGE', 'REBATE_AMOUNT_VIEW'].forEach(p => perms.add(p));
        }
        if (jobs.includes('HR')) perms.add('HR_ONBOARDING');
      }
    }
    return {
      ...raw,
      permissionsSet: perms,
      scopes: raw.scopes || {},
      managementWrite: Boolean(raw.managementWrite ?? raw.management),
      managementRead: Boolean(raw.managementRead ?? raw.managementWrite ?? raw.management),
      canManagePermissions: Boolean(raw.canManagePermissions || raw.managementWrite || raw.management),
      canDelegateDepartment: Boolean(raw.canDelegateDepartment),
      canSeeLotteryMetrics: Boolean(raw.canSeeLotteryMetrics || perms.has('LOTTERY_METRICS_VIEW')),
      canSeeRebateAmount: Boolean(raw.canSeeRebateAmount || raw.managementRead || raw.managementWrite || raw.management || perms.has('REBATE_AMOUNT_VIEW') || perms.has('FINANCE_VIEW') || perms.has('FINANCE_MANAGE'))
    };
  }

  const hasPerm = p => Boolean(accessInfo?.permissionsSet?.has(p));
  const canCustomers = () => hasPerm('CUSTOMER_MANAGE');
  const canServiceItems = () => hasPerm('SERVICE_ITEM_MANAGE');
  const canMallOrders = () => hasPerm('MALL_ORDER_VIEW') || hasPerm('MALL_IMPORT');
  const canMallImport = () => hasPerm('MALL_IMPORT');
  const canHandover = () => Boolean(accessInfo && (accessInfo.canManagePermissions || accessInfo.canDelegateDepartment || accessInfo.canHandover || accessInfo.managementWrite));
  const canConfidential = () => Boolean(accessInfo && (accessInfo.managementWrite || hasPerm('CONFIDENTIAL_CUSTOMER_VIEW')));

  const availableTabs = () => {
    const tabs = [];
    if (canCustomers()) tabs.push(['customers', '客户档案', 'customers']);
    if (canServiceItems()) tabs.push(['serviceItems', '事项登记', 'service-items']);
    if (canMallOrders()) tabs.push(['mallOrders', '商城订单', 'mall-orders']);
    if (canHandover()) tabs.push(['handover', '权限交接', 'handover']);
    return tabs;
  };

  function allowed() {
    return availableTabs().length > 0;
  }

  async function updateAccess() {
    if (!token()) {
      accessInfo = null;
      return null;
    }
    try {
      const raw = await api('/crm/access');
      accessInfo = normalizeAccess(raw);
      return accessInfo;
    } catch {
      return accessInfo;
    }
  }

  async function revokeSession() {
    if (!token() || !sessionId) return;
    try {
      await api('/app/crm/session/revoke', { method: 'POST' });
    } catch { /* ignore cleanup error */ }
  }

  function reset(clearDevice = true) {
    sessionId = '';
    enrolling = null;
    navStack = [];
    activeTab = '';
    lastFailedAction = null;
    activeWriteKeys.clear();
    customerFilter = defaultCustomerFilter();
    itemFilter = defaultItemFilter();
    mallFilter = defaultMallFilter();
    customerCache = [];
    employeeCache = [];
    ownerCache = [];
    permissionMeta = null;
    if (clearDevice) {
      accessInfo = null;
      try { deviceBridge()?.clear?.(); } catch { /* ignore */ }
    }
  }

  async function ensureSession() {
    if (sessionId) return sessionId;
    if (enrolling) return enrolling;
    enrolling = (async () => {
      const bridge = deviceBridge();
      if (!bridge) throw new Error('当前环境缺少安全设备签名支持，请在受信任客户端或带签名桥接环境中使用');
      const { challenge } = await api('/app/crm/session/challenge', { method: 'POST' });
      const payload = bridge.attest(challenge);
      const enrolled = await api('/app/crm/session/enroll', { method: 'POST', body: payload });
      sessionId = enrolled.session || 'fixture';
      bridge.activate?.(sessionId);
      return sessionId;
    })();
    try {
      return await enrolling;
    } finally {
      enrolling = null;
    }
  }

  async function signedFetch(method, subPath, body = null, { contentType = 'application/json', writeKey = '', rawResponse = false } = {}) {
    await ensureSession();
    const bridge = deviceBridge();
    const fullPath = `/api/app/crm${subPath}`;
    let bytes;
    if (body == null) {
      bytes = new Uint8Array(0);
    } else if (body instanceof Uint8Array) {
      bytes = body;
    } else if (body instanceof ArrayBuffer) {
      bytes = new Uint8Array(body);
    } else if (typeof body === 'string') {
      bytes = new TextEncoder().encode(body);
    } else {
      bytes = new TextEncoder().encode(JSON.stringify(body));
    }
    const digest = await sha256Hex(bytes);
    const proofRaw = bridge.proof(method, fullPath, digest, writeKey || '');
    const proof = typeof proofRaw === 'string' ? JSON.parse(proofRaw) : proofRaw;
    const headers = {
      Authorization: `Bearer ${token()}`,
      'X-Pandora-App-Session': proof.session || sessionId,
      'X-Pandora-App-Nonce': proof.nonce,
      'X-Pandora-App-Signature': proof.signature
    };
    if (writeKey) headers['X-Pandora-Write-Key'] = writeKey;
    if (body != null && contentType) headers['Content-Type'] = contentType;

    let res;
    try {
      res = await fetch(`${apiBase}/app/crm${subPath}`, {
        method,
        headers,
        body: body == null ? undefined : bytes
      });
    } catch (netErr) {
      throw Object.assign(new Error('连接服务失败，请检查网络后重试。'), { status: 0 });
    }

    if (rawResponse) {
      if (!res.ok) {
        const text = await res.text().catch(() => '');
        let parsed = null;
        try { parsed = JSON.parse(text); } catch { /* ignore */ }
        const err = new Error(parsed?.error || `请求失败 (${res.status})`);
        err.code = parsed?.code;
        err.status = res.status;
        throw err;
      }
      return res;
    }

    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { /* ignore */ }
    if (!res.ok) {
      const err = new Error(data?.error || `请求失败 (${res.status})`);
      err.code = data?.code;
      err.status = res.status;
      throw err;
    }
    return data;
  }

  function topTabs() {
    const tabs = availableTabs();
    if (!tabs.length) return '';
    return `<div class="segmented crm-primary-tabs" role="tablist" aria-label="客户管理模块">${tabs.map(([id, label, act]) =>
      `<button class="segment ${activeTab === id ? 'is-active' : ''}" role="tab" aria-selected="${activeTab === id}" data-action="crm-${act}" data-id="">${value(label)}</button>`
    ).join('')}</div>`;
  }

  function markup() {
    return `${topTabs()}${rendered.body || '<p class="crm-empty" role="status">正在加载客户管理…</p>'}`;
  }

  function mount(container) {
    rootEl = container || document.getElementById('crm-root');
    if (!rootEl) return;
    const focusedQuery = document.activeElement?.matches?.('[data-crm-query]') ? document.activeElement : null;
    const selStart = focusedQuery?.selectionStart ?? null;
    const selEnd = focusedQuery?.selectionEnd ?? null;
    rootEl.innerHTML = markup();
    try {
      rendered.bind?.(rootEl);
    } catch { /* ignore bind error */ }
    if (focusedQuery) {
      const nextInput = rootEl.querySelector('[data-crm-query]');
      if (nextInput) {
        nextInput.focus({ preventScroll: true });
        if (selStart !== null && nextInput.setSelectionRange) {
          nextInput.setSelectionRange(selStart, selEnd);
        }
      }
    }
  }

  function showPage(heading, body, bind = null) {
    rendered = { heading, body, bind };
    if (rootEl && document.body.contains(rootEl)) {
      mount(rootEl);
    } else {
      refresh();
    }
  }

  function pushNav(entry) {
    const top = navStack.at(-1);
    if (top && top.name === entry.name && (top.id || '') === (entry.id || '')) return;
    if (['customers', 'service-items', 'mall-orders', 'handover'].includes(entry.name)) {
      navStack = [entry];
    } else {
      navStack.push(entry);
    }
  }

  function listErrorMessage(error) {
    if (error?.code === 'INVALID_FILTER') return '筛选条件无效，请检查选项和日期范围或重置筛选。';
    if (error?.status === 400) return '列表请求未通过校验（400），请重置筛选后重试。';
    if (error?.status === 0) return '暂时无法连接服务，请检查网络后重试。';
    if (error?.status === 403) return '当前账号没有访问这些数据的权限。';
    if (error?.status) return '列表加载失败（' + error.status + '），请稍后重试。';
    if (!deviceBridge()) return '请使用已授权的潘多拉安卓 App 访问客户管理。';
    return '无法完成设备验证或加载列表，请重试。';
  }

  function showError(heading, error, retryName, retryId) {
    if (error?.code === 'APP_AUTH') {
      sessionId = '';
      lastFailedAction = { name: retryName, id: retryId };
      showPage(heading, `<div class="crm-section crm-error-card">
        <p class="crm-error" role="alert">${value('App 授权已失效，请重新授权后重试。')}</p>
        <div class="crm-toolbar">${control('重新授权并重试', 'reauth', '', 'primary-button')}</div>
      </div>`);
      return;
    }
    const isList = ['customers', 'service-items', 'mall-orders'].includes(retryName);
    const canReset = isList && error?.status === 400;
    showPage(heading, `<div class="crm-section crm-error-card">
      <p class="crm-error" role="alert">${value(isList ? listErrorMessage(error) : error?.message || '加载失败')}</p>
      <div class="crm-toolbar">
        ${canReset ? control('重置筛选', 'reset-list', retryName, 'primary-button') : control('重试', retryName, retryId || '', 'primary-button')}
        ${navStack.length > 1 ? control('返回', 'back', '', 'soft-button') : ''}
      </div>
    </div>`);
  }

  function dismiss() {
    navStack = [];
    activeWriteKeys.clear();
  }

  function back() {
    if (navStack.length <= 1) {
      navStack = [];
      return false;
    }
    navStack.pop();
    const prev = navStack.at(-1);
    if (!prev) return false;
    void runAction(prev.name, prev.id, true);
    return true;
  }

  async function enter() {
    if (!accessInfo) await updateAccess();
    const tabs = availableTabs();
    if (!tabs.length) {
      rendered = { heading: '客户管理', body: '<p class="crm-empty">当前账号未分配客户管理或授权交接权限。</p>', bind: null };
      mount();
      return;
    }
    const targetAct = tabs[0][2];
    const currentTop = navStack.at(-1);
    if (currentTop) {
      return runAction(currentTop.name, currentTop.id, true);
    }
    return action(targetAct, '');
  }

  async function ensureEmployees() {
    try {
      employeeCache = await signedFetch('GET', '/employees');
    } catch {
      employeeCache = [];
    }
    return employeeCache;
  }

  async function ensureOwners() {
    try {
      ownerCache = await signedFetch('GET', '/customer-owners');
    } catch {
      ownerCache = [];
    }
    return ownerCache;
  }

  async function ensureCustomersForPicker() {
    if (!canCustomers()) return [];
    try {
      const res = await signedFetch('POST', '/customers/query', { page: 1, size: 100 });
      customerCache = Array.isArray(res?.items) ? res.items : (Array.isArray(res) ? res : []);
    } catch {
      customerCache = [];
    }
    return customerCache;
  }

  function writeKeyFor(keyName) {
    if (!activeWriteKeys.has(keyName)) activeWriteKeys.set(keyName, randomWriteKey());
    return activeWriteKeys.get(keyName);
  }

  function clearWriteKey(keyName) {
    activeWriteKeys.delete(keyName);
  }

  function pagerHtml(result, pageActionPrefix) {
    const page = result?.page || 1;
    const totalPages = Math.max(1, result?.totalPages || 1);
    const total = result?.total ?? (result?.items?.length || 0);
    if (total <= 0) return '';
    return `<div class="crm-pager"><div class="crm-pager-bar">
      <span class="crm-pager-info">第 ${page} / ${totalPages} 页 · 共 ${total} 条</span>
      <div class="crm-pager-btns">
        <button class="soft-button" ${page <= 1 ? 'disabled' : ''} data-action="crm-${pageActionPrefix}-prev">上一页</button>
        <button class="soft-button" ${page >= totalPages ? 'disabled' : ''} data-action="crm-${pageActionPrefix}-next">下一页</button>
      </div>
    </div></div>`;
  }

  // Only omit empty optional filters. The same bytes must be signed and sent.
  function listQuery(filters) {
    const body = { ...filters };
    for (const key of ['customerType', 'customerTier', 'businessKind', 'businessStatus',
      'orderStatus', 'paymentStatus', 'dateFrom', 'dateTo']) {
      if (body[key] === '') delete body[key];
    }
    return body;
  }

  function hasActiveFilter(obj, defaults = {}) {
    return Object.entries(obj).some(([k, v]) => !['page', 'size'].includes(k) && Boolean(v) && v !== defaults[k]);
  }

  // ======================== 1. 客户档案 ========================

  async function loadCustomersList(skipPush = false) {
    activeTab = 'customers';
    if (!skipPush) {
      pushNav({ name: 'customers', id: '' });
      showPage('客户档案', '<p class="crm-empty" role="status">正在加载客户档案…</p>');
    }
    try {
      const result = await signedFetch('POST', '/customers/query', listQuery(customerFilter));
      const items = Array.isArray(result) ? result : (result?.items || []);
      const total = Array.isArray(result) ? items.length : (result?.total ?? items.length);
      const filtered = hasActiveFilter(customerFilter);
      const countText = filtered ? `筛选结果 ${total} 条` : `共 ${total} 条`;

      const toolbar = `<div class="crm-toolbar">
        ${control('录入客户', 'new-customer', '', 'primary-button')}
        ${control('导出台账 Excel', 'export-ledger', '', 'soft-button')}
      </div>`;

      const filters = `<form class="crm-filter-card" data-crm-customer-filter>
        <label class="search-field">
          <input type="search" name="keyword" data-crm-query value="${value(customerFilter.keyword)}" placeholder="搜索客户姓名、手机号、公司、部门或编号">
        </label>
        <div class="crm-filters">
          <label>客户类型<select name="customerType">
            <option value="">全部类型</option>
            <option value="PERSON" ${customerFilter.customerType === 'PERSON' ? 'selected' : ''}>个人</option>
            <option value="COMPANY" ${customerFilter.customerType === 'COMPANY' ? 'selected' : ''}>企业</option>
          </select></label>
          <label>客户分级<select name="customerTier">
            <option value="">全部分级</option>
            <option value="NORMAL" ${customerFilter.customerTier === 'NORMAL' ? 'selected' : ''}>普通客户</option>
            <option value="VIP" ${customerFilter.customerTier === 'VIP' ? 'selected' : ''}>VIP</option>
            ${canConfidential() ? `<option value="CONFIDENTIAL" ${customerFilter.customerTier === 'CONFIDENTIAL' ? 'selected' : ''}>机密客户</option>` : ''}
          </select></label>
          <label class="crm-check"><input type="checkbox" name="expiringOnly" ${customerFilter.expiringOnly ? 'checked' : ''}>仅看 30 天内到期会员</label>
        </div>
        <div class="crm-filter-summary">
          <span data-crm-result-count>${countText}</span>
          ${filtered ? '<button type="button" class="text-button" data-crm-reset-filters>重置筛选</button>' : ''}
        </div>
      </form>`;

      const list = items.length ? `<div data-crm-list>${items.map(c => {
        const tierCls = c.tier === 'CONFIDENTIAL' ? 'crm-badge--secret' : (c.tier === 'VIP' ? 'crm-badge--vip' : '');
        const grantsText = (c.grantedUsers || []).map(g => g.name).join('、') || c.ownerName || '未单独授权';
        return `<button type="button" class="crm-item-card" data-action="crm-customer" data-id="${value(c.id)}">
          <div class="crm-item-head">
            <b>${value(c.name)}</b>
            <span class="crm-badge ${tierCls}">${CUSTOMER_TIERS[c.tier] || '普通客户'}</span>
            <span class="crm-badge">${CUSTOMER_TYPES[c.type] || '个人'}</span>
            ${c.hasExpiringMembership ? '<span class="crm-badge crm-badge--warn">即将到期</span>' : ''}
          </div>
          <p class="crm-item-note">负责部门：${value(c.department || '公共池')} · 授权跟进：${value(grantsText)}${c.phone ? ' · ' + value(c.phone) : ''}</p>
        </button>`;
      }).join('')}</div>` : '<p class="crm-empty">没有符合条件的记录</p>';

      const pager = pagerHtml(result, 'cust-page');
      showPage('客户档案', `${toolbar}${filters}${list}${pager}`, root => {
        const form = root.querySelector('[data-crm-customer-filter]');
        let timer = null;
        const apply = () => {
          customerFilter = {
            ...customerFilter,
            page: 1,
            keyword: form.querySelector('[name=keyword]').value.trim(),
            customerType: form.querySelector('[name=customerType]').value,
            customerTier: form.querySelector('[name=customerTier]').value,
            expiringOnly: form.querySelector('[name=expiringOnly]').checked
          };
          void loadCustomersList(true);
        };
        form.querySelector('[name=keyword]')?.addEventListener('input', () => {
          clearTimeout(timer);
          timer = setTimeout(apply, 220);
        });
        form.addEventListener('submit', e => { e.preventDefault(); apply(); });
        form.querySelector('[name=customerType]')?.addEventListener('change', apply);
        form.querySelector('[name=customerTier]')?.addEventListener('change', apply);
        form.querySelector('[name=expiringOnly]')?.addEventListener('change', apply);
        root.querySelector('[data-crm-reset-filters]')?.addEventListener('click', () => {
          customerFilter = defaultCustomerFilter();
          void loadCustomersList(true);
        });
      });
    } catch (error) {
      showError('客户档案', error, 'customers', '');
    }
  }

  async function loadCustomerDetail(id, skipPush = false) {
    activeTab = 'customers';
    if (!skipPush) pushNav({ name: 'customer', id });
    showPage('客户详情', '<p class="crm-empty" role="status">正在加载客户详情…</p>');
    try {
      const detail = await signedFetch('GET', `/customers/${encodeURIComponent(id)}`);
      const c = detail.customer || {};
      const stats = detail.stats || {};
      const memberships = detail.memberships || [];
      const entitlements = detail.entitlements || [];
      const usage = detail.usage || [];
      const serviceItems = detail.serviceItems || (detail.business || []).filter(b => b.kind !== 'MALL_ORDER');
      const mallOrders = detail.mallOrders || (detail.business || []).filter(b => b.kind === 'MALL_ORDER');

      const grantsNames = (c.grantedUsers && c.grantedUsers.length)
        ? c.grantedUsers.map(u => u.name).join('、')
        : (c.ownerName ? `${c.ownerName}` : '未单独授权');

      const toolbar = `<div class="crm-toolbar">
        ${control('‹ 返回列表', 'customers', '', 'soft-button')}
        ${control('编辑资料', 'edit-customer', id, 'soft-button')}
        ${control('新增会员', 'new-membership', id, 'soft-button')}
        ${canServiceItems() ? control('登记事项', 'new-service-item', id, 'primary-button') : ''}
      </div>`;

      const facts = `<section class="crm-section">
        <header><h3>${value(c.name)}</h3><span class="crm-badge">${CUSTOMER_TYPES[c.type] || c.type}</span><span class="crm-badge">${CUSTOMER_TIERS[c.tier] || '普通客户'}</span></header>
        <dl class="crm-facts">
          <div><dt>负责部门</dt><dd>${value(c.department || '公共池')}</dd></div>
          <div><dt>授权跟进人</dt><dd>${value(grantsNames)}</dd></div>
          <div><dt>联系电话</dt><dd>${value(c.phone || '未填写')}</dd></div>
          <div><dt>公司/机构</dt><dd>${value(c.company || '未填写')}</dd></div>
          ${c.ownerName ? `<div><dt>主要经办</dt><dd>${value(c.ownerName)}</dd></div>` : ''}
          <div><dt>备注</dt><dd>${value(c.notes || '无')}</dd></div>
        </dl>
      </section>`;

      const statsCards = `<div class="crm-overview-grid">
        <div class="crm-overview-card"><span>服务事项</span><strong>${serviceItems.length}</strong><small>已完成 ${stats.completedBusinessCount ?? 0}</small></div>
        <div class="crm-overview-card"><span>会员权益</span><strong>${stats.usedEntitlements ?? 0} / ${stats.totalEntitlements ?? 0}</strong><small>已核销 / 总额</small></div>
        ${stats.receivedTotal != null ? `<div class="crm-overview-card"><span>累计实收</span><strong>¥${fmtMoney(stats.receivedTotal)}</strong><small>已确认收款，未扣退款</small></div>` : ''}
      </div>`;

      const memberSection = `<section class="crm-section">
        <header><h3>会员资格 (${memberships.length})</h3></header>
        ${memberships.length ? memberships.map(m => {
          const mEnts = entitlements.filter(e => e.membershipId === m.id);
          const showSaved = m.savedAmount !== null && m.savedAmount !== undefined;
          const showLottery = m.activityCount != null || m.missedPrizeCount != null;
          return `<div class="crm-entitlement">
            <div class="crm-item-head">
              <b>${value(m.tier)} · ${MEMBERSHIP_KIND_LABELS[m.kind] || m.kind}</b>
              <span class="crm-badge ${m.active ? '' : 'crm-badge--warn'}">${m.active ? '生效中' : '已停用'}</span>
              ${control('编辑', 'edit-membership', `${id}::${m.id}`, 'text-button')}
              ${control('新增权益', 'new-entitlement', `${id}::${m.id}`, 'text-button')}
            </div>
            <p class="crm-item-note">有效期：${value(m.startsOn || '')} 至 ${value(m.endsOn || '')}${m.notes ? ' · ' + value(m.notes) : ''}</p>
            <dl class="crm-facts">
              ${showSaved ? `<div><dt>返还/已省金额</dt><dd>¥${fmtMoney(m.savedAmount)}</dd></div>` : ''}
              ${showLottery ? `<div><dt>抽奖与活动次数</dt><dd>${m.activityCount ?? 0} 次</dd></div><div><dt>未中奖次数</dt><dd>${m.missedPrizeCount ?? 0} 次</dd></div>` : ''}
            </dl>
            ${mEnts.map(e => `<div class="crm-usage-row">
              <div><b>${value(e.name)}</b> · 已用 ${e.used} / ${e.quantity}</div>
              <div class="crm-usage-actions">${e.used < e.quantity ? control('核销', 'redeem', `${id}::${e.id}::${e.quantity - e.used}::${m.startsOn || ''}`, 'soft-button') : '<span class="crm-item-note">已核销完毕</span>'}</div>
            </div>`).join('')}
          </div>`;
        }).join('') : '<p class="crm-empty">暂无会员资格</p>'}
      </section>`;

      const usageSection = `<section class="crm-section">
        <header><h3>权益核销记录 (${usage.length})</h3></header>
        ${usage.length ? usage.map(u => `<div class="crm-usage-row ${u.voided ? 'is-voided' : ''}">
          <div><b>${value(u.usedOn)}</b> · ${u.quantity} 次 · ${USAGE_SERVICE_STATUS[u.serviceStatus] || u.serviceStatus || '已完成'}${u.notes ? ' · ' + value(u.notes) : ''}</div>
          ${!u.voided ? `<div class="crm-usage-actions">
            ${u.serviceStatus !== 'COMPLETED' ? control('标记完成', 'complete-usage', `${id}::${u.id}`, 'text-button') : ''}
            ${control('撤销', 'void-usage', `${id}::${u.id}`, 'text-button')}
          </div>` : `<small>已撤销：${value(u.voidReason || '')}</small>`}
        </div>`).join('') : '<p class="crm-empty">暂无核销记录</p>'}
      </section>`;

      const bizSection = `<section class="crm-section">
        <header><h3>关联服务事项 (${serviceItems.length})</h3></header>
        ${serviceItems.length ? serviceItems.map(b => `<button type="button" class="crm-item-card" data-action="crm-service-item" data-id="${value(b.id)}">
          <div class="crm-item-head"><b>${value(b.title)}</b><span class="crm-badge">${KIND_LABELS[b.kind] || b.kind}</span><span class="crm-badge">${STATUS_LABELS[b.status] || b.status}</span></div>
          <p class="crm-item-note">${value(b.itemNumber || b.id)} · ${value(b.businessDate)}</p>
        </button>`).join('') : '<p class="crm-empty">暂无关联服务事项</p>'}
      </section>
      <section class="crm-section">
        <header><h3>关联商城订单 (${mallOrders.length})</h3></header>
        ${mallOrders.length ? mallOrders.map(o => `<button type="button" class="crm-item-card" data-action="crm-mall-order" data-id="${value(o.id)}">
          <div class="crm-item-head"><b>${value(o.title)}</b><span class="crm-badge">${STATUS_LABELS[o.status] || o.status}</span></div>
          <p class="crm-item-note">${value(o.businessDate)} · 线上商城订单</p>
        </button>`).join('') : '<p class="crm-empty">暂无商城订单</p>'}
      </section>`;

      showPage('客户详情', `${toolbar}${facts}${statsCards}${memberSection}${usageSection}${bizSection}`);
    } catch (error) {
      showError('客户详情', error, 'customer', id);
    }
  }

  async function showCustomerForm(customerId = '') {
    activeTab = 'customers';
    pushNav({ name: customerId ? 'edit-customer' : 'new-customer', id: customerId });
    showPage(customerId ? '编辑客户档案' : '录入客户档案', '<p class="crm-empty" role="status">正在准备表单…</p>');
    try {
      let existing = null;
      if (customerId) {
        const d = await signedFetch('GET', `/customers/${encodeURIComponent(customerId)}`);
        existing = d.customer;
      }
      const assignees = canHandover() ? await ensureOwners() : [];
      const currentGrantIds = new Set((existing?.grantedUsers || []).map(u => u.id));
      const writeKey = writeKeyFor(`cust:${customerId || 'new'}`);

      const html = `<div class="crm-toolbar">${control(customerId ? '返回客户详情' : '返回客户列表', customerId ? 'customer' : 'customers', customerId, 'soft-button')}</div>
        <form class="crm-form crm-section" data-crm-customer-form>
          <label>客户姓名 / 名称<input name="name" required maxlength="100" value="${value(existing?.name || '')}"></label>
          <label>客户类型<select name="type">
            <option value="PERSON" ${(existing?.type || 'PERSON') === 'PERSON' ? 'selected' : ''}>个人</option>
            <option value="COMPANY" ${existing?.type === 'COMPANY' ? 'selected' : ''}>企业</option>
          </select></label>
          <label>客户分级<select name="tier">
            <option value="NORMAL" ${(existing?.tier || 'NORMAL') === 'NORMAL' ? 'selected' : ''}>普通客户</option>
            <option value="VIP" ${existing?.tier === 'VIP' ? 'selected' : ''}>VIP</option>
            ${canConfidential() || existing?.tier === 'CONFIDENTIAL' ? `<option value="CONFIDENTIAL" ${existing?.tier === 'CONFIDENTIAL' ? 'selected' : ''}>机密客户</option>` : ''}
          </select></label>
          ${accessInfo?.managementWrite ? `<label>负责部门<input name="department" maxlength="60" value="${value(existing?.department || user()?.department || '')}" placeholder="留空表示公共池"></label>` : ''}
          <label>联系电话<input name="phone" maxlength="40" value="${value(existing?.phone || '')}" placeholder="可选，用于防重复校验与商城匹配"></label>
          <div data-crm-dup></div>
          <label>公司/机构<input name="company" maxlength="150" value="${value(existing?.company || '')}"></label>
          <label>备注<textarea name="notes" rows="3" maxlength="1000">${value(existing?.notes || '')}</textarea></label>
          ${canHandover() && assignees.length ? `<fieldset><legend>授权跟进人（多选）</legend>
            ${assignees.map(u => `<label class="crm-check"><input type="checkbox" name="grantedUserIds" value="${value(u.id)}" ${currentGrantIds.has(u.id) ? 'checked' : ''}>${value(u.name)}${u.department ? ` (${value(u.department)})` : ''}</label>`).join('')}
          </fieldset>` : ''}
          <p class="crm-error" role="alert" data-crm-form-error></p>
          <div class="crm-toolbar"><button type="submit" class="primary-button">保存</button></div>
        </form>`;

      showPage(customerId ? '编辑客户档案' : '录入客户档案', html, root => {
        const form = root.querySelector('[data-crm-customer-form]');
        const dupBox = form.querySelector('[data-crm-dup]');
        const errEl = form.querySelector('[data-crm-form-error]');
        const checkDup = async () => {
          const phone = form.querySelector('[name=phone]').value.trim();
          const company = form.querySelector('[name=company]').value.trim();
          if (!phone && !company) { dupBox.innerHTML = ''; return; }
          try {
            const res = await signedFetch('POST', '/customers/check-duplicate', { phone, company, excludeId: customerId || null });
            if (res?.hasDuplicate) {
              const names = (res.accessibleMatches || []).map(m => `${m.name} (${m.phone || m.company || ''})`).join('、');
              dupBox.innerHTML = `<div class="crm-dup-banner">检测到已有相似客户档案：${value(names || `存在 ${res.hiddenCount || 1} 条受保护相似档案`)}</div>`;
            } else {
              dupBox.innerHTML = '';
            }
          } catch { dupBox.innerHTML = ''; }
        };
        form.querySelector('[name=phone]')?.addEventListener('blur', checkDup);
        form.querySelector('[name=company]')?.addEventListener('blur', checkDup);
        form.addEventListener('submit', async e => {
          e.preventDefault();
          errEl.textContent = '';
          const payload = {
            name: form.querySelector('[name=name]').value.trim(),
            type: form.querySelector('[name=type]').value,
            tier: form.querySelector('[name=tier]').value,
            department: form.querySelector('[name=department]') ? form.querySelector('[name=department]').value.trim() : null,
            phone: form.querySelector('[name=phone]').value.trim(),
            company: form.querySelector('[name=company]').value.trim(),
            notes: form.querySelector('[name=notes]').value.trim(),
            grantedUserIds: form.querySelectorAll('[name=grantedUserIds]').length
              ? Array.from(form.querySelectorAll('[name=grantedUserIds]:checked')).map(el => el.value)
              : null
          };
          try {
            if (customerId) {
              await signedFetch('PUT', `/customers/${encodeURIComponent(customerId)}`, payload);
              clearWriteKey(`cust:${customerId}`);
              await loadCustomerDetail(customerId, true);
            } else {
              const res = await signedFetch('POST', '/customers', payload, { writeKey });
              clearWriteKey('cust:new');
              await loadCustomerDetail(res.id, false);
            }
          } catch (error) {
            errEl.textContent = error.message || '保存失败';
          }
        });
      });
    } catch (error) {
      showError('客户表单', error, customerId ? 'edit-customer' : 'new-customer', customerId);
    }
  }

  async function showMembershipForm(arg) {
    const [customerId, membershipId = ''] = String(arg).split('::');
    activeTab = 'customers';
    pushNav({ name: membershipId ? 'edit-membership' : 'new-membership', id: arg });
    try {
      let existing = null;
      let templates = [];
      if (membershipId) {
        const d = await signedFetch('GET', `/customers/${encodeURIComponent(customerId)}`);
        existing = (d.memberships || []).find(m => m.id === membershipId);
      } else {
        try { templates = await signedFetch('GET', '/membership-templates'); } catch { templates = []; }
      }
      const writeKey = writeKeyFor(`mem:${customerId}:${membershipId || 'new'}`);
      const today = dateKey();
      const html = `<div class="crm-toolbar">${control('返回客户详情', 'customer', customerId, 'soft-button')}</div>
        <form class="crm-form crm-section" data-crm-membership-form>
          ${templates.length ? `<label>快速套用模板<select name="template">
            <option value="">自定义填写</option>
            ${templates.map(t => `<option value="${value(t.code)}">${value(t.label)}</option>`).join('')}
          </select></label>` : ''}
          <label>会员类型<select name="kind" ${existing ? 'disabled' : ''}>
            ${Object.entries(MEMBERSHIP_KIND_LABELS).map(([k, lbl]) => `<option value="${k}" ${existing?.kind === k ? 'selected' : ''}>${lbl}</option>`).join('')}
          </select></label>
          <label>会员等级 / 名称<input name="tier" required maxlength="60" value="${value(existing?.tier || '')}" placeholder="如 年度金卡 / 演出年卡"></label>
          <label>生效日期<input type="date" name="startsOn" required value="${value(existing?.startsOn || today)}"></label>
          <label>到期日期<input type="date" name="endsOn" required value="${value(existing?.endsOn || `${Number(today.slice(0, 4)) + 1}${today.slice(4)}`)}"></label>
          <label class="crm-check"><input type="checkbox" name="active" ${existing ? (existing.active ? 'checked' : '') : 'checked'}>有效启用</label>
          <label>备注<textarea name="notes" rows="2">${value(existing?.notes || '')}</textarea></label>
          <p class="crm-error" role="alert" data-crm-form-error></p>
          <div class="crm-toolbar"><button type="submit" class="primary-button">保存</button></div>
        </form>`;

      showPage(membershipId ? '编辑会员资格' : '新增会员资格', html, root => {
        const form = root.querySelector('[data-crm-membership-form]');
        const errEl = form.querySelector('[data-crm-form-error]');
        let tplEnts = null;
        form.querySelector('[name=template]')?.addEventListener('change', e => {
          const t = templates.find(item => item.code === e.target.value);
          if (!t) { tplEnts = null; return; }
          form.querySelector('[name=kind]').value = t.kind;
          form.querySelector('[name=tier]').value = t.tier;
          tplEnts = t.defaultEntitlements || null;
        });
        form.addEventListener('submit', async e => {
          e.preventDefault();
          errEl.textContent = '';
          const payload = {
            kind: form.querySelector('[name=kind]').value,
            tier: form.querySelector('[name=tier]').value.trim(),
            startsOn: form.querySelector('[name=startsOn]').value,
            endsOn: form.querySelector('[name=endsOn]').value,
            active: form.querySelector('[name=active]').checked,
            notes: form.querySelector('[name=notes]').value.trim(),
            initialEntitlements: membershipId ? null : tplEnts
          };
          try {
            if (membershipId) {
              await signedFetch('PUT', `/customers/${encodeURIComponent(customerId)}/memberships/${encodeURIComponent(membershipId)}`, payload);
            } else {
              await signedFetch('POST', `/customers/${encodeURIComponent(customerId)}/memberships`, payload, { writeKey });
            }
            clearWriteKey(`mem:${customerId}:${membershipId || 'new'}`);
            await loadCustomerDetail(customerId, true);
          } catch (error) { errEl.textContent = error.message || '保存失败'; }
        });
      });
    } catch (error) {
      showError('会员表单', error, membershipId ? 'edit-membership' : 'new-membership', arg);
    }
  }

  async function showEntitlementForm(arg) {
    const [customerId, membershipId] = String(arg).split('::');
    activeTab = 'customers';
    pushNav({ name: 'new-entitlement', id: arg });
    const writeKey = writeKeyFor(`ent:${arg}`);
    showPage('新增会员权益', `<div class="crm-toolbar">${control('返回客户详情', 'customer', customerId, 'soft-button')}</div>
      <form class="crm-form crm-section" data-crm-ent-form>
        <label>权益名称<input name="name" required maxlength="80" placeholder="如 演出选座 / 专属参访"></label>
        <label>可用次数<input type="number" name="quantity" required min="1" max="1000" value="1"></label>
        <p class="crm-error" role="alert" data-crm-form-error></p>
        <div class="crm-toolbar"><button type="submit" class="primary-button">保存</button></div>
      </form>`, root => {
      const form = root.querySelector('[data-crm-ent-form]');
      form.addEventListener('submit', async e => {
        e.preventDefault();
        try {
          await signedFetch('POST', `/customers/${encodeURIComponent(customerId)}/memberships/${encodeURIComponent(membershipId)}/entitlements`, {
            name: form.querySelector('[name=name]').value.trim(),
            quantity: Number(form.querySelector('[name=quantity]').value)
          }, { writeKey });
          clearWriteKey(`ent:${arg}`);
          await loadCustomerDetail(customerId, true);
        } catch (error) {
          form.querySelector('[data-crm-form-error]').textContent = error.message || '保存失败';
        }
      });
    });
  }

  async function showRedeemForm(arg) {
    const [customerId, entId, remainStr, minDate = ''] = String(arg).split('::');
    const remain = Math.max(1, Number(remainStr) || 1);
    activeTab = 'customers';
    pushNav({ name: 'redeem', id: arg });
    const writeKey = writeKeyFor(`use:${customerId}:${entId}`);
    showPage('核销会员权益', `<div class="crm-toolbar">${control('返回客户详情', 'customer', customerId, 'soft-button')}</div>
      <form class="crm-form crm-section" data-crm-usage-form>
        <label>使用日期<input type="date" name="usedOn" required ${minDate ? `min="${value(minDate)}"` : ''} value="${dateKey()}"></label>
        <label>核销次数（剩余 ${remain} 次）<input type="number" name="quantity" required min="1" max="${remain}" value="1"></label>
        <label>服务状态<select name="serviceStatus">
          <option value="COMPLETED">已完成</option>
          <option value="IN_PROGRESS">服务中</option>
          <option value="SCHEDULED">待安排</option>
        </select></label>
        <label>核销备注<input name="notes" maxlength="200" placeholder="可选"></label>
        <p class="crm-error" role="alert" data-crm-form-error></p>
        <div class="crm-toolbar"><button type="submit" class="primary-button">确认核销</button></div>
      </form>`, root => {
      const form = root.querySelector('[data-crm-usage-form]');
      form.addEventListener('submit', async e => {
        e.preventDefault();
        try {
          await signedFetch('POST', `/customers/${encodeURIComponent(customerId)}/entitlements/${encodeURIComponent(entId)}/usage`, {
            usedOn: form.querySelector('[name=usedOn]').value,
            quantity: Number(form.querySelector('[name=quantity]').value),
            serviceStatus: form.querySelector('[name=serviceStatus]').value,
            notes: form.querySelector('[name=notes]').value.trim()
          }, { writeKey });
          clearWriteKey(`use:${customerId}:${entId}`);
          await loadCustomerDetail(customerId, true);
        } catch (error) {
          form.querySelector('[data-crm-form-error]').textContent = error.message || '核销失败';
        }
      });
    });
  }

  // ======================== 2. 事项登记 (Service Items SX-) ========================

  async function loadServiceItemsList(skipPush = false) {
    activeTab = 'serviceItems';
    if (!skipPush) {
      pushNav({ name: 'service-items', id: '' });
      showPage('事项登记', '<p class="crm-empty" role="status">正在加载服务事项…</p>');
    }
    try {
      const [overview, pageRes] = await Promise.all([
        signedFetch('GET', '/overview/service-items').catch(() => []),
        signedFetch('POST', '/service-items/query', listQuery(itemFilter))
      ]);
      const items = pageRes?.items || [];
      const total = pageRes?.total ?? items.length;
      const filtered = hasActiveFilter(itemFilter);
      const countText = filtered ? `筛选结果 ${total} 条` : `共 ${total} 条`;

      const cards = SERVICE_KIND_KEYS.map(kind => {
        const row = (overview || []).find(o => o.kind === kind) || { total: 0, planned: 0, inProgress: 0, completed: 0 };
        return `<div class="crm-overview-card"><span>${KIND_LABELS[kind]}</span><strong>${row.total ?? 0}</strong><small>进行中 ${row.inProgress ?? 0} · 完成 ${row.completed ?? 0}</small></div>`;
      }).join('');

      const toolbar = `<div class="crm-toolbar">
        ${control('登记事项', 'new-service-item', '', 'primary-button')}
      </div>`;

      const filters = `<form class="crm-filter-card" data-crm-item-filter>
        <label class="search-field">
          <input type="search" name="keyword" data-crm-query value="${value(itemFilter.keyword)}" placeholder="搜索事项编号(SX-)、标题、部门或经办人">
        </label>
        <div class="crm-filters">
          <label>事项分类<select name="businessKind">
            <option value="">全部分类</option>
            ${SERVICE_KIND_KEYS.map(k => `<option value="${k}" ${itemFilter.businessKind === k ? 'selected' : ''}>${KIND_LABELS[k]}</option>`).join('')}
          </select></label>
          <label>交付状态<select name="businessStatus">
            <option value="">全部状态</option>
            ${Object.entries(STATUS_LABELS).map(([k, v]) => `<option value="${k}" ${itemFilter.businessStatus === k ? 'selected' : ''}>${v}</option>`).join('')}
          </select></label>
          <label>开始日期<input type="date" name="dateFrom" value="${value(itemFilter.dateFrom)}"></label>
          <label>结束日期<input type="date" name="dateTo" value="${value(itemFilter.dateTo)}"></label>
        </div>
        <div class="crm-filter-summary">
          <span data-crm-result-count>${countText}</span>
          ${filtered ? '<button type="button" class="text-button" data-crm-reset-filters>重置筛选</button>' : ''}
        </div>
      </form>`;

      const list = items.length ? `<div data-crm-list>${items.map(b => `<button type="button" class="crm-item-card" data-action="crm-service-item" data-id="${value(b.id)}">
        <div class="crm-item-head">
          <b>${value(b.title)}</b>
          <span class="crm-badge">${KIND_LABELS[b.kind] || b.kind}</span>
          <span class="crm-badge">${STATUS_LABELS[b.status] || b.status}</span>
        </div>
        <p class="crm-item-note">${value(b.itemNumber || b.id)} · ${value(b.businessDate)} · 经办：${value(b.recordedByName || b.ownerName || '未指定')} · 客户：${value(b.customerName || '公开/多客事项')}</p>
      </button>`).join('')}</div>` : '<p class="crm-empty">没有符合条件的事项记录</p>';

      const pager = pagerHtml(pageRes, 'item-page');
      showPage('事项登记', `<div class="crm-overview-grid">${cards}</div>${toolbar}${filters}${list}${pager}`, root => {
        const form = root.querySelector('[data-crm-item-filter]');
        let timer = null;
        const apply = () => {
          itemFilter = {
            ...itemFilter,
            page: 1,
            keyword: form.querySelector('[name=keyword]').value.trim(),
            businessKind: form.querySelector('[name=businessKind]').value,
            businessStatus: form.querySelector('[name=businessStatus]').value,
            dateFrom: form.querySelector('[name=dateFrom]').value,
            dateTo: form.querySelector('[name=dateTo]').value
          };
          void loadServiceItemsList(true);
        };
        form.querySelector('[name=keyword]')?.addEventListener('input', () => {
          clearTimeout(timer);
          timer = setTimeout(apply, 220);
        });
        form.addEventListener('submit', e => { e.preventDefault(); apply(); });
        form.querySelectorAll('select, input[type=date]').forEach(el => el.addEventListener('change', apply));
        root.querySelector('[data-crm-reset-filters]')?.addEventListener('click', () => {
          itemFilter = defaultItemFilter();
          void loadServiceItemsList(true);
        });
      });
    } catch (error) {
      showError('事项登记', error, 'service-items', '');
    }
  }

  async function loadServiceItemDetail(id, skipPush = false) {
    activeTab = 'serviceItems';
    if (!skipPush) pushNav({ name: 'service-item', id });
    showPage('服务事项详情', '<p class="crm-empty" role="status">正在加载详情…</p>');
    try {
      const detail = await signedFetch('GET', `/service-items/${encodeURIComponent(id)}`);
      const b = detail.business || {};
      const parts = detail.participants || [];
      const payments = detail.payments || [];

      const toolbar = `<div class="crm-toolbar">
        ${control('‹ 返回列表', 'service-items', '', 'soft-button')}
        ${detail.canEdit ? control('编辑事项', 'edit-service-item', id, 'primary-button') : ''}
        ${detail.canEdit ? control('删除', 'delete-service-item', id, 'danger-button') : ''}
        ${detail.canViewCustomer && b.customerId ? control('查看客户档案', 'customer', b.customerId, 'soft-button') : ''}
      </div>`;

      const facts = `<section class="crm-section">
        <header><h3>${value(b.title)}</h3><span class="crm-badge">${KIND_LABELS[b.kind] || b.kind}</span><span class="crm-badge">${STATUS_LABELS[b.status] || b.status}</span></header>
        <dl class="crm-facts">
          <div><dt>事项编号</dt><dd>${value(b.itemNumber || b.id)}</dd></div>
          <div><dt>日期</dt><dd>${value(b.businessDate)}</dd></div>
          <div><dt>归属部门</dt><dd>${value(b.department || '公共/未分部门')}</dd></div>
          <div><dt>经办人</dt><dd>${value(b.recordedByName || b.ownerName || '未指定')}</dd></div>
          <div><dt>关联客户</dt><dd>${value(b.customerName || (b.customerId ? '受保护客户' : '公开/多客事项'))}</dd></div>
          <div><dt>协同参与</dt><dd>${value(parts.map(p => p.name).join('、') || '无')}</dd></div>
          <div><dt>说明</dt><dd>${value(b.notes || '无')}</dd></div>
        </dl>
      </section>`;

      const paySection = payments.length ? `<section class="crm-section">
        <header><h3>关联收款统计</h3></header>
        <dl class="crm-facts">${payments.map(p => `<div><dt>${REVENUE_STATUS_LABELS[p.status] || p.status}</dt><dd>¥${fmtMoney(p.amount)}</dd></div>`).join('')}</dl>
      </section>` : '';

      showPage('服务事项详情', `${toolbar}${facts}${paySection}`);
    } catch (error) {
      showError('服务事项详情', error, 'service-item', id);
    }
  }

  async function showServiceItemForm(arg = '') {
    // arg starts with 'edit:' when editing existing item, otherwise preselected customerId (or empty)
    const isEdit = String(arg).startsWith('edit:');
    const targetId = isEdit ? String(arg).slice(5) : '';
    const preCustomerId = isEdit ? '' : String(arg || '');
    activeTab = 'serviceItems';
    pushNav({ name: isEdit ? 'edit-service-item' : 'new-service-item', id: arg });
    showPage(isEdit ? '编辑服务事项' : '登记服务事项', '<p class="crm-empty" role="status">正在准备表单…</p>');
    try {
      const [detail, customers, emps] = await Promise.all([
        isEdit ? signedFetch('GET', `/service-items/${encodeURIComponent(targetId)}`) : Promise.resolve(null),
        ensureCustomersForPicker(),
        ensureEmployees()
      ]);
      const b = detail?.business || null;
      const selectedCustId = isEdit ? (b?.customerId || '') : preCustomerId;
      const selectedRecorder = b?.recordedBy || b?.ownerId || user()?.id || '';
      const partIds = new Set((detail?.participants || []).map(p => p.id));
      const writeKey = writeKeyFor(`item:${targetId || 'new'}`);

      const custOptions = (list, selected) => `<option value="">不关联特定客户（公开/多客事项）</option>${list.map(c => `<option value="${value(c.id)}" ${c.id === selected ? 'selected' : ''}>${value(c.name)}${c.phone ? ` (${value(c.phone)})` : ''}</option>`).join('')}`;
      const empCount = emps.length;
      const limitNote = empCount > MAX_PARTICIPANTS ? `（最多可选 ${MAX_PARTICIPANTS} 人）` : '';

      const html = `<div class="crm-toolbar">${control(isEdit ? '返回事项详情' : (preCustomerId ? '返回客户档案' : '返回事项列表'), isEdit ? 'service-item' : (preCustomerId ? 'customer' : 'service-items'), isEdit ? targetId : preCustomerId, 'soft-button')}</div>
        <form class="crm-form crm-section" data-crm-item-form>
          <label>事项分类<select name="kind" required>
            ${SERVICE_KIND_KEYS.map(k => `<option value="${k}" ${(b?.kind || 'TICKETING') === k ? 'selected' : ''}>${KIND_LABELS[k]}</option>`).join('')}
          </select></label>
          <label>事项标题<input name="title" required maxlength="150" value="${value(b?.title || '')}" placeholder="如：VIP 线下沙龙接待"></label>
          <label>事项日期<input type="date" name="businessDate" required value="${value(b?.businessDate || dateKey())}"></label>
          <label>状态<select name="status">
            ${Object.entries(STATUS_LABELS).map(([k, v]) => `<option value="${k}" ${(b?.status || 'PLANNED') === k ? 'selected' : ''}>${v}</option>`).join('')}
          </select></label>
          <div class="crm-picker">
            <label>关联客户（可选）<input type="search" data-crm-picker-search="customerId" placeholder="按客户姓名、手机号或公司过滤"></label>
            <p class="crm-picker-hint" data-crm-picker-hint="customerId">共 ${customers.length} 位可选客户，留空即为公开/多客事项</p>
            <select name="customerId">${custOptions(customers, selectedCustId)}</select>
          </div>
          ${accessInfo?.managementWrite ? `<label>归属部门<input name="department" maxlength="60" value="${value(b?.department || user()?.department || '')}"></label>` : ''}
          <label>经办人<select name="recordedBy">
            ${emps.map(e => `<option value="${value(e.id)}" ${e.id === selectedRecorder ? 'selected' : ''}>${value(e.name)}${e.department ? ` (${value(e.department)})` : ''}</option>`).join('')}
            ${!emps.some(e => e.id === selectedRecorder) && selectedRecorder ? `<option value="${value(selectedRecorder)}" selected>${value(b?.recordedByName || selectedRecorder)}</option>` : ''}
          </select></label>
          <fieldset><legend>协同参与人 <span data-crm-part-count>已选 ${partIds.size} / ${empCount} 人${limitNote}</span></legend>
            ${emps.map(e => `<label class="crm-check"><input type="checkbox" name="participants" value="${value(e.id)}" ${partIds.has(e.id) ? 'checked' : ''}>${value(e.name)}${e.department ? ` (${value(e.department)})` : ''}</label>`).join('')}
          </fieldset>
          <label>事项说明<textarea name="notes" rows="3" maxlength="1000">${value(b?.notes || '')}</textarea></label>
          <p class="crm-error" role="alert" data-crm-form-error></p>
          <div class="crm-toolbar"><button type="submit" class="primary-button">保存</button></div>
        </form>`;

      showPage(isEdit ? '编辑服务事项' : '登记服务事项', html, root => {
        const form = root.querySelector('[data-crm-item-form]');
        const pickerInput = form.querySelector('[data-crm-picker-search="customerId"]');
        const pickerHint = form.querySelector('[data-crm-picker-hint="customerId"]');
        const pickerSelect = form.querySelector('[name=customerId]');
        const boxes = Array.from(form.querySelectorAll('[name=participants]'));
        const countEl = form.querySelector('[data-crm-part-count]');

        const syncParticipants = () => {
          const checked = boxes.filter(bEl => bEl.checked).length;
          if (countEl) countEl.textContent = `已选 ${checked} / ${empCount} 人${limitNote}`;
          const lockMore = checked >= MAX_PARTICIPANTS;
          boxes.forEach(bEl => { if (!bEl.checked) bEl.disabled = lockMore; });
        };
        boxes.forEach(bEl => bEl.addEventListener('change', syncParticipants));
        syncParticipants();

        pickerInput?.addEventListener('input', () => {
          const q = pickerInput.value.trim().toLowerCase();
          const matched = q ? customers.filter(c => [c.name, c.phone, c.company, c.department].some(v => v?.toLowerCase().includes(q))) : customers;
          const prevVal = pickerSelect.value;
          pickerSelect.innerHTML = custOptions(matched, matched.some(c => c.id === prevVal) ? prevVal : '');
          if (pickerHint) pickerHint.textContent = q ? `共匹配 ${matched.length} 条记录` : `共 ${customers.length} 位可选客户，留空即为公开/多客事项`;
        });

        form.addEventListener('submit', async e => {
          e.preventDefault();
          const errEl = form.querySelector('[data-crm-form-error]');
          errEl.textContent = '';
          const recorder = form.querySelector('[name=recordedBy]')?.value || user()?.id || '';
          const payload = {
            customerId: pickerSelect.value || null,
            kind: form.querySelector('[name=kind]').value,
            title: form.querySelector('[name=title]').value.trim(),
            businessDate: form.querySelector('[name=businessDate]').value,
            status: form.querySelector('[name=status]').value,
            ownerId: recorder,
            recordedBy: recorder,
            department: form.querySelector('[name=department]') ? form.querySelector('[name=department]').value.trim() : null,
            participants: boxes.filter(bEl => bEl.checked).map(bEl => bEl.value),
            notes: form.querySelector('[name=notes]').value.trim()
          };
          try {
            if (isEdit) {
              await signedFetch('PUT', `/service-items/${encodeURIComponent(targetId)}`, payload);
              clearWriteKey(`item:${targetId}`);
              await loadServiceItemDetail(targetId, true);
            } else {
              const res = await signedFetch('POST', '/service-items', payload, { writeKey });
              clearWriteKey('item:new');
              await loadServiceItemDetail(res.id, false);
            }
          } catch (error) { errEl.textContent = error.message || '保存失败'; }
        });
      });
    } catch (error) {
      showError('事项表单', error, isEdit ? 'edit-service-item' : 'new-service-item', arg);
    }
  }

  // ======================== 3. 商城订单与导入 (Mall Orders) ========================

  async function loadMallOrdersList(skipPush = false) {
    activeTab = 'mallOrders';
    if (!skipPush) {
      pushNav({ name: 'mall-orders', id: '' });
      showPage('商城订单', '<p class="crm-empty" role="status">正在加载商城订单…</p>');
    }
    try {
      const pageRes = await signedFetch('POST', '/mall-orders/query', listQuery(mallFilter));
      const items = pageRes?.items || [];
      const total = pageRes?.total ?? items.length;
      const filtered = hasActiveFilter(mallFilter);
      const countText = filtered ? `筛选结果 ${total} 条` : `共 ${total} 条`;

      const toolbar = `<div class="crm-toolbar">
        ${canMallImport() ? control('导入商城 Excel / CSV', 'mall-import', '', 'primary-button') : ''}
      </div>`;

      const filters = `<form class="crm-filter-card" data-crm-mall-filter>
        <label class="search-field">
          <input type="search" name="keyword" data-crm-query value="${value(mallFilter.keyword)}" placeholder="搜索订单号、商品名称、物流单号或客户">
        </label>
        <div class="crm-filters">
          <label>订单状态<select name="orderStatus">
            <option value="">全部状态</option>
            ${Object.entries(STATUS_LABELS).map(([k, v]) => `<option value="${k}" ${mallFilter.orderStatus === k ? 'selected' : ''}>${v}</option>`).join('')}
          </select></label>
          <label>开始日期<input type="date" name="dateFrom" value="${value(mallFilter.dateFrom)}"></label>
          <label>结束日期<input type="date" name="dateTo" value="${value(mallFilter.dateTo)}"></label>
        </div>
        <div class="crm-filter-summary">
          <span data-crm-result-count>${countText}</span>
          ${filtered ? '<button type="button" class="text-button" data-crm-reset-filters>重置筛选</button>' : ''}
        </div>
      </form>`;

      const list = items.length ? `<div data-crm-list>${items.map(o => `<button type="button" class="crm-item-card" data-action="crm-mall-order" data-id="${value(o.id)}">
        <div class="crm-item-head">
          <b>${value(o.title)}</b>
          <span class="crm-badge">${STATUS_LABELS[o.status] || o.status}</span>
        </div>
        <p class="crm-item-note">${value(o.businessDate)} · 客户：${value(o.customerName || '受保护客户')}</p>
      </button>`).join('')}</div>` : '<p class="crm-empty">暂无符合条件的商城订单</p>';

      const pager = pagerHtml(pageRes, 'mall-page');
      showPage('商城订单', `${toolbar}${filters}${list}${pager}`, root => {
        const form = root.querySelector('[data-crm-mall-filter]');
        let timer = null;
        const apply = () => {
          mallFilter = {
            ...mallFilter,
            page: 1,
            keyword: form.querySelector('[name=keyword]').value.trim(),
            orderStatus: form.querySelector('[name=orderStatus]').value,
            dateFrom: form.querySelector('[name=dateFrom]').value,
            dateTo: form.querySelector('[name=dateTo]').value
          };
          void loadMallOrdersList(true);
        };
        form.querySelector('[name=keyword]')?.addEventListener('input', () => {
          clearTimeout(timer);
          timer = setTimeout(apply, 220);
        });
        form.addEventListener('submit', e => { e.preventDefault(); apply(); });
        form.querySelectorAll('select, input[type=date]').forEach(el => el.addEventListener('change', apply));
        root.querySelector('[data-crm-reset-filters]')?.addEventListener('click', () => {
          mallFilter = defaultMallFilter();
          void loadMallOrdersList(true);
        });
      });
    } catch (error) {
      showError('商城订单', error, 'mall-orders', '');
    }
  }

  async function loadMallOrderDetail(id, skipPush = false) {
    activeTab = 'mallOrders';
    if (!skipPush) pushNav({ name: 'mall-order', id });
    showPage('商城订单详情', '<p class="crm-empty" role="status">正在加载订单详情…</p>');
    try {
      const detail = await signedFetch('GET', `/mall-orders/${encodeURIComponent(id)}`);
      const b = detail.business || {};
      const s = detail.storeOrder || {};
      const payments = detail.payments || [];

      const toolbar = `<div class="crm-toolbar">
        ${control('‹ 返回订单列表', 'mall-orders', '', 'soft-button')}
        ${detail.canViewCustomer && b.customerId ? control('查看客户档案', 'customer', b.customerId, 'soft-button') : ''}
      </div>`;

      const hasAmounts = s.orderAmount != null || s.paidAmount != null || s.paymentStatusRaw != null;
      const facts = `<section class="crm-section">
        <header><h3>${value(b.title || s.productInfo || '商城订单')}</h3><span class="crm-badge">${STATUS_LABELS[b.status] || b.status}</span></header>
        <dl class="crm-facts">
          <div><dt>订单编号</dt><dd>${value(s.orderNo || b.id)}</dd></div>
          <div><dt>交易流水</dt><dd>${value(s.tradeNo || '无')}</dd></div>
          <div><dt>收货人</dt><dd>${value(s.consignee || '未填写')}</dd></div>
          <div><dt>收货手机</dt><dd>${value(s.phone || '未填写')}</dd></div>
          <div><dt>收货地址</dt><dd>${value(s.shippingAddress || '未填写')}</dd></div>
          <div><dt>物流快递</dt><dd>${value([s.expressCompany, s.trackingNo].filter(Boolean).join(' · ') || '暂无物流')}</dd></div>
          <div><dt>商品信息</dt><dd>${value(s.productInfo || b.title)}</dd></div>
          <div><dt>订单状态</dt><dd>${value(s.orderStatusRaw || STATUS_LABELS[b.status] || b.status)}</dd></div>
          <div><dt>下单时间</dt><dd>${value((s.orderedAt || b.businessDate || '').replace('T', ' '))}</dd></div>
          ${s.orderAmount != null ? `<div><dt>订单金额</dt><dd>¥${fmtMoney(s.orderAmount)}</dd></div>` : ''}
          ${s.paidAmount != null ? `<div><dt>实付金额</dt><dd>¥${fmtMoney(s.paidAmount)}</dd></div>` : ''}
          ${s.paymentStatusRaw != null ? `<div><dt>支付状态</dt><dd>${value(s.paymentStatusRaw)}</dd></div>` : ''}
        </dl>
        ${!hasAmounts ? '<p class="crm-item-note">当前账号仅含基础物流查看权限，返还及订单金额字段已隐藏。</p>' : ''}
      </section>`;

      const paySection = payments.length ? `<section class="crm-section">
        <header><h3>收款流水汇总</h3></header>
        <dl class="crm-facts">${payments.map(p => `<div><dt>${REVENUE_STATUS_LABELS[p.status] || p.status}</dt><dd>¥${fmtMoney(p.amount)}</dd></div>`).join('')}</dl>
      </section>` : '';

      showPage('商城订单详情', `${toolbar}${facts}${paySection}`);
    } catch (error) {
      showError('商城订单详情', error, 'mall-order', id);
    }
  }

  function showMallImportView(skipPush = false) {
    activeTab = 'mallOrders';
    if (!skipPush) pushNav({ name: 'mall-import', id: '' });
    const html = `<div class="crm-toolbar">
        ${control('‹ 返回商城订单', 'mall-orders', '', 'soft-button')}
        ${control('下载 Excel 模板', 'download-template', '', 'soft-button')}
      </div>
      <section class="crm-section">
        <header><h3>导入线上商城 Excel / CSV</h3></header>
        <p class="crm-item-note">保持 20 列标准商城模板格式，同订单号与会员自动去重合并；如发现负金额等异常会整批回滚。</p>
        <form class="crm-form" data-crm-import-form>
          <label>选择 .xlsx 或 .csv 文件<input type="file" name="file" accept=".xlsx,.csv" required></label>
          <p class="crm-error" role="alert" data-crm-form-error></p>
          <div data-crm-import-status></div>
          <div class="crm-toolbar"><button type="submit" class="primary-button">开始导入</button></div>
        </form>
      </section>`;

    showPage('导入商城表格', html, root => {
      const form = root.querySelector('[data-crm-import-form]');
      const errEl = form.querySelector('[data-crm-form-error]');
      const statusEl = form.querySelector('[data-crm-import-status]');
      form.addEventListener('submit', async e => {
        e.preventDefault();
        errEl.textContent = '';
        statusEl.innerHTML = '';
        const file = form.querySelector('[name=file]')?.files?.[0];
        if (!file) { errEl.textContent = '请先选择文件'; return; }
        const mime = file.name.toLowerCase().endsWith('.csv')
          ? 'text/csv;charset=UTF-8'
          : 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet';
        try {
          const buf = await file.arrayBuffer();
          const res = await signedFetch('POST', '/store/import', new Uint8Array(buf), { contentType: mime });
          statusEl.innerHTML = `<div class="crm-section" role="status">
            <h4>导入完成</h4>
            <p>新增会员 ${res.membersCreated ?? 0} 条 · 更新会员 ${res.membersUpdated ?? 0} 条 · 新增订单 ${res.ordersCreated ?? 0} 条 · 更新订单 ${res.ordersUpdated ?? 0} 条</p>
          </div>`;
        } catch (error) {
          if (error.code === 'APP_AUTH') {
            showError('导入商城表格', error, 'mall-import', '');
            return;
          }
          errEl.textContent = error.message || '导入失败';
        }
      });
    });
  }

  // ======================== 4. 权限交接 (Quick Mobile Delegation & A -> B Handover) ========================

  async function loadHandoverView(skipPush = false) {
    activeTab = 'handover';
    if (!skipPush) pushNav({ name: 'handover', id: '' });
    showPage('权限交接', '<p class="crm-empty" role="status">正在加载权限与成员名单…</p>');
    try {
      permissionMeta = await signedFetch('GET', '/permissions/meta');
      const usersList = permissionMeta?.manageableUsers || [];
      const assignablePerms = permissionMeta?.assignablePermissions || [];
      const assignableScopes = permissionMeta?.assignableScopes || ['ASSIGNED'];
      const templates = permissionMeta?.templates || [];

      const userOpts = usersList.map(u => `<option value="${value(u.id)}">${value(u.name)}${u.department ? ` (${value(u.department)})` : ''}</option>`).join('');
      const scopeHint = permissionMeta?.departmentManager && !permissionMeta?.globalManager
        ? '部门主管模式：仅可在自己持有权限和本部门成员（员工/团队长）范围内转授或移交，上级收权后将自动级联清理。'
        : '全局管理模式：可配置成员细粒度权限包与执行 A → B 一键权限/客户移交。';

      const html = `<section class="crm-section">
          <header><h3>一键权限移交（A → B）</h3></header>
          <p class="crm-item-note">${scopeHint}</p>
          <form class="crm-form" data-crm-handover-form>
            <label>原经办人 (A)<select name="fromUserId" required>${userOpts}</select></label>
            <label>接任人 (B)<select name="toUserId" required>${userOpts}</select></label>
            <label class="crm-check"><input type="checkbox" name="transferAll" checked>移交全部可交接权限及客户授权</label>
            <div data-crm-handover-perms hidden>
              <fieldset><legend>仅移交指定权限</legend>
                ${assignablePerms.map(p => `<label class="crm-check"><input type="checkbox" name="handoverPerm" value="${value(p)}">${value(PERMISSION_LABELS[p] || p)}</label>`).join('')}
              </fieldset>
            </div>
            <p class="crm-error" role="alert" data-crm-handover-err></p>
            <div data-crm-handover-result></div>
            <div class="crm-toolbar"><button type="submit" class="primary-button">确认移交</button></div>
          </form>
        </section>
        <section class="crm-section">
          <header><h3>快捷成员调权</h3></header>
          <form class="crm-form" data-crm-quick-perm-form>
            <label>选择成员<select name="targetUserId" required><option value="">请选择成员</option>${userOpts}</select></label>
            <div data-crm-quick-perm-body><p class="crm-empty">选择成员后加载当前权限与可授范围</p></div>
            <p class="crm-error" role="alert" data-crm-quick-err></p>
            <div data-crm-quick-result></div>
          </form>
        </section>`;

      showPage('权限交接', html, root => {
        const hForm = root.querySelector('[data-crm-handover-form]');
        const allBox = hForm.querySelector('[name=transferAll]');
        const permsWrap = hForm.querySelector('[data-crm-handover-perms]');
        const toSel = hForm.querySelector('[name=toUserId]');
        if (usersList.length > 1 && toSel) toSel.selectedIndex = 1;
        allBox?.addEventListener('change', () => { permsWrap.hidden = allBox.checked; });

        hForm.addEventListener('submit', async e => {
          e.preventDefault();
          const errEl = hForm.querySelector('[data-crm-handover-err]');
          const resEl = hForm.querySelector('[data-crm-handover-result]');
          errEl.textContent = '';
          resEl.innerHTML = '';
          const payload = {
            fromUserId: hForm.querySelector('[name=fromUserId]').value,
            toUserId: hForm.querySelector('[name=toUserId]').value,
            transferAll: allBox.checked,
            permissions: allBox.checked ? [] : Array.from(hForm.querySelectorAll('[name=handoverPerm]:checked')).map(i => i.value),
            customerIds: []
          };
          try {
            const res = await signedFetch('POST', '/permissions/handover', payload);
            resEl.innerHTML = `<p class="crm-empty" role="status">移交完成：权限 ${res.transferredPermissions} 项 · 客户授权 ${res.transferredCustomers} 个${res.cascadedRevocations ? ` · 级联清理 ${res.cascadedRevocations} 项` : ''}</p>`;
            notify('权限移交完成');
          } catch (error) { errEl.textContent = error.message || '移交失败'; }
        });

        const qForm = root.querySelector('[data-crm-quick-perm-form]');
        const targetSel = qForm.querySelector('[name=targetUserId]');
        const bodyBox = qForm.querySelector('[data-crm-quick-perm-body]');
        const qErr = qForm.querySelector('[data-crm-quick-err]');
        const qRes = qForm.querySelector('[data-crm-quick-result]');

        targetSel?.addEventListener('change', async () => {
          qErr.textContent = '';
          qRes.innerHTML = '';
          const uid = targetSel.value;
          delete bodyBox.dataset.loadedMember;
          if (!uid) { bodyBox.innerHTML = '<p class="crm-empty">选择成员后加载当前权限与可授范围</p>'; return; }
          bodyBox.innerHTML = '<p class="crm-empty">正在读取成员权限…</p>';
          try {
            const detail = await signedFetch('GET', `/permissions/${encodeURIComponent(uid)}`);
            if (targetSel.value !== uid) return;
            bodyBox.dataset.loadedMember = uid;
            const currentMap = new Map((detail.grants || []).map(g => [g.permission, g]));
            const tplSel = templates.length ? `<label>套用预设模板<select name="tpl">
              <option value="">不套用模板（手动勾选）</option>
              ${templates.map(t => `<option value="${value(t.code)}">${value(t.label)}</option>`).join('')}
            </select></label>` : '';
            const permRows = assignablePerms.map(p => {
              const grant = currentMap.get(p);
              const cur = grant?.dataScope;
              if (grant && permissionMeta.departmentManager &&
                  (grant.grantSource !== 'DEPT_DELEGATED' || grant.grantedBy !== user()?.id)) {
                return '<p>' + value(PERMISSION_LABELS[p] || p) + ' · ' + value(SCOPE_LABELS[cur] || cur) + '（上级授权，只读）</p>';
              }
              return `<div class="crm-usage-row">
                <label class="crm-check"><input type="checkbox" name="permCheck" value="${value(p)}" ${cur ? 'checked' : ''}><b>${value(PERMISSION_LABELS[p] || p)}</b></label>
                <select name="permScope:${value(p)}">${assignableScopes.map(s => `<option value="${value(s)}" ${(cur || 'ASSIGNED') === s ? 'selected' : ''}>${value(SCOPE_LABELS[s] || s)}</option>`).join('')}</select>
              </div>`;
            }).join('');
            bodyBox.innerHTML = `${tplSel}${permRows}<div class="crm-toolbar"><button type="submit" class="primary-button">保存权限</button></div>`;
            bodyBox.querySelector('[name=tpl]')?.addEventListener('change', ev => {
              const t = templates.find(x => x.code === ev.target.value);
              if (!t) return;
              bodyBox.querySelectorAll('[name=permCheck]').forEach(cb => { cb.checked = false; });
              for (const item of t.grants || []) {
                const cb = bodyBox.querySelector(`[name=permCheck][value="${item.permission}"]`);
                const sc = bodyBox.querySelector(`[name="permScope:${item.permission}"]`);
                if (cb && sc) {
                  cb.checked = true;
                  if (assignableScopes.includes(item.dataScope)) sc.value = item.dataScope;
                }
              }
            });
          } catch (error) {
            if (targetSel.value !== uid) return;
            delete bodyBox.dataset.loadedMember;
            bodyBox.innerHTML = '';
            qErr.textContent = error.message || '读取失败';
          }
        });

        qForm.addEventListener('submit', async e => {
          e.preventDefault();
          qErr.textContent = '';
          qRes.innerHTML = '';
          const uid = targetSel.value;
          if (!uid || bodyBox.dataset.loadedMember !== uid) return;
          const grants = Array.from(bodyBox.querySelectorAll('[name=permCheck]:checked')).map(cb => {
            const p = cb.value;
            const sc = bodyBox.querySelector(`[name="permScope:${p}"]`)?.value || 'ASSIGNED';
            return { permission: p, dataScope: sc };
          });
          try {
            const saved = await signedFetch('PUT', `/permissions/${encodeURIComponent(uid)}`, { grants });
            qRes.innerHTML = `<p class="crm-empty" role="status">已保存 ${saved.grants?.length ?? grants.length} 项权限</p>`;
            notify('成员权限已更新');
          } catch (error) { qErr.textContent = error.message || '保存失败'; }
        });
      });
    } catch (error) {
      showError('权限交接', error, 'handover', '');
    }
  }

  // ======================== 5. 导出、我的事项参与与动作分发 ========================

  async function downloadTemplate() {
    try {
      const res = await signedFetch('GET', '/store/template', null, { contentType: '', rawResponse: true });
      const bytes = new Uint8Array(await res.arrayBuffer());
      const bridge = deviceBridge();
      if (bridge?.saveTemplate) {
        bridge.saveTemplate(encodeBase64Chunks(bytes), 'mall-orders-template.xlsx');
        notify('已生成模板文件');
        return;
      }
      const blobUrl = URL.createObjectURL(new Blob([bytes], { type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' }));
      const a = document.createElement('a');
      a.href = blobUrl;
      a.download = 'mall-orders-template.xlsx';
      a.click();
      setTimeout(() => URL.revokeObjectURL(blobUrl), 1000);
    } catch (error) {
      if (error.code === 'APP_AUTH') {
        showError('导入商城表格', error, 'download-template', '');
        return;
      }
      notify(error.message || '模板下载失败', true);
    }
  }

  async function exportLedger() {
    try {
      const res = await signedFetch('GET', '/export', null, { contentType: '', rawResponse: true });
      const bytes = new Uint8Array(await res.arrayBuffer());
      const fileName = `潘多拉客户管理台账-${dateKey()}.xlsx`;
      const bridge = deviceBridge();
      if (bridge?.saveExport) {
        bridge.saveExport(encodeBase64Chunks(bytes), fileName);
        notify('已导出客户管理台账');
        return;
      }
      const blobUrl = URL.createObjectURL(new Blob([bytes], { type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' }));
      const a = document.createElement('a');
      a.href = blobUrl;
      a.download = fileName;
      a.click();
      setTimeout(() => URL.revokeObjectURL(blobUrl), 1000);
    } catch (error) {
      if (error.code === 'APP_AUTH') {
        showError('客户档案', error, 'export-ledger', '');
        return;
      }
      notify(error.message || '导出失败', true);
    }
  }

  function participationRange(preset) {
    const today = new Date();
    const y = today.getFullYear(), m = today.getMonth();
    const start = { month: m, last: m - 1, quarter: m - m % 3, year: 0 }[preset];
    const length = { month: 1, last: 1, quarter: 3, year: 12 }[preset];
    return { from: dateKey(new Date(y, start, 1)), to: dateKey(new Date(y, start + length, 0)) };
  }

  function openParticipationModal() {
    const signed = allowed();
    const identity = token();
    const presets = { month: '本月', last: '上月', quarter: '本季度', year: '本年', custom: '自定义' };
    const options = (keys, labels) => keys.map(k => `<option value="${k}">${labels[k]}</option>`).join('');
    open('我的事项参与', `<div class="crm-mobile">
      <form class="crm-filter-card" data-crm-part-form>
        <label class="search-field">
          <input type="search" name="keyword" placeholder="搜索事项编号${signed ? '或名称' : ''}">
        </label>
        <div class="crm-part-presets" role="group" aria-label="参与时段">
          ${Object.entries(presets).map(([key, label]) => `<button type="button" data-period="${key}">${label}</button>`).join('')}
        </div>
        <div class="crm-filters" data-custom-dates hidden>
          <label>开始日期<input type="date" name="from"></label>
          <label>结束日期<input type="date" name="to"></label>
        </div>
        <div class="crm-filters">
          <label>事项分类<select name="kind"><option value="">全部分类</option>${options(SERVICE_KIND_KEYS, KIND_LABELS)}</select></label>
          <label>事项状态<select name="status"><option value="">全部状态</option>${options(Object.keys(STATUS_LABELS), STATUS_LABELS)}</select></label>
          <label>参与方式<select name="role"><option value="">全部方式</option><option value="own">经办</option><option value="co">协同</option></select></label>
        </div>
        <div class="crm-filter-summary">
          <span data-crm-result-count aria-live="polite"></span>
          <button type="button" class="text-button" data-crm-reset-filters>重置筛选</button>
        </div>
      </form>
      <div data-part-results></div>
    </div>`);
    const form = document.querySelector('[data-crm-part-form]');
    const fields = form.elements;
    const count = form.querySelector('[data-crm-result-count]');
    const results = form.nextElementSibling;
    let revision = 0, rows = null, debounce, period;
    const active = () => form.isConnected && form.closest('dialog')?.open && identity === token();

    function render() {
      if (!active() || !rows) return;
      const search = fields.keyword.value.trim().toLowerCase();
      const showTitle = i => signed && allowed() && i.canOpenDetail;
      const list = rows.filter(i => (!fields.kind.value || i.kind === fields.kind.value)
        && (!fields.status.value || i.status === fields.status.value)
        && (!fields.role.value || fields.role.value === (i.responsible ? 'own' : 'co'))
        && (!search || [i.businessNumber, showTitle(i) && i.title].some(v => v && v.toLowerCase().includes(search))));
      const own = list.filter(i => i.responsible).length;
      const filtered = search || fields.kind.value || fields.status.value || fields.role.value || period !== 'year';
      count.textContent = `${filtered ? '筛选结果' : '共'} ${list.length} 条`;
      const cards = list.map(i => {
        const inner = `<div class="crm-item-head">
            <b>${value(i.businessNumber)}</b>
            <span class="crm-badge">${value(KIND_LABELS[i.kind] || i.kind)}</span>
            <span class="crm-badge">${value(STATUS_LABELS[i.status] || i.status)}</span>
            <span class="crm-badge">${i.responsible ? '经办' : '协同'}</span>
          </div>
          <p class="crm-item-note">${[showTitle(i) && i.title, i.businessDate].filter(Boolean).map(v => value(v)).join(' · ')}</p>`;
        return showTitle(i)
          ? `<button type="button" class="crm-item-card" data-action="crm-open-service-item" data-id="${value(i.businessId)}">${inner}</button>`
          : `<div class="crm-item-card">${inner}</div>`;
      }).join('');
      results.innerHTML = `<div class="crm-part-summary">
        <div><span>经办事项</span><strong>${own} 场</strong></div>
        <div><span>协同参与</span><strong>${list.length - own} 场</strong></div>
      </div><div data-crm-list>${cards || '<p class="crm-empty">暂无符合条件的事项参与记录</p>'}</div>`;
    }

    async function loadRange() {
      const current = ++revision;
      rows = null;
      count.textContent = '';
      const from = fields.from.value, to = fields.to.value;
      if (!from || !to || from > to) {
        results.innerHTML = `<p class="crm-error" role="alert">${!from || !to ? '请选择开始和结束日期' : '开始日期不能晚于结束日期'}</p>`;
        return;
      }
      results.innerHTML = '<p role="status">正在加载我的事项参与…</p>';
      try {
        const data = signed
          ? await signedFetch('POST', '/participation/me', { from, to })
          : await api(`/crm/participation/me?from=${from}&to=${to}`);
        if (!active() || current !== revision) return;
        rows = Array.isArray(data) ? data : [];
        render();
      } catch (error) {
        if (!active() || current !== revision) return;
        const expired = error?.code === 'APP_AUTH';
        if (expired) sessionId = '';
        results.innerHTML = `<p class="crm-error" role="alert">${expired ? 'App 授权已失效，请重新授权。' : '加载失败，请检查网络或日期后重试。'}</p>
          <button type="button" class="primary-button">${expired ? '重新授权并重试' : '重试'}</button>`;
        results.querySelector('button').addEventListener('click', loadRange);
      }
    }

    function selectPeriod(key) {
      period = key;
      for (const b of form.querySelectorAll('[data-period]')) b.setAttribute('aria-pressed', String(key === b.dataset.period));
      form.querySelector('[data-custom-dates]').hidden = key !== 'custom';
      if (key === 'custom') return render();
      const range = participationRange(key);
      fields.from.value = range.from;
      fields.to.value = range.to;
      void loadRange();
    }
    form.addEventListener('submit', e => { e.preventDefault(); render(); });
    fields.keyword.addEventListener('input', () => {
      clearTimeout(debounce);
      debounce = setTimeout(render, 220);
    });
    form.addEventListener('change', e => {
      if (e.target.type === 'date') void loadRange();
      else render();
    });
    for (const b of form.querySelectorAll('[data-period]')) {
      b.addEventListener('click', () => { if (period !== b.dataset.period) selectPeriod(b.dataset.period); });
    }
    form.querySelector('[data-crm-reset-filters]').addEventListener('click', () => {
      form.reset();
      selectPeriod('year');
    });
    selectPeriod('year');
  }

  async function runAction(name, id = '', skipPush = false) {
    if (name === 'participation') return openParticipationModal();
    if (name === 'reset-list') {
      if (id === 'customers') customerFilter = defaultCustomerFilter();
      else if (id === 'service-items') itemFilter = defaultItemFilter();
      else if (id === 'mall-orders') mallFilter = defaultMallFilter();
      else return;
      return runAction(id, '', true);
    }
    if (name === 'reauth') {
      sessionId = '';
      const pending = lastFailedAction || { name: availableTabs()[0]?.[2] || 'customers', id: '' };
      lastFailedAction = null;
      return runAction(pending.name, pending.id, true);
    }
    if (name === 'back') { back(); return; }
    if (name === 'customers') return loadCustomersList(skipPush);
    if (name === 'cust-page-prev') { customerFilter.page = Math.max(1, customerFilter.page - 1); return loadCustomersList(true); }
    if (name === 'cust-page-next') { customerFilter.page += 1; return loadCustomersList(true); }
    if (name === 'customer') return loadCustomerDetail(id, skipPush);
    if (name === 'new-customer') return showCustomerForm('');
    if (name === 'edit-customer') return showCustomerForm(id);
    if (name === 'new-membership') return showMembershipForm(`${id}::`);
    if (name === 'edit-membership') return showMembershipForm(id);
    if (name === 'new-entitlement') return showEntitlementForm(id);
    if (name === 'redeem') return showRedeemForm(id);
    if (name === 'complete-usage') {
      const [cid, uid] = String(id).split('::');
      try {
        await signedFetch('PUT', `/customers/${encodeURIComponent(cid)}/usage/${encodeURIComponent(uid)}`, { serviceStatus: 'COMPLETED' });
        return loadCustomerDetail(cid, true);
      } catch (error) { return notify(error.message || '操作失败', true); }
    }
    if (name === 'void-usage') {
      const [cid, uid] = String(id).split('::');
      try {
        await signedFetch('PUT', `/customers/${encodeURIComponent(cid)}/usage/${encodeURIComponent(uid)}`, { voided: true, voidReason: '移动端撤销核销' });
        return loadCustomerDetail(cid, true);
      } catch (error) { return notify(error.message || '撤销失败', true); }
    }
    if (name === 'service-items' || name === 'business-list') return loadServiceItemsList(skipPush);
    if (name === 'item-page-prev') { itemFilter.page = Math.max(1, itemFilter.page - 1); return loadServiceItemsList(true); }
    if (name === 'item-page-next') { itemFilter.page += 1; return loadServiceItemsList(true); }
    if (name === 'service-item') return loadServiceItemDetail(id, skipPush);
    if (name === 'business') {
      try {
        await signedFetch('GET', `/service-items/${encodeURIComponent(id)}`);
        return loadServiceItemDetail(id, skipPush);
      } catch (err) {
        if (err?.code === 'APP_AUTH') { showError('服务事项详情', err, 'business', id); return; }
        return loadMallOrderDetail(id, skipPush);
      }
    }
    if (name === 'new-service-item') return showServiceItemForm(id || '');
    if (name === 'edit-service-item') return showServiceItemForm(`edit:${id}`);
    if (name === 'delete-service-item') {
      try {
        await signedFetch('DELETE', `/service-items/${encodeURIComponent(id)}`);
        notify('已删除服务事项');
        return loadServiceItemsList(true);
      } catch (error) { return notify(error.message || '删除失败', true); }
    }
    if (name === 'mall-orders') return loadMallOrdersList(skipPush);
    if (name === 'mall-page-prev') { mallFilter.page = Math.max(1, mallFilter.page - 1); return loadMallOrdersList(true); }
    if (name === 'mall-page-next') { mallFilter.page += 1; return loadMallOrdersList(true); }
    if (name === 'mall-order') return loadMallOrderDetail(id, skipPush);
    if (name === 'mall-import') return showMallImportView(skipPush);
    if (name === 'download-template') return downloadTemplate();
    if (name === 'export-ledger') return exportLedger();
    if (name === 'handover') return loadHandoverView(skipPush);
    return enter();
  }

  function action(name, id = '') {
    return runAction(name, id, false);
  }

  return { allowed, updateAccess, revokeSession, reset, markup, mount, enter, dismiss, back, action };
}
