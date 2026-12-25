/* 企业人事、动态权限、客户事项、商城订单与财务营收管理 */
window.createPandoraCrm = function createPandoraCrm(ui) {
  'use strict';
  const {state, esc, api, action, cell, table, paginated, toolbar, selectFilter, searchMatch,
    detailGrid, formActions, openDialog, confirmAction, mutate, tag, toast, roles, showFormError} = ui;

  const permLabels = {
    CUSTOMER_MANAGE: '客户档案管理',
    CONFIDENTIAL_CUSTOMER_VIEW: '机密客户查看',
    SERVICE_ITEM_MANAGE: '服务事项管理',
    MALL_ORDER_VIEW: '商城订单查看',
    MALL_IMPORT: '商城表格导入',
    REBATE_AMOUNT_VIEW: '返还与资金查看',
    FINANCE_VIEW: '营收台账查看',
    FINANCE_MANAGE: '营收记账与导出',
    HR_ONBOARDING: '人事入职与合同',
    LOTTERY_METRICS_VIEW: '抽奖/活动数据查看'
  };
  const scopeLabels = { ALL: '全公司', DEPARTMENT: '本部门', ASSIGNED: '指定授权' };
  const contractTypeLabels = {
    LABOR: '劳动合同', SERVICE: '劳务协议', INTERNSHIP: '实习协议',
    PARTNER: '合伙协议', SHAREHOLDER: '股东协议'
  };
  const contractStatuses = {
    VALID: '有效', INDEFINITE: '长期有效', EXPIRING: '30 天内到期',
    PENDING: '待生效', EXPIRED: '已到期', MISSING: '待补录合同'
  };
  const customerTypes = { PERSON: '个人', COMPANY: '企业' };
  const customerTiers = { NORMAL: '普通客户', VIP: '重要 VIP', CONFIDENTIAL: '机密核心' };
  const serviceKinds = {
    TICKETING: '线下赛演票务', PRIVATE_BANQUET: '高端私宴',
    BUSINESS_VISIT: '企业参访', SALON: '线下沙龙',
    MEMBER_SERVICE: '会员服务', OTHER: '其他事项'
  };
  const allKinds = { MALL_ORDER: '线上商城', ...serviceKinds };
  const statuses = { PLANNED: '待开展', IN_PROGRESS: '进行中', COMPLETED: '已完成', CANCELLED: '已取消' };
  const paymentStatuses = { PENDING: '待收款', RECEIVED: '已收款', REFUNDED: '已退款', REVIEW: '部分退款待核对', PARTIAL: '部分退款已核对' };
  const revenueSources = {
    MALL_ORDER: '商城订单', SERVICE_ITEM: '服务事项',
    MEMBERSHIP_FEE: '客户会员费', OTHER: '其他经营收入'
  };
  const manualRevenueSources = {
    SERVICE_ITEM: '服务事项', MEMBERSHIP_FEE: '客户会员费', OTHER: '其他经营收入'
  };
  const syncStatuses = { SUCCEEDED: '成功', FAILED: '失败', RUNNING: '同步中' };

  const pages = {
    staff: ['人事与账号', 'HR & ACCOUNTS', '一站式入职建号（含合同与 PDF）、员工档案、动态授权与离职办理'],
    customers: ['客户档案', 'CUSTOMERS', '查看客户类型、负责部门与授权状态；创始人与授权人可看脱敏活动与返还概览'],
    serviceItems: ['事项登记', 'SERVICE ITEMS', '线下服务与活动事项开展概览与脱敏台账（编号 SX-）'],
    mallOrders: ['商城订单', 'MALL ORDERS', '独立承接线上商城导入与同步订单的脱敏明细与物流状态'],
    revenue: ['营收台账', 'REVENUE', '按商城订单、服务事项、客户会员费与其他收入查询收款、退款、待收款及净额'],
    store: ['商城同步与导入', 'STORE SYNC & IMPORT', '查看线上商城同步状态，或上传 20 列单表 .xlsx / .csv 脱敏直传导入']
  };

  const isMgmtWrite = () => (state.access?.managementWrite ?? state.access?.management) === true;
  const isMgmtRead = () => state.access?.managementRead === true || isMgmtWrite();
  const perms = () => state.access?.permissions || [];
  const hasPerm = p => isMgmtWrite() ? (p !== 'LOTTERY_METRICS_VIEW' || canSeeLottery()) : perms().includes(p);
  const canSeeLottery = () => state.access?.canSeeLotteryMetrics === true || state.user?.role === 'FOUNDER' || perms().includes('LOTTERY_METRICS_VIEW');
  const canSeeRebate = () => state.access?.canSeeRebateAmount === true || isMgmtRead() || hasPerm('REBATE_AMOUNT_VIEW') || hasPerm('FINANCE_VIEW') || hasPerm('FINANCE_MANAGE');
  const canOnboard = () => state.access?.canOnboard === true || isMgmtWrite() || hasPerm('HR_ONBOARDING');
  const memberRoles = () => ({
    EMPLOYEE: '员工', TEAM_LEAD: '团队长', PARTNER: '合伙人',
    ...(isMgmtWrite() ? { DEPT_MANAGER: '部门主管', SHAREHOLDER: '股东' } : {})
  });
  const canManagePerms = () => state.access?.canManagePermissions === true || isMgmtWrite() || state.access?.canDelegateDepartment === true;
  const canWriteRevenue = () => isMgmtWrite() || hasPerm('FINANCE_MANAGE');
  const canWriteHr = () => isMgmtWrite() || hasPerm('HR_ONBOARDING');

  const canOpen = page => {
    if (page === 'staff') return isMgmtRead() || canOnboard() || canManagePerms();
    if (page === 'customers') return isMgmtRead() || hasPerm('CUSTOMER_MANAGE');
    if (page === 'serviceItems') return isMgmtRead() || hasPerm('SERVICE_ITEM_MANAGE');
    if (page === 'mallOrders') return isMgmtRead() || hasPerm('MALL_ORDER_VIEW');
    if (page === 'revenue') return isMgmtRead() || hasPerm('FINANCE_VIEW') || hasPerm('FINANCE_MANAGE');
    if (page === 'store') return isMgmtRead() || hasPerm('MALL_IMPORT');
    return false;
  };
  const accessSummary = access => {
    const list = (access?.permissions || []).map(p => permLabels[p] || p);
    return list.length ? list.slice(0, 2).join(' · ') + (list.length > 2 ? '…' : '') : '已授权成员';
  };

  const isPage = page => Object.hasOwn(pages, page);
  const isServerPaged = page => ['customers', 'serviceItems', 'mallOrders', 'revenue'].includes(page);
  const recordPath = (base, id) => base + '/' + encodeURIComponent(id);
  const staffPath = id => recordPath('/crm/staff', id);
  const today = () => new Date().toLocaleDateString('sv-SE', { timeZone: 'Asia/Shanghai' });
  const money = value => value == null ? '—' : new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' }).format(value);
  const value = item => esc(item || '—');
  const option = (id, label, current) => '<option value="' + esc(id) + '"' + (id === current ? ' selected' : '') + '>' + esc(label) + '</option>';
  const enumOptions = (items, current) => Object.entries(items).map(([id, label]) => option(id, label, current)).join('');
  const select = (name, label, options, attrs = '') => '<label>' + label + '<select name="' + name + '" ' + attrs + '>' + options + '</select></label>';
  const input = (name, label, current = '', attrs = '') => '<label>' + label + '<input name="' + name + '" value="' + esc(current) + '" ' + attrs + '></label>';
  const notes = (name, label, current = '', limit = 1000) => '<label class="full">' + label + '<textarea name="' + name + '" maxlength="' + limit + '" rows="4">' + esc(current) + '</textarea></label>';
  const checkbox = (name, label, checked, attrs = '') => '<label class="check-label full"><input type="checkbox" name="' + name + '" ' + (checked ? 'checked' : '') + ' ' + attrs + '>' + label + '</label>';
  const section = (title, body, actions = '') => '<section class="detail-section"><div class="table-top"><h3>' + title + '</h3><div class="row-actions">' + actions + '</div></div>' + body + '</section>';
  const links = (name, id, label = '查看', cls = 'row-link') => action(name, id, label, cls);
  const writeButton = (name, id, label) => action(name, id, label, 'btn');
  const submitButton = (name, id, label) => action(name, id, label, 'btn primary');
  const compactTable = (title, headers, rows) => table(title, headers, rows, rows.length, '');
  let lastImportSummary = null;
  let lastMetaCache = null;

  function dates() {
    const end = today();
    return { from: state.crmRange?.from || end.slice(0, 7) + '-01', to: state.crmRange?.to || end };
  }

  const MAX_IMPORT_BYTES = 20 * 1024 * 1024;

  async function load(page) {
    if (page === 'customers') {
      const f = state.filters.customers || {};
      const qs = new URLSearchParams({ page: String(state.pages.customers || 1), size: '20' });
      if (f.q?.trim()) qs.set('keyword', f.q.trim());
      if (f.type) qs.set('type', f.type);
      if (f.department) qs.set('department', f.department);
      const metricsPromise = (canSeeLottery() || canSeeRebate())
        ? api('/crm/overview/member-metrics?page=1&size=10' + (f.department ? '&department=' + encodeURIComponent(f.department) : '')).catch(() => null)
        : Promise.resolve(null);
      const [res, memberMetrics] = await Promise.all([api('/crm/summary/customers?' + qs), metricsPromise]);
      const items = Array.isArray(res) ? res : (res.items || []);
      const report = Array.isArray(res) ? null : res;
      return { customers: items, customersPage: report, memberMetrics };
    }
    if (page === 'serviceItems') {
      const f = state.filters.serviceItems || {};
      const qs = new URLSearchParams({ page: String(state.pages.serviceItems || 1), size: '20' });
      if (f.q?.trim()) qs.set('keyword', f.q.trim());
      if (f.kind) qs.set('kind', f.kind);
      if (f.status) qs.set('status', f.status);
      const [res, overview] = await Promise.all([
        api('/crm/summary/service-items?' + qs),
        api('/crm/overview/service-items').catch(() => [])
      ]);
      return { serviceItems: res.items || [], serviceItemsPage: res, overview: Array.isArray(overview) ? overview : [] };
    }
    if (page === 'mallOrders') {
      const f = state.filters.mallOrders || {};
      const qs = new URLSearchParams({ page: String(state.pages.mallOrders || 1), size: '20' });
      if (f.q?.trim()) qs.set('keyword', f.q.trim());
      if (f.status) qs.set('status', f.status);
      const res = await api('/crm/summary/mall-orders?' + qs);
      return { mallOrders: res.items || [], mallOrdersPage: res };
    }
    if (page === 'staff') {
      const [staffList, expiring] = await Promise.all([
        api('/crm/staff'),
        (isMgmtRead() || canOnboard()) ? api('/crm/contracts/expiring').catch(() => []) : Promise.resolve([])
      ]);
      return { staff: staffList, users: staffList, expiring };
    }
    if (page === 'store') {
      return { storeSync: await api('/crm/store/sync') };
    }
    const range = new URLSearchParams(dates());
    const f = state.filters.revenue || {};
    range.set('page', String(state.pages.revenue || 1));
    range.set('size', '20');
    if (f.q?.trim()) range.set('keyword', f.q.trim());
    if (f.sourceType) range.set('sourceType', f.sourceType);
    if (f.kind) range.set('kind', f.kind);
    if (f.status) range.set('status', f.status);
    return { revenue: await api('/crm/revenue?' + range) };
  }

  function toolbarTable(title, headers, list, row, extra, report = null) {
    const p = paginated(list, report);
    return toolbar(extra) + table(title, headers, p.items.map(row), report?.total ?? list.length, p.footer);
  }

  function readOnlyNotice() {
    if (state.user?.role === 'SHAREHOLDER') {
      return '<p class="section-note">当前账号为股东只读视图，仅可查看全公司脱敏汇总统计，不可执行新增、修改、删除或附件下载操作。</p>';
    }
    if (state.user?.role === 'DEPT_MANAGER' && !isMgmtRead() && !canOnboard() && state.page === 'staff') {
      return '<p class="section-note">当前为部门主管视角：可查看本部门成员并在自身权限范围内动态分配权限。</p>';
    }
    return '';
  }

  // ======================== 客户档案（含创始人脱敏概览） ========================

  function customersPage() {
    const report = state.data.customersPage;
    const list = state.data.customers || [];
    const metrics = state.data.memberMetrics;
    const canAssignCust = canManagePerms();
    const departments = [...new Set(list.map(c => c.department).filter(Boolean))].sort();

    let metricsHtml = '';
    if (metrics && (canSeeLottery() || canSeeRebate())) {
      const cards = [
        '<div><span>商城建档会员</span><strong>' + (metrics.memberCount ?? 0) + '</strong><small>当前权限范围内</small></div>',
        ...(metrics.totalActivityCount != null ? [
          '<div><span>累计活动/抽奖次数</span><strong>' + metrics.totalActivityCount + '</strong><small>创始人专属脱敏统计</small></div>',
          '<div><span>累计未中奖次数</span><strong>' + metrics.totalMissedPrizeCount + '</strong><small>创始人专属脱敏统计</small></div>'
        ] : []),
        ...(metrics.totalSavedAmount != null ? [
          '<div><span>累计返还/已省金额</span><strong>' + money(metrics.totalSavedAmount) + '</strong><small>授权资金汇总</small></div>'
        ] : [])
      ];
      const metricItems = metrics.page?.items || [];
      const metricHeaders = ['客户编号', '客户类型', '负责部门', '会员等级',
        ...(canSeeLottery() ? ['活动次数', '未中奖次数'] : []),
        ...(canSeeRebate() ? ['返还/已省金额'] : [])];
      const metricRows = metricItems.map(m =>
        cell(esc(m.customerId)) +
        cell(customerTypes[m.customerType] || m.customerType) +
        cell(esc(m.department || '公共池')) +
        cell(esc(m.membershipTier || '商城会员')) +
        (canSeeLottery() ? cell(m.activityCount == null ? '—' : String(m.activityCount)) + cell(m.missedPrizeCount == null ? '—' : String(m.missedPrizeCount)) : '') +
        (canSeeRebate() ? cell(money(m.savedAmount)) : '')
      );
      metricsHtml = '<div class="highlight-summary">' + cards.join('') + '</div>'
        + (metricRows.length ? compactTable('会员活动与返还概览（脱敏编号）', metricHeaders, metricRows) : '');
    }

    return readOnlyNotice() + metricsHtml + toolbarTable('客户档案',
      ['客户编号', '类型', '分级', '负责部门', '授权状态', ...(canAssignCust ? ['操作'] : [])],
      list,
      c => cell(esc(c.id)) +
        cell(customerTypes[c.type] || c.type) +
        cell(tag(customerTiers[c.tier] || '普通客户', c.tier === 'CONFIDENTIAL' ? 'purple' : c.tier === 'VIP' ? 'amber' : '')) +
        cell(esc(c.department || '公共池')) +
        cell(c.assigned === false ? tag('未授权/公共池', 'amber') : tag('已授权', 'green')) +
        (canAssignCust ? cell(links('crm-customer-grants', c.id, '分配授权')) : ''),
      selectFilter('type', '客户类型', Object.entries(customerTypes)) +
        (departments.length ? selectFilter('department', '负责部门', departments.map(d => [d, d])) : ''),
      report);
  }

  // ======================== 事项登记 (6 类, SX-, 无商城订单) ========================

  function serviceItemsPage() {
    const overview = state.data.overview || [];
    const report = state.data.serviceItemsPage;
    const list = state.data.serviceItems || [];
    const overviewCards = overview.length
      ? '<section class="crm-overview-grid" aria-label="六大服务事项开展概览">' + overview.map(item =>
          '<article class="crm-overview-card"><span>' + esc(serviceKinds[item.kind] || item.kind) + '</span><strong>' + item.total + '</strong><small>待开展 ' + item.planned + ' · 进行中 ' + item.inProgress + ' · 已完成 ' + item.completed + '</small></article>'
        ).join('') + '</section>' : '';
    return readOnlyNotice() + overviewCards + toolbarTable('事项登记',
      ['事项编号', '分类', '负责部门', '关联客户编号', '日期', '状态'],
      list,
      b => cell(esc(b.itemNumber || ('SX-' + String(b.id).slice(0, 11).toUpperCase()))) +
        cell(esc(serviceKinds[b.kind] || b.kind)) +
        cell(esc(b.department || '—')) +
        cell(esc(b.customerId || '公开/多客事项')) +
        cell(esc(b.businessDate)) +
        cell(tag(statuses[b.status] || b.status, b.status === 'COMPLETED' ? 'green' : '')),
      selectFilter('kind', '事项分类', Object.entries(serviceKinds)) +
        selectFilter('status', '交付状态', Object.entries(statuses)),
      report);
  }

  // ======================== 商城订单 (独立视图) ========================

  function mallOrdersPage() {
    const report = state.data.mallOrdersPage;
    const list = state.data.mallOrders || [];
    const showMoney = canSeeRebate();
    const headers = ['订单编号', '客户编号', '下单日期', '状态', ...(showMoney ? ['订单 / 实付金额'] : []), '快递与脱敏明细'];
    return readOnlyNotice() + toolbarTable('商城订单', headers, list, b => {
      const so = b.storeOrder;
      const moneyCell = showMoney
        ? cell(so ? money(so.paidAmount) + (so.orderAmount != null ? '<div class="cell-sub">原价 ' + money(so.orderAmount) + '</div>' : '') : '—')
        : '';
      const soCell = so
        ? '<div class="cell-sub">' + (so.expressCompany ? esc(so.expressCompany) + ' · ' : '') +
          (so.trackingNo ? esc(so.trackingNo) + ' · ' : '') +
          (so.orderStatusRaw ? esc(so.orderStatusRaw) + ' ' : '') +
          links('crm-store-order-detail', b.id, '查看脱敏明细') + '</div>'
        : '<span class="cell-sub">—</span>';
      return cell(esc(so?.orderNo || b.id)) +
        cell(esc(b.customerId || '—')) +
        cell(esc(b.businessDate)) +
        cell(tag(statuses[b.status] || b.status, b.status === 'COMPLETED' ? 'green' : '')) +
        moneyCell +
        cell(soCell);
    }, selectFilter('status', '订单状态', Object.entries(statuses)), report);
  }

  function storeOrderMaskedDetail(businessId) {
    const biz = (state.data.mallOrders || state.data.business || []).find(b => b.id === businessId);
    const so = biz?.storeOrder;
    if (!so) return toast('该订单没有关联的商城订单明细', true);
    const orderedText = so.orderedAt ? String(so.orderedAt).replace('T', ' ').slice(0, 19) : '—';
    const showMoney = canSeeRebate();
    openDialog('线上商城订单（脱敏明细）',
      '<p class="section-note">为保护客户隐私，Web 管理端仅展示订单号、商品与物流等脱敏业务信息；客户姓名、收货人、手机号与收货地址仅限授权人员在 App 端查看。</p>' +
      detailGrid([
        ['订单编号', so.orderNo || '—'],
        ['客户编号', biz.customerId || '—'],
        ['交易单号', so.tradeNo || '—'],
        ...(showMoney ? [
          ['订单金额', so.orderAmount != null ? money(so.orderAmount) : '—'],
          ['实付金额', so.paidAmount != null ? money(so.paidAmount) : '—'],
          ['商城支付状态', so.paymentStatusRaw || '—']
        ] : []),
        ['下单时间', orderedText],
        ['商城订单状态', so.orderStatusRaw || '—'],
        ['快递公司', so.expressCompany || '—'],
        ['快递单号', so.trackingNo || '—']
      ]) +
      section('商品信息', '<div class="prose">' + value(so.productInfo) + '</div>'),
      'MALL ORDER');
  }

  // ======================== 营收台账 ========================

  function revenuePage() {
    const { from, to } = dates(), report = state.data.revenue, writable = canWriteRevenue();
    const f = state.filters.revenue || {};
    const serverPaged = report.total != null && report.size != null;
    const entries = serverPaged ? (report.entries || []) : (report.entries || []);
    const totalCount = serverPaged ? report.total : entries.length;
    const emptyHint = !totalCount && !f.q && !f.sourceType && !f.status
      ? '<p class="section-note">当前统计时段（' + esc(from) + ' 至 ' + esc(to) + '）暂无营收记录，可调整上方开始或结束日期查看跨月数据。</p>' : '';
    return readOnlyNotice() +
      '<form class="toolbar" id="crm-revenue-range">' + input('from', '开始日期', from, 'type="date" required') +
      input('to', '结束日期', to, 'type="date" required') + '<button class="btn" type="submit">查询时段</button>' +
      (writable || isMgmtRead() ? action('crm-export-revenue', '', '导出 Excel', 'btn') : '') + '</form>' +
      '<p class="section-note">口径说明：支持按商城订单、服务事项、客户会员费与其他经营收入独立入账。净额 = 已收款 − 已退款。商城按下单日统计，部分退款待核对订单暂不计入金额。</p>' +
      emptyHint +
      compactTable('按收入来源与分类汇总', ['收入来源 / 分类', '已收款', '已退款', '待收款', '已核对净额', '待核对笔数'], (report.totals || []).map(t =>
        cell(esc(t.label || allKinds[t.kind] || revenueSources[t.sourceType] || '其他收入')) +
        cell(money(t.received)) + cell(money(t.refunded)) + cell(money(t.pending)) + cell(money(t.net)) + cell(String(t.reviewCount || 0)))) +
      toolbarTable('营收明细', ['日期', '收入来源', '单据 / 事项编号', '流水 / 订单号', '实付金额', '状态', '操作'], entries, r =>
        cell(esc(r.entryDate)) +
        cell(esc(revenueSources[r.sourceType] || '服务事项') + (r.kind ? '<div class="cell-sub">' + esc(allKinds[r.kind] || r.kind) + '</div>' : '')) +
        cell(value(r.businessNumber) + (r.description ? '<div class="cell-sub">' + esc(r.description) + '</div>' : '')) +
        cell(value(r.referenceNo) + (r.orderNo && r.orderNo !== r.referenceNo ? '<div class="cell-sub">订单 ' + esc(r.orderNo) + '</div>' : '')) +
        cell(money(r.amount) + (r.orderAmount != null && Number(r.orderAmount) !== Number(r.amount) ? '<div class="cell-sub">原价 ' + money(r.orderAmount) + '</div>' : '')) +
        cell((paymentStatuses[r.status] || esc(r.status)) +
          (r.confirmedRefund != null ? '<div>已退 ' + money(r.confirmedRefund) + '</div>' : '') +
          (r.refundReason ? '<small>' + esc(r.refundReason) + '</small>' : '') +
          (r.originalRevenueId ? '<div>原收款 ' + esc(r.originalRevenueId) + '</div>' : '')) +
        cell(revenueActions(r, writable)),
      selectFilter('sourceType', '收入来源', Object.entries(revenueSources)) +
        selectFilter('status', '收款状态', Object.entries(paymentStatuses)),
      serverPaged ? report : null);
  }

  // ======================== 统一「人事与账号」中心 ========================

  function staffDates() {
    return { from: state.staffExportRange?.from || '', to: state.staffExportRange?.to || '' };
  }

  function contractStatusBadge(s) {
    if (s.contractStatus === 'MISSING') return tag('待补录合同', 'red');
    if (s.missingContractPdf) return tag(contractStatuses[s.contractStatus] || '有效', 'amber') + ' ' + tag('缺扫描件', 'red');
    if (s.contractStatus === 'INDEFINITE') return tag('长期有效', 'green');
    if (s.contractStatus === 'EXPIRING') return tag('30 天内到期', 'amber');
    if (s.contractStatus === 'PENDING') return tag('待生效', 'amber');
    if (s.contractStatus === 'EXPIRED') return tag('已到期', 'red');
    return tag('有效', 'green');
  }

  function staffPage() {
    const { staff, expiring } = state.data;
    const f = state.filters.staff || {};
    const range = staffDates();
    const yearNow = today().slice(0, 4);
    const departments = [...new Set(staff.map(s => s.department))].sort();
    const rows = staff.filter(s =>
      searchMatch([s.name, s.phone || '', s.department, s.positionName || '', roles[s.role] || ''].join(' ')) &&
      (!f.department || s.department === f.department) &&
      (!f.role || s.role === f.role) &&
      (!f.contractStatus || s.contractStatus === f.contractStatus) &&
      (!f.enabled || (s.enabled !== false) === (f.enabled === 'yes'))
    );
    const canExportStaff = isMgmtRead() || canOnboard();

    return readOnlyNotice() +
      '<div class="crm-page-actions">' +
      (canExportStaff ? '<form class="toolbar" id="crm-staff-export-range" style="flex:1;margin:0">' +
        input('from', '开始日期', range.from, 'type="date"') +
        input('to', '结束日期', range.to, 'type="date"') +
        action('crm-staff-export-year', yearNow, yearNow + ' 全年导出', 'btn') +
        action('crm-export-staff', '', '导出事项参与统计', 'btn') + '</form>' : '') +
      '</div>' +
      (canExportStaff ? (expiring.length
        ? compactTable('30 天内到期的固定期限合同', ['成员', '合同', '到期日', '操作'], expiring.map(c =>
            cell(esc(c.employeeName)) + cell(esc(c.title)) + cell(esc(c.endsOn)) + cell(links('crm-staff', c.userId, '查看档案'))))
        : '<p class="section-note">未来 30 天没有待到期的固定期限合同（无固定期限合同已自动跳过）。</p>') : '') +
      toolbarTable('人事与账号名录', ['成员', '组织身份', '岗位与入职', '合同状态', '动态权限摘要', '账号状态', '操作'], rows, s => {
        const permChips = (s.permissions || []).slice(0, 2).map(p => tag((permLabels[p.permission] || p.permission) + '·' + (scopeLabels[p.dataScope] || p.dataScope), '')).join('');
        const extraPerm = (s.permissions || []).length > 2 ? ' <small class="muted">+' + ((s.permissions || []).length - 2) + '</small>' : '';
        const custGrantNote = s.customerGrantCount > 0 ? '<div class="cell-sub">授权客户 ' + s.customerGrantCount + ' 位</div>' : '';
        const protectedUser = ['ADMIN', 'FOUNDER'].includes(s.role);
        const isSelf = s.id === state.user?.id;
        const canEditTarget = canOnboard() && !protectedUser && !isSelf && (isMgmtWrite() || !['DEPT_MANAGER', 'SHAREHOLDER'].includes(s.role));
        const canPermTarget = s.enabled && canManagePerms() && (!protectedUser || (state.user?.role === 'FOUNDER' && s.role === 'ADMIN'));
        const actions = [
          links('crm-staff', s.id, '档案与合同'),
          canPermTarget ? links('crm-perms', s.id, '权限设置') : '',
          canEditTarget ? links('crm-edit-member', s.id, '编辑') : '',
          canEditTarget && s.enabled ? links('crm-suspend', s.id, '临时停用') + links('crm-offboard', s.id, '办理离职', 'row-link danger') : '',
          isMgmtWrite() && !protectedUser ? links('reset-password', s.id, '重置密码') : ''
        ].filter(Boolean).join('');

        return cell('<div class="member-cell"><span class="avatar">' + esc((s.name || '?').slice(-1)) + '</span><div><strong>' + esc(s.name) + '</strong><div class="cell-sub">' + esc(s.department) + (s.phone ? ' · ' + esc(s.phone) : '') + '</div></div></div>') +
          cell(tag(roles[s.role] || s.role, s.role === 'ADMIN' ? 'purple' : s.role === 'FOUNDER' ? 'amber' : 'green')) +
          cell(value(s.positionName) + '<div class="cell-sub">' + esc(s.hiredOn || '未填入职日') + '</div>') +
          cell(contractStatusBadge(s) + '<div class="cell-sub">' + esc(contractTypeLabels[s.contractType] || '劳动合同') + '</div>') +
          cell((s.role === 'FOUNDER' ? tag('全局全权（含抽奖）', 'amber') : s.role === 'ADMIN' ? tag('系统治理权', 'purple') : (permChips || '<span class="cell-sub">暂无CRM权限</span>') + extraPerm) + custGrantNote) +
          cell(tag(s.enabled ? '在用' : '已停用', s.enabled ? 'green' : '')) +
          cell('<div class="row-actions">' + actions + '</div>');
      },
      selectFilter('department', '部门', departments.map(d => [d, d])) +
      selectFilter('role', '身份', Object.entries({ ADMIN: '管理员', FOUNDER: '创始人', SHAREHOLDER: '股东', PARTNER: '合伙人', DEPT_MANAGER: '部门主管', TEAM_LEAD: '团队长', EMPLOYEE: '员工' })) +
      selectFilter('contractStatus', '合同状态', Object.entries(contractStatuses)) +
      selectFilter('enabled', '账号状态', [['yes', '在用'], ['no', '已停用']]));
  }

  function storePage() {
    const sync = state.data.storeSync || { enabled: false, endpointConfigured: false, running: false, recentBatches: [] };
    const writable = isMgmtWrite() || hasPerm('MALL_IMPORT');
    const statusCards = '<div class="highlight-summary">' +
      '<div><span>自动同步开关</span><strong>' + (sync.enabled ? '已启用' : '未启用') + '</strong><small>' + (sync.endpointConfigured ? '已配置商城接口地址' : '未配置接口地址') + '</small></div>' +
      '<div><span>当前执行状态</span><strong>' + (sync.running ? '同步中' : '空闲') + '</strong><small>支持定时拉取与手工触发</small></div>' +
      '<div><span>最近同步批次</span><strong>' + (sync.recentBatches?.length || 0) + '</strong><small>失败批次支持手工重试</small></div></div>';
    const importPanel = writable
      ? '<section class="panel"><div class="table-top"><h2>Web 脱敏直传导入（20 列单表 .xlsx / .csv）</h2><span>支持流式批量导入最多 20,000 行；仅返回导入计数与行号规则校验，绝不回显客户姓名或手机号</span></div>' +
        '<div class="crm-store-box"><div class="crm-page-actions">' + action('crm-store-template', '', '下载 20 列标准 Excel 模板', 'btn') +
        action('crm-store-sync', '', '立即同步线上商城', 'btn primary') + '</div>' +
        '<form id="crm-store-upload" class="toolbar"><label>选择商城导出 .xlsx 或 .csv 文件（≤ 20 MiB，最多 20,000 行）<input type="file" name="file" accept=".xlsx,.csv,text/csv,application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" required></label>' +
        '<button type="submit" class="btn primary">上传并脱敏导入</button></form>' +
        '<p id="crm-store-import-result" class="section-note" role="status"' + (lastImportSummary ? '' : ' hidden') + '>' + esc(lastImportSummary || '') + '</p></div></section>'
      : '<p class="section-note">股东账号可只读查看线上商城同步批次状态；同步触发与表格导入操作仅限具备商城导入权限的成员。</p>';
    const batchRows = (sync.recentBatches || []).map(b =>
      cell(esc(b.id.slice(0, 12))) +
      cell(tag(syncStatuses[b.status] || b.status, b.status === 'SUCCEEDED' ? 'green' : b.status === 'FAILED' ? 'amber' : '')) +
      cell(esc(b.trigger || '—')) +
      cell(String(b.pages ?? 0)) +
      cell(String(b.itemCount ?? 0)) +
      cell((b.appliedCount ?? 0) + ' / ' + (b.skippedCount ?? 0)) +
      cell(esc(String(b.startedAt || '').replace('T', ' ').slice(0, 16))) +
      cell(b.status === 'FAILED'
        ? (writable ? action('crm-store-retry', b.id, '重试', 'row-link') : esc(b.error || '同步未完成'))
        : esc(b.error || '正常')));
    return readOnlyNotice() + statusCards + importPanel +
      compactTable('最近同步批次', ['批次编号', '状态', '触发方式', '页数', '条目数', '应用 / 跳过', '开始时间', '状态 / 操作'], batchRows);
  }

  const views = {
    staff: staffPage, customers: customersPage, serviceItems: serviceItemsPage,
    mallOrders: mallOrdersPage, revenue: revenuePage, store: storePage
  };

  const primary = {
    staff: () => canOnboard() ? ['crm-onboard', '办理入职建号'] : null,
    revenue: () => canWriteRevenue() ? ['crm-new-revenue', '登记营收'] : null
  };

  function form(title, fields, path, method, message, onSuccess, transform = (_, data) => data) {
    let revenueSubmission;
    openDialog(title, '<form id="crm-form"><div class="form-grid">' + fields + '</div>' + formActions('保存') + '</form>',
      'CRM', {
        submit: async formElement => {
          const data = new FormData(formElement);
          return mutate(async () => {
            const body = await transform(formElement, Object.fromEntries(data), data);
            if (method !== 'POST' || path !== '/crm/revenue') return api(path, { method, body });
            const payload = JSON.stringify(body);
            if (revenueSubmission?.payload !== payload) {
              const bytes = crypto.getRandomValues(new Uint8Array(16));
              const key = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');
              revenueSubmission = { payload, key };
            }
            return api(path, { method, body, headers: { 'X-Pandora-Write-Key': revenueSubmission.key } });
          }, message, onSuccess);
        }
      });
  }

  function periodStatus(m, inactiveLabel) {
    if (!m.active) return inactiveLabel;
    if (m.indefinite) return today() < m.startsOn ? '尚未生效' : '长期有效';
    const day = today();
    if (day < m.startsOn) return '尚未生效';
    if (m.endsOn && day > m.endsOn) return '已到期';
    return '有效';
  }

  // ======================== 营收表单（支持 4 类收入来源） ========================

  function revenueActions(r, writable) {
    if (!writable) return '只读';
    if (r.imported) return ['REVIEW', 'PARTIAL'].includes(r.status)
      ? links('crm-refund', r.id, '核对退款') : '商城导入';
    if (r.status === 'RECEIVED') return links('crm-refund', r.id, '按原单退款');
    return r.status === 'PENDING' ? '<div class="row-actions">' + links('crm-edit-revenue', r.id, '编辑') +
      links('crm-delete-revenue', r.id, '删除', 'row-link danger') + '</div>' : '已记账';
  }

  function refundForm(id) {
    const r = state.data.revenue.entries.find(row => row.id === id);
    const mall = r.imported;
    form(mall ? '核对商城累计退款' : '按原单退款',
      detailGrid([['原收款', r.id], ['流水 / 单号', r.referenceNo || r.orderNo || '—'], ['实收', money(r.amount)]]) +
      (mall ? '<p class="form-hint full">填写平台累计已退金额，重复核对将替换上次确认金额。</p>' :
        input('entryDate', '退款日期', today(), 'type="date" required min="' + esc(r.entryDate) + '"') +
        input('referenceNo', '退款流水单号', '', 'maxlength="100"')) +
      input('amount', mall ? '累计已退金额' : '本次退款金额', r.confirmedRefund ?? '', 'type="number" required min="0.01" step="0.01" max="' + esc(r.amount) + '"') +
      input('reason', '退款原因或核对依据（勿填个人信息）', '', 'required maxlength="200"'),
      mall ? recordPath('/crm/revenue', id) + '/confirm-refund' : '/crm/revenue', 'POST',
      mall ? '已核对商城退款' : '已登记退款', null,
      (_, data) => mall ? data : { originalRevenueId: id, status: 'REFUNDED', refundReason: data.reason,
        amount: data.amount, referenceNo: data.referenceNo, entryDate: data.entryDate });
  }

  async function revenueForm(id = '') {
    const record = state.data.revenue.entries.find(r => r.id === id);
    const choices = await api('/crm/revenue/business').catch(() => []);
    const src = record?.sourceType || 'SERVICE_ITEM';
    form(record ? '编辑营收' : '登记营收',
      (record ? '<input type="hidden" name="sourceType" value="' + esc(src) + '">' :
        select('sourceType', '收入来源', enumOptions(manualRevenueSources, src), 'required')) +
      '<label data-rev-field="SERVICE_ITEM">关联服务事项<select name="businessId">' +
        option('', '请选择服务事项', record?.businessId || '') +
        choices.map(b => option(b.id, (b.businessNumber || ('SX-' + b.id.slice(0, 8))) + ' · ' + (allKinds[b.kind] || b.kind) + ' · ' + b.businessDate + (b.title ? ' · ' + b.title : ''), record?.businessId || '')).join('') +
      '</select></label>' +
      input('customerId', '关联客户编号（会员费选填）', record?.customerId || '', 'data-rev-field="MEMBERSHIP_FEE" maxlength="36" placeholder="脱敏客户编号 UUID"') +
      input('description', '非敏收入摘要', record?.description || '', 'data-rev-field="OTHER" maxlength="200" placeholder="例如：会员年费或活动冠名收入，勿填手机号"') +
      input('entryDate', '记账日期', record?.entryDate || today(), 'type="date" required') +
      input('amount', '金额（元）', record?.amount, 'type="number" step="0.01" min="0.01" max="999999999999.99" required') +
      select('status', '收款状态', enumOptions({ PENDING: '待收款', RECEIVED: '已收款' }, record?.status)) +
      input('referenceNo', '流水单号（选填）', record?.referenceNo || '', 'maxlength="100" pattern="[A-Za-z0-9._/\\-]+" title="仅限字母、数字及 - _ / ." placeholder="如银行或支付平台单号"') +
      '<p class="form-hint full">按收入来源与非敏流水单号核对账目；单号与摘要中严禁填写客户姓名或手机号。</p>',
      record ? recordPath('/crm/revenue', id) : '/crm/revenue', record ? 'PUT' : 'POST', '营收记录已保存', null,
      (_, data) => ({
        ...data,
        sourceType: data.sourceType || src,
        businessId: data.sourceType === 'SERVICE_ITEM' || src === 'SERVICE_ITEM' ? (data.businessId || null) : null,
        customerId: data.customerId || null,
        description: data.description || null
      }));
    updateRevenueFormVisibility();
  }

  function updateRevenueFormVisibility() {
    const f = document.getElementById('crm-form');
    if (!f || !f.elements.sourceType) return;
    const src = f.elements.sourceType.value;
    const bizLabel = f.querySelector('[data-rev-field="SERVICE_ITEM"]');
    const custLabel = f.querySelector('[data-rev-field="MEMBERSHIP_FEE"]')?.closest('label');
    const descLabel = f.querySelector('[data-rev-field="OTHER"]')?.closest('label');
    if (bizLabel) { bizLabel.hidden = src !== 'SERVICE_ITEM'; f.elements.businessId.disabled = src !== 'SERVICE_ITEM'; f.elements.businessId.required = src === 'SERVICE_ITEM'; }
    if (custLabel) { custLabel.hidden = src !== 'MEMBERSHIP_FEE'; }
    if (descLabel) { descLabel.hidden = src === 'SERVICE_ITEM'; f.elements.description.required = src === 'OTHER'; }
  }

  function deleteRevenue(id) {
    confirmAction('删除这条营收记录？', '仅允许删除手工待收款，删除操作将记入系统审计日志。',
      () => mutate(() => api(recordPath('/crm/revenue', id), { method: 'DELETE' }), '营收记录已删除'), true);
  }

  // ======================== 员工详情 / 合同 / 原子入职建号 ========================

  async function staffDetail(id, range = null) {
    const params = new URLSearchParams();
    if (range?.from) params.set('from', range.from);
    if (range?.to) params.set('to', range.to);
    const query = params.toString() ? '?' + params : '';
    const { staff, contracts, participation, summary, permissions, customerGrantCount } = await api(staffPath(id) + query);
    const writable = canWriteHr();
    const yearNow = today().slice(0, 4);
    const sum = summary || {
      total: participation.length,
      responsibleCount: participation.filter(p => p.responsible).length,
      participantCount: participation.filter(p => !p.responsible).length,
      completedCount: participation.filter(p => p.status === 'COMPLETED').length, byKind: {}
    };
    const byKindText = Object.entries(sum.byKind || {}).map(([k, v]) => (serviceKinds[k] || k) + ' ' + v).join(' · ') || '暂无分布';
    const summaryBlock = '<div class="highlight-summary">' +
      '<div><span>参与总计</span><strong>' + sum.total + '</strong><small>经办 ' + sum.responsibleCount + ' · 协同 ' + sum.participantCount + '</small></div>' +
      '<div><span>已完成场次</span><strong>' + sum.completedCount + '</strong><small>非奖金化事项回顾参考</small></div>' +
      '<div><span>事项分类分布</span><strong style="font-size:15px">' + esc(byKindText) + '</strong><small>' + (range?.from || range?.to ? esc((range.from || '起') + ' 至 ' + (range.to || '今')) : '全部时间') + '</small></div></div>';
    const rangeForm = '<form id="crm-staff-range" class="toolbar">' +
      input('from', '开始日期', range?.from || '', 'type="date"') +
      input('to', '结束日期', range?.to || '', 'type="date"') +
      '<button type="submit" class="btn">筛选时段</button>' +
      action('crm-staff-year', id + '/' + yearNow, yearNow + ' 全年', 'btn') +
      action('crm-staff-all', id, '全部时段', 'btn text') + '</form>';
    const recordRows = participation.map(p =>
      cell(esc(p.businessNumber || p.businessId)) +
      cell(serviceKinds[p.kind] || p.kind) +
      cell(esc(p.businessDate)) +
      cell(statuses[p.status] || p.status) +
      cell(p.responsible ? '经办发起' : '协同参与'));
    const contractRows = contracts.map(c => {
      const attLinks = writable && (c.attachments || []).length
        ? '<div class="cell-sub">补充附件：' + (c.attachments || []).map(a => links('crm-download-attachment', a.id, esc(a.fileName))).join(' · ') + '</div>'
        : (c.attachments || []).length ? '<div class="cell-sub">补充附件 ' + c.attachments.length + ' 份</div>' : '';
      const actionsHtml = writable
        ? '<div class="row-actions">' + links('crm-edit-contract', id + '/' + c.id, '编辑') +
          links('crm-renew-contract', id + '/' + c.id, '续签') +
          links('crm-upload-contract', c.id, c.fileName ? '更换 PDF' : '上传 PDF') +
          links('crm-add-attachment', c.id, '补充附件') +
          (c.fileName ? links('crm-download-contract', c.id, '下载 PDF') : '') +
          (!c.active ? links('crm-delete-contract', id + '/' + c.id, '删除', 'row-link danger') : '') + '</div>'
        : '<span class="cell-sub">只读</span>';
      const periodText = esc(c.startsOn) + ' 至 ' + (c.indefinite ? '长期有效（无固定期限）' : esc(c.endsOn || '—'));
      return cell(tag(contractTypeLabels[c.contractType] || '劳动合同', '') + ' ' + esc(c.title) + (c.renewedFromId ? ' <span class="cell-sub">（续签）</span>' : '') + attLinks) +
        cell(periodText) + cell(periodStatus(c, c.renewedFromId && !c.fileName ? '续签草稿' : '已归档')) + cell(actionsHtml);
    });
    const permText = (permissions || []).length
      ? (permissions || []).map(g => (permLabels[g.permission] || g.permission) + '（' + (scopeLabels[g.dataScope] || g.dataScope) + '）').join('、')
      : '暂无动态功能权限';
    const infoRows = [
      ['部门', staff.department],
      ['组织身份', roles[staff.role] || staff.role || '员工'],
      ['岗位', staff.positionName || '未填写'],
      ['入职日期', staff.hiredOn || '未填写'],
      ...(staff.phone ? [['联系电话', staff.phone]] : []),
      ...(staff.gender ? [['性别', staff.gender]] : []),
      ...(staff.idNumber ? [['身份证号', staff.idNumber]] : []),
      ['账号状态', staff.enabled ? '在用' : '已停用'],
      ['当前权限', permText + (customerGrantCount > 0 ? '（已授权客户 ' + customerGrantCount + ' 位）' : '')]
    ];
    openDialog(staff.name, detailGrid(infoRows) +
      section('岗位职责', '<div class="prose">' + value(staff.duties) + '</div>', writable ? writeButton('crm-edit-staff', id, '编辑岗位职责') : '') +
      section('合同与协议档案', compactTable('合同记录', ['合同名称', '起止期限', '状态', '操作'], contractRows),
        writable ? submitButton('crm-new-contract', id, '登记合同') : '') +
      section('事项参与统计与记录', rangeForm + summaryBlock + compactTable('参与历史', ['事项编号', '事项分类', '日期', '交付状态', '参与方式'], recordRows)),
      'EMPLOYEE', { staffId: id, contracts, range });
  }

  function staffForm(id) {
    const staff = state.data.staff.find(s => s.id === id);
    form('编辑岗位职责', input('positionName', '岗位名称', staff?.positionName, 'required maxlength="100"') +
      input('hiredOn', '入职日期（选填）', staff?.hiredOn || '', 'type="date"') +
      notes('duties', '工作职责', staff?.duties), staffPath(id), 'PUT', '员工档案已保存', () => run(() => staffDetail(id)),
      (_, data) => ({ ...data, hiredOn: data.hiredOn || null }));
  }

  async function contractForm(staffId, id, renew = false) {
    const existing = id ? (await api(staffPath(staffId))).contracts.find(c => c.id === id) : null;
    const basePath = staffPath(staffId) + '/contracts';
    const targetPath = renew ? recordPath(basePath, id) + '/renew' : id ? recordPath(basePath, id) : basePath;
    const method = renew ? 'POST' : id ? 'PUT' : 'POST';
    const defaultStart = renew && existing?.endsOn ? new Date(Date.parse(existing.endsOn) + 86400000).toISOString().slice(0,10) : (existing?.startsOn || today());
    const isIndefinite = renew ? false : Boolean(existing?.indefinite);
    form(renew ? '续签合同' : existing ? '编辑合同' : '登记合同',
      select('contractType', '合同/协议类型', enumOptions(contractTypeLabels, existing?.contractType || 'LABOR'), 'required') +
      input('title', '合同名称', renew ? (existing?.title ? existing.title + '（续签）' : '') : existing?.title, 'required maxlength="150"') +
      input('startsOn', '开始日期', defaultStart, 'type="date" required') +
      input('endsOn', '结束日期', renew ? '' : (existing?.endsOn || ''), 'type="date" ' + (isIndefinite ? 'disabled' : 'required')) +
      checkbox('indefinite', '无固定期限 / 长期有效（不触发到期提醒）', isIndefinite) +
      checkbox('active', '有效合同（参与到期提醒）', renew ? true : (existing?.active ?? true)) +
      (renew ? '<p class="form-hint full">正式续签须上传已签 PDF，新合同生效前保留原合同。取消勾选有效合同可暂存草稿。</p><label class="full">续签文件<input type="file" name="file" accept="application/pdf"></label>' : ''),
      targetPath, method, renew ? '已保存续签资料' : '合同已保存',
      () => run(() => staffDetail(staffId)),
      (_, data) => {
        const {file, ...values} = data;
        const payload = {...values, indefinite: data.indefinite === 'on',
          endsOn: data.indefinite === 'on' ? null : (data.endsOn || null), active: data.active === 'on'};
        if (!renew) return payload;
        const fd = new FormData();
        fd.append('payload', new Blob([JSON.stringify(payload)], {type:'application/json'}));
        if (file?.size) fd.append('file',file);
        return fd;
      });
  }

  function toggleIndefiniteInput(formEl) {
    if (!formEl || !formEl.elements.indefinite || !formEl.elements.endsOn) return;
    const ind = formEl.elements.indefinite.checked;
    formEl.elements.endsOn.disabled = ind;
    formEl.elements.endsOn.required = !ind;
    if (ind) formEl.elements.endsOn.value = '';
  }

  function deleteContract(staffId, contractId) {
    confirmAction('删除这份归档合同？', '仅允许删除已停用归档且未被续签引用的合同记录，操作将记入系统审计日志。',
      () => mutate(() => api(recordPath(staffPath(staffId) + '/contracts', contractId), { method: 'DELETE' }), '合同已删除',
        () => run(() => staffDetail(staffId))), true);
  }

  function contractFile(id, staffId, supplementary = false) {
    form(supplementary ? '上传合同补充协议 PDF' : '上传合同 PDF',
      '<label class="full">PDF 文件（最多 8 MB）<input type="file" name="file" accept="application/pdf,.pdf" required></label>',
      recordPath('/crm/contracts', id) + (supplementary ? '/attachments' : '/file'),
      supplementary ? 'POST' : 'PUT',
      supplementary ? '合同补充附件已上传' : '合同附件已保存',
      () => run(() => staffDetail(staffId)), (_, __, data) => data);
  }

  async function onboardForm() {
    let meta = null;
    try { meta = await api('/crm/permissions/meta'); lastMetaCache = meta; } catch { meta = null; }
    const depts = [...new Set((state.data.staff || []).map(u => u.department).filter(d => d && d !== '待分配'))].sort();
    const roleOpts = memberRoles();
    const assignablePerms = meta
      ? (isMgmtWrite() ? meta.assignablePermissions : meta.assignablePermissions.filter(p => ['CUSTOMER_MANAGE', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW'].includes(p)))
      : ['CUSTOMER_MANAGE', 'SERVICE_ITEM_MANAGE', 'MALL_ORDER_VIEW'];
    const scopeChoices = isMgmtWrite() ? { ASSIGNED: '指定授权', DEPARTMENT: '本部门', ALL: '全公司' } : { ASSIGNED: '指定授权', DEPARTMENT: '本部门' };

    const permRowsHtml = assignablePerms.map(p =>
      '<div class="perm-row"><label class="check-label"><input type="checkbox" name="perm_' + p + '">' + esc(permLabels[p] || p) + '</label>' +
      '<select name="scope_' + p + '" aria-label="' + esc(permLabels[p] || p) + '数据范围">' + enumOptions(scopeChoices, 'ASSIGNED') + '</select></div>'
    ).join('');

    const tplBtns = (meta?.templates || []).filter(t => isMgmtWrite() || t.code === 'OPS_BASIC').map(t =>
      '<button type="button" class="btn small" data-tpl="' + esc(t.code) + '">' + esc(t.label) + '</button>'
    ).join('');

    openDialog('办理入职建号（含合同与 PDF）',
      '<form id="crm-onboard-form"><div class="form-grid"><label class="full">先导入已签合同 PDF（最多 8 MB）<input type="file" name="contractFile" accept="application/pdf,.pdf" required></label><p class="form-hint full" data-preview role="status">上传后自动填写合同中的员工资料。请核对识别结果，补充缺项。</p></div><fieldset disabled hidden class="contract-fields"><div class="form-grid">' +
      '<div class="onboarding-section">1. 基本身份信息（均必填）</div>' +
      input('name', '姓名', '', 'required maxlength="30" placeholder="请输入真实姓名"') +
      input('phone', '手机号', '', 'type="tel" required maxlength="24" placeholder="用于登录"') +
      select('gender', '性别', option('', '请选择性别', '') + option('男', '男', '') + option('女', '女', ''), 'required') +
      input('idNumber', '身份证号（18 位必填）', '', 'required maxlength="18" pattern="[0-9]{17}[0-9Xx]" placeholder="18 位有效身份证号"') +
      '<div class="onboarding-section">2. 组织与岗位信息</div>' +
      '<label>所属部门<input name="department" required maxlength="40" list="onboard-dept-list" placeholder="输入或选择部门"><datalist id="onboard-dept-list">' +
      depts.map(d => '<option value="' + esc(d) + '">').join('') + '</datalist></label>' +
      select('role', '组织身份', enumOptions(roleOpts, 'EMPLOYEE'), 'required') +
      input('positionName', '岗位名称', '', 'required maxlength="100" placeholder="如：客户运营专员"') +
      input('hiredOn', '入职日期', '', 'type="date" required') +
      select('directReviewerId', '直属审核人（选填）', option('', '自动判断', ''), '') +
      notes('duties', '工作职责（选填）', '', 1000) +
      '<div class="onboarding-section">3. 首份合同与已签 PDF（先签合同后建号）</div>' +
      select('contractType', '合同/协议类型', enumOptions(contractTypeLabels, 'LABOR'), 'required') +
      input('contractTitle', '合同名称', '', 'required maxlength="150" placeholder="如：劳动合同（2026 年度）"') +
      input('startsOn', '合同开始日期', '', 'type="date" required') +
      input('endsOn', '合同结束日期', '', 'type="date" required') +
      checkbox('indefinite', '无固定期限 / 长期有效', false) +
      '<div class="onboarding-section">4. 初始工作权限配置（可选，入职后可随时调整）</div>' +
      (tplBtns ? '<div class="full"><div class="perm-templates">' + tplBtns + '</div></div>' : '') +
      '<div class="full perm-matrix">' + permRowsHtml + '</div>' +
      '</div></fieldset>' + formActions('确认入职建号') + '</form>',
      'HR ONBOARDING', {
        submit: async formEl => {
          const fd = new FormData(formEl);
          const name = String(fd.get('name') || '').trim();
          if (!/^[\p{L}\p{M}]+(?:[ ·.'’-][\p{L}\p{M}]+)*$/u.test(name)) {
            return showFormError(new Error('姓名只能包含中文、英文字母、空格和姓名间隔点'));
          }
          const file = fd.get('contractFile');
          if (!file || !file.size) return showFormError(new Error('请上传已签合同 PDF 扫描件'));
          const initialPermissions = assignablePerms
            .filter(p => fd.get('perm_' + p) === 'on')
            .map(p => ({ permission: p, dataScope: fd.get('scope_' + p) || 'ASSIGNED' }));
          const payload = {
            name, phone: String(fd.get('phone') || '').trim(),
            gender: fd.get('gender'), idNumber: String(fd.get('idNumber') || '').trim(),
            department: String(fd.get('department') || '').trim(), role: fd.get('role'),
            positionName: String(fd.get('positionName') || '').trim(), hiredOn: fd.get('hiredOn'),
            duties: String(fd.get('duties') || '').trim(), directReviewerId: fd.get('directReviewerId') || null,
            contractType: fd.get('contractType'), contractTitle: String(fd.get('contractTitle') || '').trim(),
            startsOn: fd.get('startsOn'), endsOn: fd.get('indefinite') === 'on' ? null : (fd.get('endsOn') || null),
            indefinite: fd.get('indefinite') === 'on',
            initialPermissions
          };
          const reqBody = new FormData();
          reqBody.append('payload', JSON.stringify(payload));
          reqBody.append('contractFile', file);
          return mutate(() => api('/hr/onboarding', { method: 'POST', body: reqBody }), '入职建号并登记合同成功', created => {
            openDialog('入职建号成功',
              detailGrid([['姓名', created.name], ['手机号', created.phone], ['部门', created.department], ['组织身份', roles[created.role] || created.role]]) +
              '<p class="form-hint">初始密码仅展示本次，请妥善交付给本人。关闭后不可再查看，遗失可由管理员重置。</p>' +
              '<label>初始强密码<input id="temporary-password" readonly value="' + esc(created.temporaryPassword) + '" autocomplete="off"></label>' +
              '<div class="form-actions">' + action('close-dialog', '', '已保存密码', 'btn primary') + '</div>',
              'ACCOUNT CREATED');
          });
        }
      });

    const formEl = document.getElementById('crm-onboard-form');
    if (formEl) {
      const file = formEl.elements.contractFile;
      const details = formEl.querySelector('fieldset');
      const hint = formEl.querySelector('[data-preview]');
      const submit = formEl.querySelector('[type=submit]');
      submit.disabled = true;
      let request = 0;
      file.addEventListener('change', async () => {
        const seq = ++request;
        const pdf = file.files[0];
        submit.disabled = details.hidden = details.disabled = true;
        if (!pdf || pdf.size > 8388608 || !/\.pdf$/i.test(pdf.name)) {
          hint.textContent = '请选择不超过 8 MB 的 PDF';
          return;
        }
        hint.textContent = '正在本地识别合同，请稍候…';
        const body = new FormData();
        body.append('contractFile', pdf);
        try {
          const data = await api('/hr/onboarding/preview', { method: 'POST', body });
          if (seq !== request || !formEl.isConnected) return;
          for (const field of details.elements) {
            if (field.type === 'checkbox') field.checked = false;
            else if (field.tagName === 'SELECT') field.selectedIndex = 0;
            else if (field.name) field.value = '';
          }
          formEl.elements.role.value = 'EMPLOYEE';
          for (const key of ['name','phone','gender','idNumber','department','positionName','duties','hiredOn','startsOn','endsOn','contractType','contractTitle']) {
            if (data[key]) formEl.elements[key].value = data[key];
          }
          formEl.elements.indefinite.checked = data.indefinite === 'true';
          toggleIndefiniteInput(formEl);
          updateOnboardReviewers(formEl);
          submit.disabled = details.hidden = details.disabled = false;
          hint.textContent = Object.keys(data).length
            ? '已自动填写 ' + Object.keys(data).length + ' 项。请核对身份、日期及岗位，再选择组织身份与权限。'
            : '未识别出明确字段，请换用清晰的合同，或对照原件补充资料。';
        } catch (err) {
          if (seq === request) hint.textContent = err.message + '，请重新选择文件。';
        }
      });
      updateOnboardReviewers(formEl);
      formEl.querySelectorAll('[data-tpl]').forEach(btn => {
        btn.addEventListener('click', () => {
          const tpl = (meta?.templates || []).find(t => t.code === btn.dataset.tpl);
          if (!tpl) return;
          assignablePerms.forEach(p => {
            const box = formEl.elements['perm_' + p];
            const sel = formEl.elements['scope_' + p];
            const hit = tpl.grants.find(g => g.permission === p);
            if (box) box.checked = Boolean(hit);
            if (sel && hit && [...sel.options].some(o => o.value === hit.dataScope)) sel.value = hit.dataScope;
          });
        });
      });
    }
  }

  function updateOnboardReviewers(formEl, excludeId = '') {
    const field = formEl?.elements?.directReviewerId;
    if (!field) return;
    const role = formEl.elements.role.value, dept = formEl.elements.department.value.trim();
    const candidates = (state.data.staff || []).filter(u => {
      if (u.id === excludeId || !u.enabled || !u.department || u.department === '待分配') return false;
      if (role === 'DEPT_MANAGER') return ['ADMIN', 'FOUNDER'].includes(u.role);
      return u.department === dept && (u.role === 'DEPT_MANAGER' || (role === 'EMPLOYEE' && u.role === 'TEAM_LEAD'));
    });
    const current = field.value;
    field.replaceChildren(new Option('自动判断', ''));
    candidates.forEach(u => field.add(new Option(u.name + ' · ' + (roles[u.role] || u.role), u.id)));
    if (current && [...field.options].some(o => o.value === current)) field.value = current;
  }

  function memberEditForm(id) {
    const u = (state.data.staff || []).find(x => x.id === id);
    if (!u) return;
    const depts = [...new Set((state.data.staff || []).map(x => x.department))].sort();
    const roleOpts = memberRoles();
    openDialog('编辑成员信息',
      '<form id="crm-member-form"><div class="form-grid">' +
      input('name', '姓名', u.name, 'required maxlength="30"') +
      input('phone', '手机号', u.phone || '', 'type="tel" required maxlength="24"') +
      select('gender', '性别', option('', u.gender === '其他' ? '保留原值' : '未填写', '') + option('男', '男', u.gender) + option('女', '女', u.gender)) +
      input('idNumber', '身份证号', u.idNumber || '', 'maxlength="18" pattern="[0-9]{17}[0-9Xx]"') +
      '<label>部门<input name="department" required maxlength="40" value="' + esc(u.department) + '" list="edit-dept-list"' + (isMgmtWrite() ? '' : ' readonly') + '><datalist id="edit-dept-list">' +
      depts.map(d => '<option value="' + esc(d) + '">').join('') + '</datalist></label>' +
      select('role', '组织身份', enumOptions(roleOpts, u.role === 'OPERATIONS_PARTNER' || u.role === 'RESOURCE_PARTNER' ? 'PARTNER' : u.role)) +
      select('directReviewerId', '直属审核人', option('', '自动判断', '')) +
      (u.enabled || !isMgmtWrite() ? '' : checkbox('enabled', '重新启用此账号', false)) +
      '<p class="form-hint full">调整部门或降级时，系统会自动清空失效的直属审核人，并级联回收其作为原部门主管转授的下属权限。</p>' +
      '</div>' + formActions('保存修改') + '</form>',
      'MEMBER EDIT', {
        submit: async formEl => {
          const data = Object.fromEntries(new FormData(formEl));
          const body = {
            name: data.name.trim(), phone: data.phone.trim(),
            gender: data.gender || (u.gender === '其他' ? '其他' : ''),
            idNumber: data.idNumber.trim(), department: data.department.trim(),
            role: data.role, enabled: isMgmtWrite() ? (u.enabled || data.enabled === 'on') : u.enabled, directReviewerId: data.directReviewerId
          };
          return mutate(() => api(recordPath('/hr/users', id), { method: 'PUT', body }), '成员信息已更新');
        }
      });
    const formEl = document.getElementById('crm-member-form');
    if (formEl) {
      updateOnboardReviewers(formEl, id);
      if (u.directReviewerId) formEl.elements.directReviewerId.value = u.directReviewerId;
    }
  }

  async function offboardForm(id, temporary = false) {
    const u = (state.data.staff || []).find(x => x.id === id);
    if (!u) return;
    const canTransfer = isMgmtWrite() && !temporary;
    const url = recordPath('/hr/users', id) + '/offboard';
    if (temporary) {
      return confirmAction('临时停用 ' + u.name + '？', '立即退出登录并收回授权。合同、任务和事项保留，恢复账号后需重新授权。',
        () => mutate(() => api(url,{method:'POST',body:{temporary:true}}),'账号已临时停用'),true);
    }
    const list = await api(url);
    const successors = (state.data.staff || []).filter(x => x.id !== id && x.enabled &&
      !['ADMIN', 'FOUNDER', 'SHAREHOLDER'].includes(x.role) &&
      (isMgmtWrite() || (x.department === u.department && ['EMPLOYEE', 'TEAM_LEAD'].includes(x.role))));
    openDialog('办理离职',
      '<form id="crm-offboard-form">' +
      detailGrid([['离职成员', u.name], ['未完成任务', list.tasks + ' 项'], ['待办事项', list.items + ' 项'], ['待审申请', list.pending + ' 项'], ['未归档合同', list.contracts + ' 份'], ['所属部门', u.department], ['当前权限数', (u.permissions || []).length + ' 项'], ['授权客户数', u.customerGrantCount + ' 位']]) +
      '<div class="form-grid">' +
      input('departedOn','离职日期',today(),'type="date" required max="' + today() + '"') +
      '<p class="form-hint full">立即生效。选择接任人将一并交接未完成任务、进行中和待开展事项、可移交权限及客户。待审申请请联系发起人撤回重提。未选接任人时请先人工确认工作安排。</p>' +
      (canTransfer ? select('successorUserId', '工作接任人（可选）', option('', '不移交，仅自动收回权限', '') +
        successors.map(s => option(s.id, s.name + ' · ' + s.department, '')).join(''))
        : '<p class="form-hint full">本次仅停用并收回权限。如需交接，请先联系有授权资格的负责人。</p>') +
      checkbox('archiveActiveContracts', '同步归档该成员当前生效中的合同', true) +
      '<p class="form-hint full">停用后该成员账号及 App 授权立即失效；若其为部门主管，其转授给下属的权限也会级联失效，客户保留在原部门池。</p>' +
      '</div>' + formActions('确认办理离职') + '</form>',
      'OFFBOARD', {
        submit: async formEl => {
          const fd = new FormData(formEl);
          return mutate(() => api(recordPath('/hr/users', id) + '/offboard', {
            method: 'POST',
            body: { departedOn: fd.get('departedOn'), successorUserId: fd.get('successorUserId') || null, archiveActiveContracts: fd.get('archiveActiveContracts') === 'on' }
          }), '离职办理完成');
        }
      });
  }

  // ======================== 动态权限配置 & 客户授权 & 一键移交 ========================

  async function permissionsForm(userId) {
    const [meta, detail] = await Promise.all([
      api('/crm/permissions/meta'), api(recordPath('/crm/permissions', userId))
    ]);
    lastMetaCache = meta;
    const currentMap = new Map((detail.grants || []).map(g => [g.permission, g]));
    const selectedCusts = new Set(detail.customerIds || []);
    const readOnlyCusts = new Set(detail.readOnlyCustomerIds || []);
    const changes = new Map();
    const scopeOpts = Object.fromEntries((meta.assignableScopes || ['ASSIGNED']).map(s => [s, scopeLabels[s] || s]));
    const tplBtns = (meta.templates || []).map(t =>
      '<button type="button" class="btn small" data-tpl="' + esc(t.code) + '">' + esc(t.label) + '</button>'
    ).join('');

    const globalDefaultPerms = new Set(['FINANCE_VIEW', 'FINANCE_MANAGE', 'HR_ONBOARDING', 'MALL_IMPORT', 'LOTTERY_METRICS_VIEW']);
    const rowsHtml = (meta.assignablePermissions || []).map(p => {
      const cur = currentMap.get(p);
      const checked = Boolean(cur);
      const defaultScope = globalDefaultPerms.has(p) && (meta.assignableScopes || []).includes('ALL') ? 'ALL' : 'ASSIGNED';
      const scopeVal = cur?.dataScope || defaultScope;
      if (cur && meta.departmentManager && (cur.grantSource !== 'DEPT_DELEGATED' || cur.grantedBy !== state.user.id)) {
        return '<p>' + esc(permLabels[p] || p) + ' · ' + esc(scopeLabels[scopeVal]) + '（上级授权，只读）</p>';
      }
      return '<div class="perm-row"><label class="check-label"><input type="checkbox" name="perm_' + p + '" ' + (checked ? 'checked' : '') + '>' +
        esc(permLabels[p] || p) + (cur?.grantSource === 'DEPT_DELEGATED' ? ' <small class="muted">(主管转授)</small>' : '') + '</label>' +
        '<select name="scope_' + p + '">' + enumOptions(scopeOpts, scopeVal) + '</select></div>';
    }).join('');

    const custSection = hasPerm('CUSTOMER_MANAGE') || isMgmtWrite()
      ? '<section class="full"><h3>指定授权客户</h3><p class="form-hint">仅保存勾选变化，跨页保留。</p>' +
        '<input data-cust-search placeholder="客户编号或部门" aria-label="查找授权客户">' +
        '<button type="button" data-cust-find class="btn">查询</button><div data-cust-list class="crm-checklist"></div>' +
        '<button type="button" class="btn" data-prev disabled>上一页</button> <span data-cust-page></span> ' +
        '<button type="button" class="btn" data-next disabled>下一页</button></section>' : '';

    openDialog('配置权限 · ' + detail.name,
      '<form id="crm-perms-form">' +
      detailGrid([['成员', detail.name], ['部门', detail.department], ['身份', roles[detail.role] || detail.role]]) +
      '<div class="form-grid">' +
      (tplBtns ? '<div class="full"><span class="muted">快速套用模板：</span><div class="perm-templates">' + tplBtns + '</div></div>' : '') +
      '<div class="full perm-matrix">' + rowsHtml + '</div>' +
      custSection +
      '<p class="form-hint full">部门主管仅可在自身持有的本部门权限子集内授权；若后续上级收回主管权限，转授权限将自动级联失效。</p>' +
      '</div>' + formActions('保存权限') + '</form>',
      'PERMISSIONS', {
        submit: async formEl => {
          const fd = new FormData(formEl);
          const grants = (meta.assignablePermissions || [])
            .filter(p => fd.get('perm_' + p) === 'on')
            .map(p => ({ permission: p, dataScope: fd.get('scope_' + p) || 'ASSIGNED' }));
          const delta = { grants };
          if (changes.size) {
            delta.addCustomerIds = [...changes.keys()].filter(id => changes.get(id));
            delta.removeCustomerIds = [...changes.keys()].filter(id => !changes.get(id));
          }
          return mutate(() => api(recordPath('/crm/permissions', userId), {
            method: 'PUT', body: delta
          }), '权限配置已更新');
        }
      });

    const formEl = document.getElementById('crm-perms-form');
    if (formEl && custSection) {
      const list = formEl.querySelector('[data-cust-list]');
      const prev = formEl.querySelector('[data-prev]'), next = formEl.querySelector('[data-next]');
      const pageText = formEl.querySelector('[data-cust-page]');
      const search = formEl.querySelector('[data-cust-search]');
      let page = 1, keyword = '', sequence = 0;
      const loadCustomers = async n => {
        const request = ++sequence;
        list.textContent = '加载中…';
        prev.disabled = next.disabled = true;
        pageText.textContent = '';
        try {
          const res = await api('/crm/summary/customers?' + new URLSearchParams({ page: n, size: 30, keyword }));
          if (request !== sequence) return;
          page = n;
          prev.disabled = page <= 1;
          next.disabled = page >= (res.totalPages || 1);
          pageText.textContent = page + ' / ' + (res.totalPages || 1);
          list.innerHTML = res.items.map(c => checkbox('cust_' + esc(c.id), esc(c.id.slice(0, 12)) + ' · ' +
            esc(customerTypes[c.type] || c.type) + ' · ' + esc(c.department || '公共池'),
            changes.get(c.id) ?? selectedCusts.has(c.id), readOnlyCusts.has(c.id) ? 'disabled title="上级授权，只读"' : '')).join('') || '未找到客户';
        } catch {
          if (request === sequence) list.textContent = '客户加载失败，原有授权保留。点击查询重试。';
        }
      };
      list.addEventListener('change', ({ target }) => {
        const id = target.name.slice(5);
        if (selectedCusts.has(id) === target.checked) changes.delete(id);
        else changes.set(id, target.checked);
      });
      const find = () => { keyword = search.value.trim(); loadCustomers(1); };
      formEl.querySelector('[data-cust-find]').onclick = find;
      search.onkeydown = e => { if (e.key === 'Enter') { e.preventDefault(); find(); } };
      prev.onclick = () => loadCustomers(page - 1);
      next.onclick = () => loadCustomers(page + 1);
      loadCustomers(1);
    }
    if (formEl) {
      formEl.querySelectorAll('[data-tpl]').forEach(btn => {
        btn.addEventListener('click', () => {
          const tpl = (meta.templates || []).find(t => t.code === btn.dataset.tpl);
          if (!tpl) return;
          (meta.assignablePermissions || []).forEach(p => {
            const box = formEl.elements['perm_' + p];
            const sel = formEl.elements['scope_' + p];
            const hit = tpl.grants.find(g => g.permission === p);
            if (box) box.checked = Boolean(hit);
            if (sel && hit && [...sel.options].some(o => o.value === hit.dataScope)) sel.value = hit.dataScope;
          });
        });
      });
    }
  }

  async function customerGrantsForm(customerId) {
    const [meta, current] = await Promise.all([
      api('/crm/permissions/meta'),
      api('/crm/permissions/customers/' + encodeURIComponent(customerId) + '/grants')
    ]);
    const currentIds = new Set(current.map(u => u.id));
    const candidates = meta.manageableUsers || [];
    openDialog('分配客户动态授权',
      '<form id="crm-perms-form">' +
      '<p class="section-note">客户编号：<strong>' + esc(customerId) + '</strong>。勾选当前负责跟进此客户的成员，随时可增删移交。</p>' +
      '<div class="form-grid"><div class="full crm-checklist" style="padding:10px">' +
      (candidates.length ? candidates.map(u => checkbox('uid_' + u.id, esc(u.name) + ' · ' + esc(u.department), currentIds.has(u.id))).join('')
        : '<p class="muted">暂无可分配成员</p>') +
      '</div></div>' + formActions('保存授权') + '</form>',
      'CUSTOMER GRANTS', {
        submit: async formEl => {
          const fd = new FormData(formEl);
          const userIds = candidates.filter(u => fd.get('uid_' + u.id) === 'on').map(u => u.id);
          return mutate(() => api('/crm/permissions/customers/' + encodeURIComponent(customerId) + '/grants', {
            method: 'PUT', body: { userIds }
          }), '客户授权已更新');
        }
      });
  }

  function saveBlob(blob, name) {
    const url = URL.createObjectURL(blob), a = document.createElement('a');
    a.href = url; a.download = name; a.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  async function exportStaffParticipation(overrideRange = null) {
    const formEl = document.getElementById('crm-staff-export-range');
    const { from, to } = overrideRange ?? {
      from: formEl?.elements.from.value ?? '',
      to: formEl?.elements.to.value ?? ''
    };
    if (from && to && from > to) throw new Error('开始日期不能晚于结束日期');
    state.staffExportRange = { from, to };
    if (formEl?.elements?.from) formEl.elements.from.value = from;
    if (formEl?.elements?.to) formEl.elements.to.value = to;
    const params = new URLSearchParams();
    if (from) params.set('from', from);
    if (to) params.set('to', to);
    const qs = params.toString() ? '?' + params : '';
    const blob = await api('/crm/staff/participation/export' + qs, { download: true });
    const suffix = (from || to) ? ((from || '起') + '_' + (to || '今')) : today();
    saveBlob(blob, '员工事项参与统计-' + suffix + '.xlsx');
    toast('已导出员工事项参与统计 Excel');
  }

  async function submitForm(formEl, context) {
    if (formEl.id === 'crm-staff-export-range') {
      return run(() => exportStaffParticipation());
    }
    if (formEl.id === 'crm-staff-range' && context?.staffId) {
      const data = Object.fromEntries(new FormData(formEl));
      if (data.from && data.to && data.from > data.to) return toast('开始日期不能晚于结束日期', true);
      return run(() => staffDetail(context.staffId, { from: data.from || '', to: data.to || '' }));
    }
    if (formEl.id === 'crm-store-upload') {
      const fd = new FormData(formEl);
      const file = fd.get('file');
      const lower = (file?.name || '').toLowerCase();
      if (!file || !file.size || (!lower.endsWith('.xlsx') && !lower.endsWith('.csv')) || file.size > MAX_IMPORT_BYTES) {
        return toast('请选择不超过 20 MiB 的 .xlsx 或 .csv 文件', true);
      }
      const btn = formEl.querySelector('[type="submit"]');
      if (btn) btn.disabled = true;
      try {
        const result = await api('/crm/store/import-excel', { method: 'POST', body: fd });
        lastImportSummary = '导入完成：新增会员 ' + result.membersCreated + ' 条，更新 ' + result.membersUpdated + ' 条；新增订单 ' + result.ordersCreated + ' 条，更新 ' + result.ordersUpdated + ' 条。';
        const out = document.getElementById('crm-store-import-result');
        if (out) { out.textContent = lastImportSummary; out.hidden = false; }
        formEl.reset();
        toast('商城表格脱敏导入成功');
      } catch (error) {
        const out = document.getElementById('crm-store-import-result');
        if (out) { out.textContent = '导入未完成：' + error.message; out.hidden = false; }
        toast(error.message, true);
      } finally {
        if (btn) btn.disabled = false;
      }
    }
  }

  function onFieldChange(target) {
    if (target.name === 'sourceType') updateRevenueFormVisibility();
    if (target.name === 'indefinite') toggleIndefiniteInput(target.form);
    if ((target.name === 'role' || target.name === 'department') && (target.form?.id === 'crm-onboard-form' || target.form?.id === 'crm-member-form')) {
      updateOnboardReviewers(target.form);
    }
  }

  const handlers = {
    'crm-onboard': () => onboardForm(),
    'crm-edit-member': id => memberEditForm(id),
    'crm-suspend': id => offboardForm(id,true),
    'crm-offboard': id => offboardForm(id),
    'crm-perms': id => permissionsForm(id),
    'crm-customer-grants': id => customerGrantsForm(id),
    'crm-new-revenue': () => revenueForm(),
    'crm-edit-revenue': revenueForm,
    'crm-refund': refundForm,
    'crm-delete-revenue': deleteRevenue,
    'crm-export-revenue': async () => {
      const formEl = document.getElementById('crm-revenue-range');
      if (!formEl.reportValidity()) return;
      const { from, to } = Object.fromEntries(new FormData(formEl));
      if (from > to) throw new Error('开始日期不能晚于结束日期');
      const blob = await api('/crm/revenue/export?' + new URLSearchParams({ from, to }), { download: true });
      saveBlob(blob, '营收台账-' + from + '_' + to + '.xlsx');
      toast('已导出营收台账 Excel');
    },
    'crm-export-staff': () => exportStaffParticipation(),
    'crm-staff-export-year': yr => exportStaffParticipation({ from: yr + '-01-01', to: yr + '-12-31' }),
    'crm-staff': id => staffDetail(id),
    'crm-staff-year': key => { const [id, yr] = key.split('/'); return staffDetail(id, { from: yr + '-01-01', to: yr + '-12-31' }); },
    'crm-staff-all': id => staffDetail(id, null),
    'crm-edit-staff': staffForm,
    'crm-new-contract': id => contractForm(id),
    'crm-edit-contract': key => { const [s, c] = key.split('/'); return contractForm(s, c, false); },
    'crm-renew-contract': key => { const [s, c] = key.split('/'); return contractForm(s, c, true); },
    'crm-delete-contract': key => { const [s, c] = key.split('/'); return deleteContract(s, c); },
    'crm-upload-contract': (id, context) => contractFile(id, context.staffId, false),
    'crm-add-attachment': (id, context) => contractFile(id, context.staffId, true),
    'crm-download-contract': async (id, context) => saveBlob(await api(recordPath('/crm/contracts', id) + '/file', { download: true }),
      context.contracts.find(c => c.id === id)?.fileName || '合同.pdf'),
    'crm-download-attachment': async (id, context) => {
      const att = (context.contracts || []).flatMap(c => c.attachments || []).find(a => a.id === id);
      saveBlob(await api(recordPath('/crm/contracts/attachments', id), { download: true }), att?.fileName || '补充协议.pdf');
    },
    'crm-store-order-detail': storeOrderMaskedDetail,
    'crm-store-template': async () => {
      saveBlob(await api('/crm/store/template', { download: true }), '线上商城订单导入模板.xlsx');
      toast('已下载 20 列导入模板');
    },
    'crm-store-sync': () => mutate(() => api('/crm/store/sync', { method: 'POST' }), '已触发线上商城同步'),
    'crm-store-retry': id => mutate(() => api(recordPath('/crm/store/sync', id) + '/retry', { method: 'POST' }), '已触发失败批次重试')
  };

  async function run(operation) {
    try { await operation(); }
    catch (error) { toast(error.message, true); }
  }

  return {
    pages, isPage, isServerPaged, canOpen, accessSummary, load,
    render: page => views[page](), primary: page => primary[page]?.(),
    roleLabel: code => permLabels[code] || code,
    handle: (name, id, context) => run(() => handlers[name](id, context)),
    submit: submitForm, onFieldChange
  };
};
