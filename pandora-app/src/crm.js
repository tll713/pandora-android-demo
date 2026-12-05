const customerTypes = { PERSON:'个人', COMPANY:'企业' };
const customerTiers = { NORMAL:'普通客户', VIP:'重要 VIP', CONFIDENTIAL:'机密核心' };
const membershipKinds = { MALL:'商城会员', TICKET_ANNUAL:'票务年卡', SERVICE:'服务会员' };
const businessKinds = { MALL_ORDER:'线上商城', TICKETING:'线下赛演票务', PRIVATE_BANQUET:'高端私宴',
  BUSINESS_VISIT:'企业参访', SALON:'线下沙龙', MEMBER_SERVICE:'会员服务' };
const businessStatuses = { PLANNED:'待开展', IN_PROGRESS:'进行中', COMPLETED:'已完成', CANCELLED:'已取消' };
const usageStatuses = { SCHEDULED:'待交付', IN_PROGRESS:'服务中', COMPLETED:'已完成', CANCELLED:'已取消' };
const paymentStatuses = { PENDING:'待收款', RECEIVED:'已收款', REFUNDED:'已退款' };
const XLSX = 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet';
const CSV = 'text/csv';
const MAX_IMPORT_BYTES = 20 * 1024 * 1024;
const MAX_PARTICIPANTS = 100;
const money = new Intl.NumberFormat('zh-CN',{style:'currency',currency:'CNY'});

export function createMobileCrm({ api, apiBase, token, user, open, refresh, notify, button, esc, dateKey }) {
  const device = window.PandoraCrmDevice;
  const control = (text, action, id='', className='soft-button') => button(esc(text),'crm-'+action,id,className);
  const value = v => esc(v ?? '');
  const item = (id, label, note, action, badgeHtml='') => `<div class="crm-item">${control(label,action,id,'crm-item-button')}${badgeHtml}<p>${value(note)}</p></div>`;
  const option = (id,label,current) => `<option value="${value(id)}" ${id===current?'selected':''}>${value(label)}</option>`;
  const options = (list,current) => Object.entries(list).map(([id,label])=>option(id,label,current)).join('');
  const peopleOptions = (people,current) => people.map(p=>option(p.id,p.name+' · '+(p.department || '未设置部门'),current)).join('');
  const input = (name,label,v,attrs='') => `<label>${label}<input name="${name}" value="${value(v)}" ${attrs}></label>`;
  const select = (name,label,items,attrs='') => `<label>${label}<select name="${name}" ${attrs}>${items}</select></label>`;
  const notes = (label,v,max=1000) => `<label>${label}<textarea name="notes" rows="3" maxlength="${max}">${value(v)}</textarea></label>`;
  const check = (name,label,checked) => `<label class="crm-check"><input type="checkbox" name="${name}" ${checked?'checked':''}>${label}</label>`;
  const section = (title, body, actions='') => `<section class="crm-section"><header><h3>${title}</h3>${actions}</header>${body}</section>`;
  const fields = rows => `<dl class="crm-facts">${rows.map(([key,v])=>`<div><dt>${key}</dt><dd>${value(v || '—')}</dd></div>`).join('')}</dl>`;
  const none = message => `<p class="crm-empty">${message}</p>`;
  const path = (collection,id) => `/${collection}/${encodeURIComponent(id)}`;

  const defaultFilters = () => ({
    customerType: '', customerTier: '', expiringOnly: false,
    businessKind: '', businessStatus: '', dateFrom: '', dateTo: ''
  });

  let access = null, accessRequest, accessToken, authorized = false, authorization, expiry, view = 0, active = false;
  let tab = 'customers', query = '', records = [], overview = [], filters = defaultFilters();
  let pageNum = 1, pageSize = 50, totalCount = 0, totalPages = 1, serverPaged = false, searchTimer = null;
  let screen = 'list', backTarget = null, lastRequest = null;
  let participationRange = { from: '', to: '' };
  let rendered = { heading: '客户与业务', body: '', bind: null };
  const writeKeys = new WeakMap();

  function writeKeyFor(formEl, endpoint, payload) {
    const body = JSON.stringify(payload ?? {});
    const cached = formEl ? writeKeys.get(formEl) : null;
    if (cached && cached.endpoint === endpoint && cached.body === body) return cached.key;
    const key = Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, '0')).join('');
    if (formEl) writeKeys.set(formEl, { endpoint, body, key });
    return key;
  }

  function clearWriteKey(formEl) {
    if (formEl) writeKeys.delete(formEl);
  }

  const isRoleManager = () => ['ADMIN','FOUNDER','管理员','创始人','系统管理员'].includes(user()?.role);
  const allowed = () => Boolean(device && (isRoleManager() || access?.management || access?.jobs?.includes('OPERATIONS')));
  const management = () => access ? (access.managementWrite ?? access.management) === true : isRoleManager();

  function container() {
    return document.querySelector('#crm-root');
  }

  function topTabs() {
    const activeTab = screen === 'import' || screen === 'import-result' ? 'import' : tab;
    const tabs = [
      ['customers', '客户档案', 'list', 'customers'],
      ['business', '业务记录', 'list', 'business'],
      ...(management() ? [['import', '导入 Excel', 'import', '']] : [])
    ];
    return `<div class="segmented crm-primary-tabs" role="tablist" aria-label="客户与业务模块">${tabs.map(([id, label, act, arg]) =>
      `<button type="button" role="tab" aria-selected="${activeTab === id}" class="segment ${activeTab === id ? 'is-active' : ''}" data-action="crm-${act}" data-id="${esc(arg)}">${label}</button>`
    ).join('')}</div>`;
  }

  function paint() {
    const host = container();
    if (!host) return;
    host.innerHTML = markup();
    rendered.bind?.(host);
  }

  function markup() {
    return `${topTabs()}${rendered.body || '<p class="crm-empty" role="status">正在加载客户与业务…</p>'}`;
  }

  function mount(host) {
    if (!host) return;
    rendered.bind?.(host);
  }

  function showPage(heading, body, bind = null) {
    active = true;
    rendered = { heading, body, bind };
    paint();
  }

  function showError(heading, error, retryName, retryId = '', extraBack = '') {
    const authIssue = error?.code === 'APP_AUTH' || error?.status === 401;
    const label = authIssue ? '重新授权并重试' : '重试';
    showPage(heading, `<section class="crm-section crm-error-card" role="alert">
      <h3>${authIssue ? '设备授权已失效' : '加载未完成'}</h3>
      <p class="crm-error">${value(error?.message || '操作未完成，请重试')}</p>
      <div class="crm-toolbar">${control(label, retryName, retryId, 'primary-button')}${extraBack}</div>
    </section>`);
  }

  function clearDevice() {
    clearTimeout(expiry);
    authorization = null;
    authorized = false;
    device?.clear();
  }

  function dismiss() {
    if (!active) return;
    active = false;
    ++view;
    records = [];
    overview = [];
    tab = 'customers';
    query = '';
    filters = defaultFilters();
    clearTimeout(searchTimer);
    pageNum = 1; totalCount = 0; totalPages = 1; serverPaged = false;
    screen = 'list';
    backTarget = null;
    lastRequest = null;
    rendered = { heading: '客户与业务', body: '', bind: null };
  }

  async function revokeSession() {
    const previousToken = token();
    if (!device || !previousToken || !authorized) return;
    clearDevice();
    try {
      await fetch(apiBase+'/app/crm/session/revoke',{
        method:'POST',
        headers:{Authorization:'Bearer '+previousToken},
        keepalive:true,
        signal:AbortSignal.timeout(1500)
      });
    } catch { /* Best-effort session cleanup on logout. */ }
  }

  function reset(alreadyRevoked = false) {
    const previousToken = token();
    if (!alreadyRevoked && device && previousToken && authorized) {
      void fetch(apiBase+'/app/crm/session/revoke',{method:'POST',headers:{Authorization:'Bearer '+previousToken},keepalive:true})
        .catch(()=>{});
    }
    clearDevice();
    dismiss();
    access = null;
    accessToken = null;
    accessRequest = null;
    participationRange = { from: '', to: '' };
  }

  function expire(silent = false) {
    clearDevice();
    if (active && !silent) {
      notify('客户与业务设备授权已失效，点击重新授权即可继续', true);
    }
  }

  async function updateAccess() {
    if (!device || !token() || accessRequest) return;
    const current = token();
    if (accessToken !== current) access = null;
    const wasAllowed = allowed();
    const wasManagement = management();
    accessRequest = api('/crm/access');
    const pending = accessRequest;
    try {
      const data = await pending;
      if (current !== token() || accessRequest !== pending) return;
      access = data;
      accessToken = current;
      if (authorized && !allowed() && active) expire(true);
      if (allowed() !== wasAllowed) refresh();
      else if (active && management() !== wasManagement) paint();
    } catch { /* An older backend may not have CRM. The entry can show a connection error. */ }
    finally { if (accessRequest === pending) accessRequest = null; }
  }

  async function authorize() {
    if (authorized) return;
    if (authorization) return authorization;
    const current = token();
    const attempt = (async () => {
      const {challenge} = await api('/app/crm/session/challenge',{method:'POST'});
      if (current !== token()) throw new Error('登录状态已变更');
      const enrollment = device.attest(challenge);
      if (!enrollment) throw Object.assign(new Error('此手机暂无法生成 Android 设备密钥，请重启 App 或联系管理员检查授权模式'), {code:'APP_AUTH'});
      const {session} = await api('/app/crm/session/enroll',{method:'POST',body:enrollment});
      if (current !== token() || !device.activate(session)) throw Object.assign(new Error('App 设备授权失败，请点击重新授权'), {code:'APP_AUTH'});
      authorized = true;
      expiry = setTimeout(() => expire(false), 30 * 60 * 1000);
    })();
    authorization = attempt;
    try { await attempt; } finally { if (authorization === attempt) authorization = null; }
  }

  async function request(endpoint, {method='GET', payload, raw=false, binary=false, key=''}={}) {
    const current = token();
    await authorize();
    if (current !== token()) throw new Error('登录状态已变更');
    const body = raw ? await payload.arrayBuffer() : payload === undefined ? undefined : JSON.stringify(payload);
    const bytes = typeof body === 'string' ? new TextEncoder().encode(body) : body ?? new Uint8Array();
    const digest = [...new Uint8Array(await crypto.subtle.digest('SHA-256',bytes))]
      .map(value=>value.toString(16).padStart(2,'0')).join('');
    const url = new URL(apiBase+'/app/crm'+endpoint,location.href);
    const proofText = device.proof(method,url.pathname,digest,key);
    const proof = proofText ? JSON.parse(proofText) : null;
    if (!proof || current !== token()) {
      expire(true);
      throw Object.assign(new Error('App 授权已失效，请重新授权后继续'), {code:'APP_AUTH', status:403});
    }
    const headers = {Authorization:'Bearer '+current,'X-Pandora-App-Session':proof.session,
      'X-Pandora-App-Nonce':proof.nonce,'X-Pandora-App-Signature':proof.signature};
    if (body !== undefined) {
      const rawType = payload?.name?.toLowerCase().endsWith('.csv') ? CSV : XLSX;
      headers['Content-Type'] = raw ? rawType : 'application/json';
    }
    if (key) headers['X-Pandora-Write-Key'] = key;
    const controller = new AbortController();
    const timer = setTimeout(()=>controller.abort(),raw || binary ? 120000 : 12000);
    try {
      const response = await fetch(url,{method,headers,body,cache:'no-store',redirect:'error',signal:controller.signal});
      if (current !== token()) throw new Error('登录状态已变更');
      if (response.ok && binary) return response.arrayBuffer();
      if (response.status === 204) return {};
      const responseBody = await response.json().catch(()=>({}));
      if (response.status === 401 || responseBody.code === 'APP_AUTH') {
        expire(true);
        throw Object.assign(new Error(responseBody.error || 'App 授权已失效，请重新授权'), {status:response.status, code:'APP_AUTH'});
      }
      if (!response.ok && response.status === 403 && responseBody.code !== 'APP_AUTH') {
        await updateAccess();
        if (!allowed()) expire(true);
      }
      if (!response.ok) throw Object.assign(new Error(responseBody.error || '操作未完成，请重试'),{status:response.status, code:responseBody.code});
      return responseBody;
    } catch (error) {
      if (error.name === 'AbortError' || error instanceof TypeError) throw new Error('连接服务失败，请检查网络后重试');
      throw error;
    } finally {
      clearTimeout(timer);
    }
  }

  function tierBadge(tier) {
    if (tier === 'VIP') return '<span class="crm-badge crm-badge--vip">重要 VIP</span>';
    if (tier === 'CONFIDENTIAL') return '<span class="crm-badge crm-badge--secret">机密核心</span>';
    return '';
  }

  function hasActiveFilters() {
    if (query.trim()) return true;
    if (tab === 'customers') return Boolean(filters.customerType || filters.customerTier || filters.expiringOnly);
    return Boolean(filters.businessKind || filters.businessStatus || filters.dateFrom || filters.dateTo);
  }

  function buildQueryPayload(page) {
    if (tab === 'customers') {
      return {
        page, size: pageSize,
        keyword: query.trim() || null,
        customerType: filters.customerType || null,
        customerTier: filters.customerTier || null,
        expiringOnly: filters.expiringOnly || null
      };
    }
    return {
      page, size: pageSize,
      keyword: query.trim() || null,
      businessKind: filters.businessKind || null,
      businessStatus: filters.businessStatus || null,
      dateFrom: filters.dateFrom || null,
      dateTo: filters.dateTo || null
    };
  }

  async function fetchListPage(page) {
    const endpoint = tab === 'business' ? '/business/query' : '/customers/query';
    try {
      const res = await request(endpoint, { method: 'POST', payload: buildQueryPayload(page) });
      if (res && Array.isArray(res.items)) {
        serverPaged = true;
        pageNum = res.page || page;
        totalCount = res.total ?? res.items.length;
        totalPages = res.totalPages || Math.max(1, Math.ceil(totalCount / pageSize));
        return res.items;
      }
    } catch (err) {
      if (err?.status !== 404) throw err;
    }
    serverPaged = false;
    const fallback = await request(tab === 'business' ? '/business' : '/customers');
    const arr = Array.isArray(fallback) ? fallback : [];
    pageNum = 1; totalCount = arr.length; totalPages = 1;
    return arr;
  }

  function renderPager(host = container()) {
    const pager = host?.querySelector('[data-crm-pager]');
    if (!pager) return;
    if (!serverPaged || totalPages <= 1) {
      pager.innerHTML = serverPaged && totalCount > 0 ? `<span class="crm-pager-info">共 ${totalCount} 条</span>` : '';
      return;
    }
    pager.innerHTML = `<div class="crm-pager-bar">
      <span class="crm-pager-info">共 ${totalCount} 条 · 第 ${pageNum} / ${totalPages} 页</span>
      <div class="crm-pager-btns">
        <button type="button" class="soft-button" data-crm-page="${pageNum - 1}" ${pageNum <= 1 ? 'disabled' : ''}>上一页</button>
        <button type="button" class="soft-button" data-crm-page="${pageNum + 1}" ${pageNum >= totalPages ? 'disabled' : ''}>下一页</button>
      </div>
    </div>`;
  }

  function updateList(host = container()) {
    const result = host?.querySelector('[data-crm-list]');
    if (!result) return;
    const needle = query.trim().toLowerCase();
    const hits = serverPaged ? records : records.filter(r => {
      if (tab === 'customers') {
        if (filters.customerType && r.type !== filters.customerType) return false;
        if (filters.customerTier && (r.tier || 'NORMAL') !== filters.customerTier) return false;
        if (filters.expiringOnly && !r.hasExpiringMembership) return false;
        if (!needle) return true;
        return [r.id, r.name, r.phone, r.company, r.ownerName, customerTiers[r.tier || 'NORMAL']]
          .some(v => v?.toLowerCase().includes(needle));
      }
      if (filters.businessKind && r.kind !== filters.businessKind) return false;
      if (filters.businessStatus && r.status !== filters.businessStatus) return false;
      if (filters.dateFrom && r.businessDate < filters.dateFrom) return false;
      if (filters.dateTo && r.businessDate > filters.dateTo) return false;
      if (!needle) return true;
      return [r.id, r.title, r.customerName, r.ownerName, businessKinds[r.kind], businessStatuses[r.status]]
        .some(v => v?.toLowerCase().includes(needle));
    });
    const resetBtn = host?.querySelector('[data-crm-reset-filters]');
    if (resetBtn) resetBtn.hidden = !hasActiveFilters();
    result.innerHTML = hits.map(r => {
      if (tab === 'customers') {
        const badges = tierBadge(r.tier) + (r.hasExpiringMembership ? '<span class="crm-badge crm-badge--warn">30 天内到期</span>' : '');
        return item(r.id, r.name, [customerTypes[r.type], r.company, r.phone, r.ownerName ? '归属 ' + r.ownerName : ''].filter(Boolean).join(' · '), 'customer', badges);
      }
      return item(r.id, r.title, [businessKinds[r.kind], r.businessDate, businessStatuses[r.status], r.ownerName].filter(Boolean).join(' · '), 'business');
    }).join('') || none(hasActiveFilters() ? '没有符合条件的记录' : tab === 'customers' ? '暂无客户档案' : '暂无业务记录');
    renderPager(host);
  }

  async function reloadListInPlace(host, page = 1) {
    const call = ++view;
    try {
      const items = await fetchListPage(page);
      if (call !== view || !active) return;
      records = items;
      updateList(host);
    } catch (error) {
      if (call === view && active) notify(error.message || '加载失败', true);
    }
  }

  async function list(selected=tab, call=view) {
    if (!allowed()) return;
    if (selected !== tab) { query = ''; filters = defaultFilters(); pageNum = 1; }
    clearTimeout(searchTimer);
    tab = selected;
    screen = 'list';
    backTarget = null;
    lastRequest = { name: 'list', id: tab };
    showPage('客户与业务','<p class="crm-empty" role="status">正在加载…</p>');
    const [data, overviewData] = tab === 'business'
      ? await Promise.all([fetchListPage(pageNum), request('/overview/business').catch(()=>[])])
      : [await fetchListPage(pageNum), []];
    if (call !== view || !active) return;
    records = Array.isArray(data) ? data : [];
    overview = Array.isArray(overviewData) ? overviewData : [];
    const overviewHtml = tab === 'business' && overview.length
      ? `<section class="crm-overview-grid" aria-label="六大业务线开展概览">${overview.map(o =>
          `<article class="crm-overview-card"><span>${value(businessKinds[o.kind] || o.kind)}</span><strong>${o.total}</strong><small>待开展 ${o.planned} · 进行中 ${o.inProgress} · 已完成 ${o.completed}</small></article>`
        ).join('')}</section>` : '';
    const filterBar = tab === 'customers'
      ? `<div class="crm-filters" data-crm-filters>
          ${select('customerType','客户类型',option('','全部类型',filters.customerType)+options(customerTypes,filters.customerType))}
          ${select('customerTier','客户分级',option('','全部分级',filters.customerTier)+options(customerTiers,filters.customerTier))}
          ${check('expiringOnly','仅看 30 天内到期会员',filters.expiringOnly)}
          <div class="crm-filters-actions"><button type="button" class="text-button" data-crm-reset-filters ${hasActiveFilters()?'':'hidden'}>清除筛选</button></div>
        </div>`
      : `<div class="crm-filters" data-crm-filters>
          ${select('businessKind','业务类型',option('','全部类型',filters.businessKind)+options(businessKinds,filters.businessKind))}
          ${select('businessStatus','交付状态',option('','全部状态',filters.businessStatus)+options(businessStatuses,filters.businessStatus))}
          ${input('dateFrom','开始日期',filters.dateFrom,'type="date"')}
          ${input('dateTo','结束日期',filters.dateTo,'type="date"')}
          <div class="crm-filters-actions"><button type="button" class="text-button" data-crm-reset-filters ${hasActiveFilters()?'':'hidden'}>清除筛选</button></div>
        </div>`;
    showPage('客户与业务',`${overviewHtml}<div class="crm-toolbar">
      ${tab==='customers'?control('录入客户','new-customer','','primary-button'):control('登记业务','new-business','','primary-button')}
      ${control('导出台账 Excel','export')}</div>
      <label>${tab==='customers'?'搜索姓名、电话、公司或客户编号':'搜索标题、订单编号、交易单号或负责人'}
        <input type="search" data-crm-query value="${value(query)}" placeholder="${tab==='customers'?'输入姓名、电话、公司或编号':'输入标题、订单号、业务类型或负责人'}"></label>
      ${filterBar}
      <div data-crm-list></div>
      <div class="crm-pager" data-crm-pager></div>`, host => {
      const triggerFilter = (immediate = false) => {
        if (!serverPaged) return updateList(host);
        clearTimeout(searchTimer);
        if (immediate) void reloadListInPlace(host, 1);
        else searchTimer = setTimeout(() => void reloadListInPlace(host, 1), 250);
      };
      const search = host.querySelector('[data-crm-query]');
      if (search) {
        search.addEventListener('input', event=>{
          if (event.isComposing) return;
          query = event.target.value;
          triggerFilter(false);
        });
        search.addEventListener('compositionend',event=>{
          query = event.target.value;
          triggerFilter(false);
        });
      }
      const filterEl = host.querySelector('[data-crm-filters]');
      if (filterEl) {
        filterEl.addEventListener('change', event => {
          const el = event.target;
          if (!el.name) return;
          filters[el.name] = el.type === 'checkbox' ? el.checked : el.value;
          triggerFilter(true);
        });
      }
      const resetBtn = host.querySelector('[data-crm-reset-filters]');
      if (resetBtn) {
        resetBtn.addEventListener('click', () => {
          query = '';
          filters = defaultFilters();
          if (search) search.value = '';
          filterEl?.querySelectorAll('select,input').forEach(el => {
            if (el.type === 'checkbox') el.checked = false;
            else el.value = '';
          });
          triggerFilter(true);
        });
      }
      const pagerEl = host.querySelector('[data-crm-pager]');
      if (pagerEl) {
        pagerEl.addEventListener('click', event => {
          const btn = event.target.closest('[data-crm-page]');
          if (!btn || btn.disabled) return;
          const next = Number(btn.dataset.crmPage);
          if (next >= 1 && next <= totalPages) void reloadListInPlace(host, next);
        });
      }
      updateList(host);
    });
  }

  async function customer(id,call=view) {
    tab = 'customers';
    screen = 'customer';
    backTarget = { name: 'list', id: 'customers' };
    lastRequest = { name: 'customer', id };
    showPage('客户档案','<p class="crm-empty" role="status">正在加载客户档案…</p>');
    const detail = await request(path('customers',id));
    if (call !== view || !active) return;
    const c = detail?.customer;
    if (!c) throw new Error('客户档案数据异常，请稍后重试');
    const memberships = detail.memberships || [];
    const entitlements = detail.entitlements || [];
    const usage = detail.usage || [];
    const business = detail.business || [];
    const stats = detail.stats;
    const statsRows = stats ? [
      ['累计业务场次', `${stats.businessCount} 场（已完成 ${stats.completedBusinessCount}）`],
      ['权益核销进度', `${stats.usedEntitlements} / ${stats.totalEntitlements} 次`],
      ...(stats.receivedTotal != null ? [['管理汇总已收款', money.format(stats.receivedTotal)]] : [])
    ] : [];
    const plans = memberships.map(plan=>{
      const periodText = `${plan.startsOn ? value(plan.startsOn) : '未设起始日'} 至 ${plan.endsOn ? value(plan.endsOn) : '未设到期日'} · ${plan.active?'已启用':'已停用'}`;
      const hasMallExtra = plan.kind === 'MALL' || plan.notes || Number(plan.savedAmount) > 0 || (plan.activityCount || 0) > 0 || (plan.missedPrizeCount || 0) > 0;
      const mallExtra = hasMallExtra ? fields([
        ...(plan.notes ? [['会员备注', plan.notes]] : []),
        ['权益已省金额', money.format(Number(plan.savedAmount || 0))],
        ['活动参与次数', `${plan.activityCount || 0} 次`],
        ['未中奖次数', `${plan.missedPrizeCount || 0} 次`]
      ]) : '';
      return section(`${value(plan.tier)} · ${membershipKinds[plan.kind] || plan.kind}`,
        `<p>${periodText}</p>${mallExtra}`+
        entitlements.filter(e=>e.membershipId===plan.id).map(e=>`<div class="crm-entitlement">
        <b>${value(e.name)}</b><span>剩余 ${e.quantity-e.used} / ${e.quantity}</span>
        ${e.quantity>e.used?control('核销','usage',c.id+'/'+e.id):''}
        ${usage.filter(u=>u.entitlementId===e.id).map(u=>{
          const statusLabel = usageStatuses[u.serviceStatus] || '已完成';
          const linkedBiz = u.businessTitle ? ` · 关联：${value(u.businessTitle)}` : '';
          const actorText = u.actorName ? ` · 执行人：${value(u.actorName)}` : '';
          const voidText = u.voided ? `（已撤销${u.voidReason ? '：' + value(u.voidReason) : ''}）` : '';
          const nextStatus = u.serviceStatus === 'SCHEDULED' ? ['IN_PROGRESS','开始服务']
            : u.serviceStatus === 'IN_PROGRESS' ? ['COMPLETED','标记完成'] : null;
          return `<div class="crm-usage-row ${u.voided ? 'is-voided' : ''}">
            <p>${value(u.usedOn)} · ${u.quantity} 次 · ${statusLabel}${linkedBiz}${actorText} ${value(u.notes)} ${voidText}</p>
            ${!u.voided ? `<div class="crm-usage-actions">
              ${nextStatus ? control(nextStatus[1],'usage-status',c.id+'/'+u.id+'/'+nextStatus[0],'text-button') : ''}
              ${control('撤销核销','usage-void',c.id+'/'+u.id,'text-button')}
            </div>` : ''}
          </div>`;
        }).join('')}
        </div>`).join(''),
      control('编辑','membership',c.id+'/'+plan.id)+control('添加权益','entitlement',c.id+'/'+plan.id));
    }).join('');
    showPage(c.name,`<div class="crm-detail-head"><div class="crm-toolbar">${control('‹ 返回客户档案','list','customers')}${control('编辑客户','edit-customer',id)}${management()?control('合并重复客户','merge-customer',id):''}</div><h2>${value(c.name)}${tierBadge(c.tier)}</h2></div>`+
      fields([['客户编号',c.id],['客户类型',customerTypes[c.type] || c.type],['客户分级',customerTiers[c.tier || 'NORMAL'] || '普通客户'],['联系电话',c.phone],['公司名称',c.company],
        ['业务运营负责人',c.ownerName || '未分配'],['备注',c.notes]])+
      (statsRows.length ? section('客户业务与核销统计', fields(statsRows)) : '')+
      section('会员与权益',plans || none('暂无会员'),control('添加会员','membership',id))+
      section('业务记录',business.map(b=>item(b.id,b.title,b.businessDate+' · '+(businessStatuses[b.status] || b.status),'business')).join('')
        || none('暂无业务记录'),control('登记业务','new-business',id)));
  }

  async function business(id,call=view) {
    tab = 'business';
    screen = 'business';
    backTarget = { name: 'list', id: 'business' };
    lastRequest = { name: 'business', id };
    showPage('业务记录','<p class="crm-empty" role="status">正在加载业务详情…</p>');
    const detail = await request(path('business',id));
    if (call !== view || !active) return;
    const b = detail?.business;
    if (!b) throw new Error('业务记录数据异常，请稍后重试');
    const participants = detail.participants || [];
    const payments = detail.payments || [];
    const storeOrder = detail.storeOrder;
    const {canEdit, canViewCustomer} = detail;
    const storeOrderSection = storeOrder ? section('线上商城订单明细', fields([
      ['订单编号', storeOrder.orderNo],
      ['交易单号', storeOrder.tradeNo],
      ['收货人', canViewCustomer ? storeOrder.consignee : '受保护（无客户档案权限）'],
      ['手机号', canViewCustomer ? storeOrder.phone : '受保护（无客户档案权限）'],
      ['收货地址', canViewCustomer ? storeOrder.shippingAddress : '受保护（无客户档案权限）'],
      ['快递公司', storeOrder.expressCompany],
      ['快递单号', storeOrder.trackingNo],
      ['商品信息', storeOrder.productInfo],
      ['订单金额', storeOrder.orderAmount != null ? money.format(storeOrder.orderAmount) : '—'],
      ['实付金额', storeOrder.paidAmount != null ? money.format(storeOrder.paidAmount) : '—'],
      ['下单时间', storeOrder.orderedAt ? String(storeOrder.orderedAt).replace('T', ' ').slice(0, 19) : '—'],
      ['商城订单状态', storeOrder.orderStatusRaw],
      ['商城支付状态', storeOrder.paymentStatusRaw]
    ])) : '';
    showPage(b.title,`<div class="crm-detail-head"><div class="crm-toolbar">${control('‹ 返回业务记录','list','business')}
      ${canViewCustomer?control('查看客户档案','customer',b.customerId):''}
      ${canEdit?control(b.imported?'维护业务人员':'编辑业务','edit-business',id):''}
      ${canEdit && !b.imported?control('删除业务','delete-business',id):''}</div><h2>${value(b.title)}</h2></div>`+
      fields([['业务编号',b.id],['客户',b.customerName || (canViewCustomer ? b.customerId : '受保护客户（无客户档案权限）')],['类型',businessKinds[b.kind] || b.kind],['业务日期',b.businessDate],
        ['状态',businessStatuses[b.status] || b.status],['负责人',b.ownerName],['参与员工',participants.map(p=>p.name).join('、')],['业务说明',b.notes]])+
      storeOrderSection+
      (payments.length ? section('收款汇总',fields(payments.map(p=>[paymentStatuses[p.status] || p.status,money.format(p.amount)]))) : ''));
  }

  function form(title, markupBody, onSubmit, backBtn, label='保存', onBind = null, screenName = 'form') {
    screen = screenName;
    showPage(title,`<div class="crm-detail-head"><h2>${value(title)}</h2></div><form class="crm-form" data-crm-form>${markupBody}
      <p class="crm-error" role="alert" hidden></p>
      <div class="crm-toolbar">${backBtn || control('返回','list',tab)}<button type="submit" class="primary-button">${label}</button></div></form>`, host => {
      const formEl = host.querySelector('[data-crm-form]');
      if (!formEl) return;
      onBind?.(formEl);
      formEl.addEventListener('submit',async event=>{
        event.preventDefault();
        const submit = formEl.querySelector('[type="submit"]');
        if (submit.disabled) return;
        const call = view;
        const error = formEl.querySelector('.crm-error');
        error.hidden = true;
        submit.disabled = true;
        try {
          const result = await onSubmit(new FormData(formEl), formEl);
          clearWriteKey(formEl);
          if (call === view && active && result) await result();
        } catch (failure) {
          if (call === view && active && formEl.isConnected) {
            error.textContent = failure.code === 'APP_AUTH'
              ? `${failure.message}（表单草稿已保留，可直接再次点击「${label}」重新授权并提交）`
              : failure.message;
            error.hidden = false;
          } else if (call === view && active) {
            notify(failure.message,true);
          }
        } finally {
          submit.disabled = false;
        }
      });
    });
  }

  async function customerForm(id,call=view) {
    backTarget = id ? { name: 'customer', id } : { name: 'list', id: 'customers' };
    lastRequest = { name: id ? 'edit-customer' : 'new-customer', id };
    showPage(id ? '编辑客户' : '录入客户', '<p class="crm-empty" role="status">正在加载表单…</p>');
    const [detail, owners] = await Promise.all([id?request(path('customers',id)):null,
      management()?request('/customer-owners'):[]]);
    if (call !== view || !active) return;
    const c = detail?.customer;
    const ownerList = Array.isArray(owners) ? [...owners] : [];
    if (c?.ownerId && !ownerList.some(o=>o.id===c.ownerId)) {
      ownerList.push({id:c.ownerId,name:c.ownerName || '原负责人',department:'历史负责人'});
    }
    form(c?'编辑客户':'录入客户',
      input('name','客户名称（必填）',c?.name,'required maxlength="100"')+
      select('type','客户类型',options(customerTypes,c?.type))+
      select('tier','客户重要分级',options(customerTiers,c?.tier || 'NORMAL'))+
      input('phone','联系电话',c?.phone,'type="tel" maxlength="40"')+
      input('company','公司名称',c?.company,'maxlength="150"')+
      '<div class="crm-dup-banner" data-crm-dup role="status" hidden></div>'+
      (management()?select('ownerId','业务运营负责人',option('','未分配',c?.ownerId || '')+peopleOptions(ownerList,c?.ownerId)):'')+
      notes('备注',c?.notes),async (data, formEl)=>{
        const payload = Object.fromEntries(data);
        const endpoint = id?path('customers',id):'/customers';
        const result = await request(endpoint,
          {method:id?'PUT':'POST',payload,key:id?'':writeKeyFor(formEl, endpoint, payload)});
        notify('客户档案已保存');
        return ()=>customer(result.id);
      },c?control('返回客户档案','customer',id):control('返回客户档案','list','customers'),'保存', formEl => {
      const dupBox = formEl.querySelector('[data-crm-dup]');
      const phoneInput = formEl.elements.phone;
      const companyInput = formEl.elements.company;
      let checkSeq = 0;
      const runDupCheck = async () => {
        const phone = phoneInput?.value.trim() || '';
        const company = companyInput?.value.trim() || '';
        if (!phone && !company) { if (dupBox) dupBox.hidden = true; return; }
        const seq = ++checkSeq;
        try {
          const res = await request('/customers/check-duplicate', {
            method: 'POST', payload: { phone, company, excludeId: id || null }
          });
          if (seq !== checkSeq || !dupBox?.isConnected) return;
          if (!res?.hasDuplicate) { dupBox.hidden = true; dupBox.innerHTML = ''; return; }
          const lines = [];
          if (res.accessibleMatches?.length) {
            lines.push('<b>检测到已有相似客户档案：</b>' + res.accessibleMatches.map(m =>
              `<div>${value(m.name)}（${value([m.phone,m.company].filter(Boolean).join(' · '))}） ${control('查看原档','customer',m.id,'text-button')}</div>`
            ).join(''));
          }
          if (res.hiddenCount > 0) {
            lines.push(`<span>系统内另有 ${res.hiddenCount} 位其他运营名下匹配该手机号或公司名称的客户档案，请注意避免重复建档。</span>`);
          }
          dupBox.innerHTML = lines.join('');
          dupBox.hidden = false;
        } catch { /* Non-blocking duplicate hint. */ }
      };
      phoneInput?.addEventListener('blur', runDupCheck);
      companyInput?.addEventListener('blur', runDupCheck);
    });
  }

  async function searchCustomers(keyword = '', limit = 30) {
    try {
      const res = await request('/customers/query', {
        method: 'POST',
        payload: { page: 1, size: limit, keyword: keyword.trim() || null }
      });
      if (res && Array.isArray(res.items)) return { items: res.items, total: res.total ?? res.items.length };
    } catch (err) {
      if (err?.status !== 404) throw err;
    }
    const fallback = await request('/customers');
    const arr = Array.isArray(fallback) ? fallback : [];
    const kw = keyword.trim().toLowerCase();
    const filtered = kw ? arr.filter(c => [c.id, c.name, c.phone, c.company].some(v => v?.toLowerCase().includes(kw))) : arr;
    return { items: filtered.slice(0, limit), total: filtered.length };
  }

  function customerPickerHtml(fieldName, label, placeholder, items, selectedId, total) {
    const hintText = total > items.length
      ? `已显示前 ${items.length} / ${total} 位客户，输入姓名、手机号或公司可远程检索`
      : `共 ${items.length} 位可选客户`;
    return `<div class="crm-picker">
      <label>检索${label}<input type="search" data-crm-picker-search="${value(fieldName)}" placeholder="输入姓名、手机号或公司名搜索"></label>
      ${select(fieldName, label, option('', placeholder, selectedId || '') +
        items.map(c => option(c.id, [c.name, c.phone, c.company].filter(Boolean).join(' · '), selectedId || '')).join(''), 'required')}
      <p class="crm-picker-hint" data-crm-picker-hint="${value(fieldName)}" role="status">${value(hintText)}</p>
    </div>`;
  }

  function bindCustomerPicker(formEl, { fieldName, placeholder, excludeId = '', initialSelected = null }) {
    const searchEl = formEl.querySelector(`[data-crm-picker-search="${fieldName}"]`);
    const selectEl = formEl.elements[fieldName];
    const hintEl = formEl.querySelector(`[data-crm-picker-hint="${fieldName}"]`);
    if (!searchEl || !selectEl) return;
    let timer = null, seq = 0;
    const renderOptions = (items, total) => {
      const currentVal = selectEl.value;
      const list = items.filter(c => c.id !== excludeId);
      if (initialSelected && initialSelected.id && initialSelected.id !== excludeId
          && !list.some(c => c.id === initialSelected.id)) {
        list.unshift(initialSelected);
      }
      const kept = currentVal && !list.some(c => c.id === currentVal)
        ? [...selectEl.options].find(o => o.value === currentVal) : null;
      selectEl.innerHTML = option('', placeholder, currentVal)
        + (kept ? option(kept.value, kept.textContent, currentVal) : '')
        + list.map(c => option(c.id, [c.name, c.phone, c.company].filter(Boolean).join(' · '), currentVal)).join('');
      if (hintEl) {
        hintEl.textContent = total > list.length
          ? `已显示前 ${list.length} / ${total} 位匹配客户，可输入关键词进一步缩小范围`
          : list.length ? `共匹配 ${list.length} 位客户` : '未找到匹配客户，请更换关键词';
      }
    };
    const runSearch = async () => {
      const mySeq = ++seq;
      try {
        const res = await searchCustomers(searchEl.value, 30);
        if (mySeq !== seq || !selectEl.isConnected) return;
        renderOptions(res.items, res.total);
      } catch { /* Non-blocking remote search error. */ }
    };
    searchEl.addEventListener('input', event => {
      if (event.isComposing) return;
      clearTimeout(timer);
      timer = setTimeout(() => void runSearch(), 250);
    });
    searchEl.addEventListener('compositionend', () => {
      clearTimeout(timer);
      timer = setTimeout(() => void runSearch(), 250);
    });
  }

  async function mergeCustomerForm(targetId, call = view) {
    if (!management()) return;
    backTarget = { name: 'customer', id: targetId };
    lastRequest = { name: 'merge-customer', id: targetId };
    showPage('合并重复客户', '<p class="crm-empty" role="status">正在加载客户列表…</p>');
    const res = await searchCustomers('', 30);
    if (call !== view || !active) return;
    const candidates = res.items.filter(c => c.id !== targetId);
    if (!candidates.length && res.total <= 1) throw new Error('当前没有可合并的其他客户档案');
    form('合并重复客户',
      '<p>将选中的重复客户档案合并到当前客户名下：原客户的会员资格、权益与业务记录将完整迁移，合并后原重复档案将被移除。</p>' +
      customerPickerHtml('sourceCustomerId', '要被合并的重复客户', '请选择重复客户', candidates, '', Math.max(0, res.total - 1)),
      async data => {
        const sourceCustomerId = data.get('sourceCustomerId');
        await request(path('customers', targetId) + '/merge', { method: 'POST', payload: { sourceCustomerId } });
        notify('重复客户已合并');
        return () => customer(targetId);
      }, control('返回客户档案', 'customer', targetId), '确认合并', formEl => {
        bindCustomerPicker(formEl, { fieldName: 'sourceCustomerId', placeholder: '请选择重复客户', excludeId: targetId });
      });
  }

  function addMonths(isoDate, months) {
    const [y, m, d] = isoDate.split('-').map(Number);
    const dt = new Date(y, m - 1 + months, d);
    return `${dt.getFullYear()}-${String(dt.getMonth()+1).padStart(2,'0')}-${String(dt.getDate()).padStart(2,'0')}`;
  }

  async function membershipForm(key,call=view) {
    const [id, planId] = key.split('/');
    backTarget = { name: 'customer', id };
    lastRequest = { name: 'membership', id: key };
    const url = path('customers',id)+'/memberships';
    showPage(planId ? '编辑会员' : '添加会员', '<p class="crm-empty" role="status">正在加载表单…</p>');
    const [existing, templates] = await Promise.all([
      planId ? request(path('customers',id)).then(d => (d.memberships || []).find(m=>m.id===planId)) : null,
      planId ? [] : request('/membership-templates').catch(()=>[])
    ]);
    if (call !== view || !active) return;
    let selectedTemplate = null;
    const templateField = !existing && templates.length
      ? select('templateCode','快速套用常用会员模板（可选）',
          option('','自定义填写','') + templates.map(t => option(t.code, t.label, '')).join('')) +
        '<p class="crm-empty" data-crm-tpl-note hidden></p>'
      : '';
    form(existing?'编辑会员':'添加会员',
      templateField +
      select('kind','会员类型',options(existing?{[existing.kind]:membershipKinds[existing.kind]}:membershipKinds,existing?.kind))+
      input('tier','会员等级',existing?.tier,'required maxlength="100"')+
      input('startsOn','开始日期',existing?.startsOn || dateKey(),'type="date" required')+
      input('endsOn','到期日期',existing?.endsOn,'type="date" required')+
      check('active','已启用',existing?.active ?? true),async (data, formEl)=>{
        const raw = Object.fromEntries(data);
        delete raw.templateCode;
        const payload = {
          ...raw,
          active: data.has('active'),
          ...(selectedTemplate?.defaultEntitlements ? { initialEntitlements: selectedTemplate.defaultEntitlements } : {})
        };
        const endpoint = planId?url+'/'+encodeURIComponent(planId):url;
        await request(endpoint,{method:planId?'PUT':'POST',payload,key:planId?'':writeKeyFor(formEl, endpoint, payload)});
        notify('会员信息已保存');
        return ()=>customer(id);
      },control('返回客户档案','customer',id), '保存', formEl => {
      const tplSel = formEl.elements.templateCode;
      const noteEl = formEl.querySelector('[data-crm-tpl-note]');
      if (!tplSel) return;
      tplSel.addEventListener('change', () => {
        selectedTemplate = templates.find(t => t.code === tplSel.value) || null;
        if (!selectedTemplate) {
          if (noteEl) { noteEl.hidden = true; noteEl.textContent = ''; }
          return;
        }
        formEl.elements.kind.value = selectedTemplate.kind;
        formEl.elements.tier.value = selectedTemplate.tier;
        const start = formEl.elements.startsOn.value || dateKey();
        formEl.elements.startsOn.value = start;
        formEl.elements.endsOn.value = addMonths(start, selectedTemplate.durationMonths || 12);
        if (noteEl && selectedTemplate.defaultEntitlements?.length) {
          noteEl.textContent = '保存时将自动创建初始权益：' + selectedTemplate.defaultEntitlements.map(e => `${e.name}×${e.quantity}`).join('、');
          noteEl.hidden = false;
        }
      });
    });
  }

  async function entitlementForm(key,usage,call=view) {
    const [id, related] = key.split('/');
    backTarget = { name: 'customer', id };
    lastRequest = { name: usage ? 'usage' : 'entitlement', id: key };
    const url = usage?path('customers',id)+'/entitlements/'+encodeURIComponent(related)+'/usage'
      :path('customers',id)+'/memberships/'+encodeURIComponent(related)+'/entitlements';
    let formFields = input('name','权益名称','','required maxlength="100"');
    let limit = 100000;
    if (usage) {
      showPage('核销权益', '<p class="crm-empty" role="status">正在加载权益信息…</p>');
      const detail = await request(path('customers',id));
      if (call !== view || !active) return;
      const entitlement = (detail.entitlements || []).find(item=>item.id===related);
      const plan = (detail.memberships || []).find(item=>item.id===entitlement?.membershipId);
      const lastDay = plan?.endsOn && plan.endsOn < dateKey() ? plan.endsOn : dateKey();
      if (!plan?.active || (plan.startsOn && lastDay < plan.startsOn)) throw new Error('当前会员没有可核销的有效日期');
      limit = entitlement.quantity - entitlement.used;
      if (limit < 1) throw new Error('剩余权益次数不足');
      const bizList = detail.business || [];
      const minAttr = plan.startsOn ? ' min="'+value(plan.startsOn)+'"' : '';
      formFields = input('usedOn','核销日期',lastDay,'type="date" required'+minAttr+' max="'+value(lastDay)+'"') +
        select('businessId','关联业务活动（选填）',option('','不关联具体业务','') +
          bizList.map(b => option(b.id, `${b.title} · ${b.businessDate}`, '')).join('')) +
        select('serviceStatus','服务完成状态',options({COMPLETED:'已完成',IN_PROGRESS:'服务中',SCHEDULED:'待交付'},'COMPLETED'));
    }
    form(usage?'核销权益':'添加权益',formFields+
      input('quantity',usage?'核销次数':'总次数',1,'type="number" min="1" required max="'+limit+'"')+
      (usage?notes('核销说明','',500):''),async (data, formEl)=>{
        const raw = Object.fromEntries(data);
        if (usage && !raw.businessId) delete raw.businessId;
        const payload = {...raw,quantity:Number(data.get('quantity'))};
        await request(url,{method:'POST',payload,key:writeKeyFor(formEl, url, payload)});
        notify(usage ? '权益核销已记录' : '会员权益已添加');
        return ()=>customer(id);
      },control('返回客户档案','customer',id));
  }

  async function updateUsageStatus(key) {
    const [customerId, usageId, serviceStatus] = key.split('/');
    await request(`${path('customers',customerId)}/usage/${encodeURIComponent(usageId)}`, {
      method: 'PUT', payload: { serviceStatus, voided: false }
    });
    notify('服务状态已更新');
    return customer(customerId);
  }

  function voidUsageForm(key) {
    const [customerId, usageId] = key.split('/');
    backTarget = { name: 'customer', id: customerId };
    form('撤销权益核销',
      '<p>撤销后该次核销消耗的额度将自动返还给客户对应权益，并记入系统审计日志。</p>' +
      input('voidReason', '撤销原因', '', 'maxlength="200" placeholder="例如：活动取消或重复核销冲正"'),
      async data => {
        await request(`${path('customers',customerId)}/usage/${encodeURIComponent(usageId)}`, {
          method: 'PUT', payload: { voided: true, voidReason: data.get('voidReason') || '冲正撤销' }
        });
        notify('已撤销核销并返还权益次数');
        return () => customer(customerId);
      }, control('返回客户档案', 'customer', customerId), '确认撤销');
  }

  function deleteBusinessForm(id) {
    backTarget = { name: 'business', id };
    form('删除业务记录',
      '<p>仅允许删除未关联营收记录且未关联有效核销记录的手工业务。删除操作将记入审计日志且不可恢复。</p>',
      async () => {
        await request(path('business', id), { method: 'DELETE' });
        notify('业务记录已删除');
        return () => list('business');
      }, control('返回业务详情', 'business', id), '确认删除');
  }

  async function businessForm(id,customerId='',call=view) {
    backTarget = id ? { name: 'business', id } : customerId ? { name: 'customer', id: customerId } : { name: 'list', id: 'business' };
    lastRequest = { name: id ? 'edit-business' : 'new-business', id: id || customerId };
    showPage(id ? '编辑业务' : '登记业务', '<p class="crm-empty" role="status">正在加载表单…</p>');
    const [detail, rawPeople, customerRes] = await Promise.all([
      id ? request(path('business',id)) : null,
      request('/employees'),
      id ? null : searchCustomers('', 30)
    ]);
    if (call !== view || !active) return;
    const people = Array.isArray(rawPeople) ? [...rawPeople] : [];
    const customers = customerRes ? [...customerRes.items] : [];
    let preselected = customerId ? customers.find(c => c.id === customerId) || null : null;
    if (!id && customerId && !preselected) {
      try {
        const cd = await request(path('customers', customerId));
        if (call !== view || !active) return;
        if (cd?.customer) { preselected = cd.customer; customers.unshift(preselected); }
      } catch { /* Proceed with queried options. */ }
    }
    if (!id && !customers.length) throw new Error('请先录入客户档案，或请管理员分配客户');
    if (id && !detail?.canEdit) throw new Error('没有权限修改此业务');
    const b = detail?.business;
    const previouslySelected = new Set((detail?.participants || []).map(p=>p.id));
    const eligibleCount = people.length;
    const eligible = new Set(people.map(p=>p.id));
    (detail?.participants || []).forEach(p=>{ if (!people.some(v=>v.id===p.id)) people.push(p); });
    const owners = people.filter(p=>eligible.has(p.id) || p.id===b?.ownerId);
    if (detail?.responsible && !owners.some(p=>p.id===detail.responsible.id)) owners.push(detail.responsible);
    const peopleFields = select('ownerId','业务负责人',option('','请选择负责人',b?.ownerId || '')+peopleOptions(owners,b?.ownerId),'required')+
      `<fieldset class="crm-people"><legend>参与员工</legend><p data-crm-count role="status"></p>${people.map(p=>
        `<label class="crm-check"><input type="checkbox" name="participants" value="${value(p.id)}"
          ${previouslySelected.has(p.id)?'checked':''}>${value(p.name)} · ${value(p.department)}
          ${eligible.has(p.id)?'':'（历史成员）'}</label>`).join('')}</fieldset>`;
    const businessFields = (id ? '' : customerPickerHtml('customerId', '客户', '请选择客户', customers, customerId, customerRes?.total ?? customers.length))+
      select('kind','业务类型',options(businessKinds,b?.kind))+
      input('title','业务标题',b?.title,'required maxlength="150"')+
      input('businessDate','业务日期',b?.businessDate || dateKey(),'type="date" required')+
      select('status','交付状态',options(businessStatuses,b?.status))+notes('业务说明',b?.notes);
    form(b?.imported?'维护业务人员':b?'编辑业务':'登记业务',
      (b?.imported?'':businessFields)+peopleFields,async (data, formEl)=>{
        const participants = data.getAll('participants');
        if (participants.length > MAX_PARTICIPANTS) throw new Error('最多选择 100 位参与员工');
        const values = Object.fromEntries(data);
        const payload = b?.imported ? {ownerId:values.ownerId,participants}
          : {...values,customerId:b?.customerId || values.customerId,participants};
        const endpoint = id?path('business',id)+(b.imported?'/staff':''):'/business';
        const result = await request(endpoint,
          {method:id?'PUT':'POST',payload,key:id?'':writeKeyFor(formEl, endpoint, payload)});
        notify('业务记录已保存');
        return ()=>business(result.id);
      },id?control('返回业务记录','business',id):customerId?control('返回客户档案','customer',customerId):control('返回业务记录','list','business'), '保存', formEl => {
      if (!id) {
        bindCustomerPicker(formEl, { fieldName: 'customerId', placeholder: '请选择客户', initialSelected: preselected });
      }
      const checklist = formEl.querySelector('.crm-people');
      if (!checklist) return;
      const boxes = [...checklist.querySelectorAll('input')];
      const label = checklist.querySelector('[data-crm-count]');
      const updateCount = () => {
        const count = boxes.filter(box=>box.checked).length;
        label.textContent = `已选 ${count} / ${people.length} 人${people.length>MAX_PARTICIPANTS?'（最多可选 100 人）':''}`;
        if (people.length !== eligibleCount) label.textContent += '，含历史成员';
        boxes.forEach(box=>box.disabled = !box.checked && count>=MAX_PARTICIPANTS);
      };
      checklist.addEventListener('change',updateCount);
      updateCount();
    });
  }

  function importForm() {
    if (!management()) return;
    screen = 'import';
    backTarget = { name: 'list', id: 'customers' };
    lastRequest = { name: 'import', id: '' };
    form('导入 Excel',`<ol class="crm-steps">
        <li><b>第一步：下载 20 列单表模板</b><p>下载最新 20 列单表「线上商城订单」标准 .xlsx 模板，直接匹配公司线上商城导出格式，单次最多支持 20,000 行。</p>
          <div class="crm-toolbar">${control('下载 Excel 模板','template')}</div></li>
        <li><b>第二步：选择商城导出的 .xlsx 或 .csv 文件</b><p>单文件不超过 20 MiB，支持 UTF-8 / GBK 编码 CSV 与标准 .xlsx，请勿在单元格内使用公式。</p>
          <label>选择 .xlsx 或 .csv 文件<input name="file" type="file" accept=".xlsx,.csv,${CSV},${XLSX}" required></label></li>
        <li><b>第三步：点击开始导入</b><p>系统将自动按手机号归并客户与会员并写入订单实付金额与物流明细；如有格式问题会标明行号与列名并整批回滚。</p></li>
      </ol>`,async data=>{
      const file = data.get('file');
      const lower = (file?.name || '').toLowerCase();
      if ((!lower.endsWith('.xlsx') && !lower.endsWith('.csv')) || file.size > MAX_IMPORT_BYTES || !file.size) {
        throw new Error('请选择不超过 20 MiB 的 .xlsx 或 .csv 文件');
      }
      const result = await request('/store/import',{method:'POST',payload:file,raw:true});
      return ()=>{
        screen = 'import-result';
        backTarget = { name: 'import', id: '' };
        showPage('导入完成',`<section class="crm-section">
          <h3>导入完成</h3>
          <p role="status">新增会员 ${result.membersCreated} 条，更新 ${result.membersUpdated} 条。新增订单 ${result.ordersCreated} 条，更新 ${result.ordersUpdated} 条。</p>
          <div class="crm-toolbar">${control('继续导入','import')}${control('查看业务记录','list','business','primary-button')}</div>
        </section>`);
      };
    }, control('返回客户档案','list','customers'), '开始导入', null, 'import');
  }

  function bytesToBase64(bytes) {
    const CHUNK = 0x8000;
    const parts = [];
    for (let i = 0; i < bytes.length; i += CHUNK) {
      parts.push(String.fromCharCode.apply(null, bytes.subarray(i, i + CHUNK)));
    }
    return btoa(parts.join(''));
  }

  async function template() {
    const bytes = new Uint8Array(await request('/store/template',{binary:true}));
    device.saveTemplate(bytesToBase64(bytes));
    notify('已获取 Excel 模板，请选择保存位置');
  }

  async function exportLedger() {
    const bytes = new Uint8Array(await request('/export',{binary:true}));
    const fileName = `潘多拉客户与业务台账-${dateKey()}.xlsx`;
    if (typeof device?.saveExport === 'function') {
      device.saveExport(bytesToBase64(bytes), fileName);
      notify('已生成台账 Excel，请选择保存位置');
    } else if (typeof device?.saveTemplate === 'function') {
      device.saveTemplate(bytesToBase64(bytes));
      notify('已生成台账 Excel，请选择保存位置');
    } else {
      const blob = new Blob([bytes], { type: XLSX });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url; a.download = fileName; a.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
      notify('已导出台账 Excel');
    }
  }

  async function participation(call=view, range = participationRange) {
    participationRange = { from: range?.from || '', to: range?.to || '' };
    const yr = dateKey().slice(0,4);
    open('我的业务参与','<div class="crm-mobile"><p role="status">正在加载…</p></div>');
    let rows;
    if (allowed()) {
      try {
        rows = await request('/participation/me', {
          method: 'POST',
          payload: { from: participationRange.from || null, to: participationRange.to || null }
        });
      } catch {
        rows = null;
      }
    }
    if (!rows) {
      const params = new URLSearchParams();
      if (participationRange.from) params.set('from', participationRange.from);
      if (participationRange.to) params.set('to', participationRange.to);
      const q = params.toString() ? '?' + params : '';
      rows = await api('/crm/participation/me' + q);
    }
    if (call !== view) return;
    const total = rows.length;
    const responsibleCount = rows.filter(r => r.responsible).length;
    const completedCount = rows.filter(r => r.status === 'COMPLETED').length;
    const byKind = {};
    for (const r of rows) byKind[r.kind] = (byKind[r.kind] || 0) + 1;
    const byKindText = Object.entries(byKind).map(([k,v]) => `${businessKinds[k] || k} ${v}`).join(' · ') || '暂无分布';
    const rangeHtml = `<form class="crm-part-range" data-crm-part-range>
      ${input('from','开始日期',participationRange.from,'type="date"')}
      ${input('to','结束日期',participationRange.to,'type="date"')}
      <div class="crm-toolbar">
        <button type="submit" class="primary-button">筛选时段</button>
        ${control(`${yr} 全年`,'participation-year',yr)}
        ${control('全部时段','participation-all','')}
      </div>
    </form>`;
    const summaryHtml = `<div class="crm-part-summary">
      <div><span>参与总计</span><strong>${total} 场</strong><small>负责 ${responsibleCount} · 协办 ${total - responsibleCount}</small></div>
      <div><span>已完成场次</span><strong>${completedCount} 场</strong><small>${value(byKindText)}</small></div>
    </div>`;
    const listHtml = rows.map(r => `<section class="crm-section">
      ${r.title ? `<h3>${value(r.title)}</h3>` : ''}
      ${fields([['业务编号',r.businessNumber || r.businessId],['业务类型',businessKinds[r.kind] || r.kind],
        ['业务日期',r.businessDate],['状态',businessStatuses[r.status] || r.status],['参与方式',r.responsible?'负责人':'参与员工']])}
      ${r.canOpenDetail ? `<div class="crm-toolbar">${button('查看业务详情','crm-open-business',r.businessId,'soft-button')}</div>` : ''}
    </section>`).join('') || none('所选时段暂无参与记录');
    open('我的业务参与',`<div class="crm-mobile">${rangeHtml}${summaryHtml}${listHtml}</div>`);
    const formEl = document.querySelector('[data-crm-part-range]');
    if (formEl) {
      formEl.addEventListener('submit', event => {
        event.preventDefault();
        const fd = new FormData(formEl);
        const from = fd.get('from') || '', to = fd.get('to') || '';
        if (from && to && from > to) return notify('开始日期不能晚于结束日期', true);
        void action('participation-range', `${from}|${to}`);
      });
    }
  }

  function back() {
    if (!active) return false;
    if (backTarget) {
      const next = backTarget;
      backTarget = null;
      void action(next.name, next.id);
      return true;
    }
    return false;
  }

  async function enter() {
    return action('open', '');
  }

  async function action(name,id) {
    const changesView = !['template', 'export'].includes(name);
    const call = changesView ? ++view : view;
    try {
      if (name === 'participation') return await participation(call, participationRange);
      if (name === 'participation-year') return await participation(call, { from: `${id}-01-01`, to: `${id}-12-31` });
      if (name === 'participation-all') return await participation(call, { from: '', to: '' });
      if (name === 'participation-range') {
        const [from, to] = String(id || '').split('|');
        return await participation(call, { from, to });
      }
      if (!allowed()) return;
      if (!active) {
        active = true;
        showPage('客户与业务','<p class="crm-empty" role="status">正在验证 App 授权…</p>');
        if (name === 'open') { await updateAccess(); if (accessRequest) await accessRequest; }
      }
      if (call !== view) return;
      switch(name) {
        case 'open': return await list('customers',call);
        case 'list': return await list(id || 'customers',call);
        case 'customer': return await customer(id,call);
        case 'business': return await business(id,call);
        case 'new-customer': return await customerForm('',call);
        case 'edit-customer': return await customerForm(id,call);
        case 'merge-customer': return await mergeCustomerForm(id,call);
        case 'membership': return await membershipForm(id,call);
        case 'entitlement': return await entitlementForm(id,false,call);
        case 'usage': return await entitlementForm(id,true,call);
        case 'usage-status': return await updateUsageStatus(id);
        case 'usage-void': return voidUsageForm(id);
        case 'new-business': return await businessForm('',id,call);
        case 'edit-business': return await businessForm(id,'',call);
        case 'delete-business': return deleteBusinessForm(id);
        case 'import': return importForm();
        case 'template': return await template();
        case 'export': return await exportLedger();
        case 'retry':
          if (lastRequest) return await action(lastRequest.name, lastRequest.id);
          return await list(tab, call);
      }
    } catch (error) {
      if (call !== view) return;
      if (name.startsWith('participation')) {
        open('我的业务参与',`<div class="crm-mobile"><p class="crm-error" role="alert">${value(error.message)}</p>${control('重试','participation','')}</div>`);
        return;
      }
      if (!active) return;
      if (name === 'template' || name === 'export') {
        notify(error.message, true);
        return;
      }
      const extraBack = backTarget ? control('返回上级', backTarget.name, backTarget.id) : '';
      showError('客户与业务', error, name, id, extraBack);
    }
  }

  return {allowed, updateAccess, action, enter, back, markup, mount, dismiss, revokeSession, reset, device: Boolean(device)};
}
