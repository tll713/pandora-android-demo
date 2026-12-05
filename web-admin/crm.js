/* 二期客户与业务管理 */
window.createPandoraCrm = function createPandoraCrm(ui) {
  'use strict';
  const {state, esc, api, action, cell, table, paginated, toolbar, selectFilter, searchMatch,
    detailGrid, formActions, openDialog, confirmAction, mutate, tag, toast} = ui;
  const jobs = {OPERATIONS:'业务运营', FINANCE:'财务', HR:'行政人事'};
  const customerTypes = {PERSON:'个人', COMPANY:'企业'};
  const kinds = {MALL_ORDER:'线上商城', TICKETING:'线下赛演票务', PRIVATE_BANQUET:'高端私宴',
    BUSINESS_VISIT:'企业参访', SALON:'线下沙龙', MEMBER_SERVICE:'会员服务'};
  const statuses = {PLANNED:'待开展', IN_PROGRESS:'进行中', COMPLETED:'已完成', CANCELLED:'已取消'};
  const contractStatuses = {VALID:'有效',EXPIRING:'30 天内到期',EXPIRED:'已到期',MISSING:'未登记'};
  const paymentStatuses = {PENDING:'待收款', RECEIVED:'已收款', REFUNDED:'已退款'};
  const syncStatuses = {SUCCEEDED:'成功', FAILED:'失败', RUNNING:'同步中'};
  const pages = {
    customers:['客户档案','CUSTOMERS','按编号核对客户类型，完整资料请在 App 查看'],
    business:['业务记录','BUSINESS','六大业务线开展概览与脱敏业务台账（含脱敏商城订单明细）'],
    revenue:['营收台账','REVENUE','按日期和业务类型查询收款、退款、待收款及净额'],
    staff:['员工档案','EMPLOYEES','维护岗位职责、劳动合同和年度业务参与统计'],
    store:['商城同步与导入','STORE SYNC & IMPORT','查看线上商城同步状态，或由管理员上传 20 列单表 .xlsx / .csv 脱敏直传导入']
  };
  const pageRoles = {customers:'OPERATIONS', business:'OPERATIONS', revenue:'FINANCE', staff:'HR'};
  const isMgmtWrite = () => (state.access?.managementWrite ?? state.access?.management) === true;
  const isMgmtRead = () => state.access?.managementRead === true || isMgmtWrite();
  const canWrite = role => isMgmtWrite() || (state.access?.jobs || []).includes(role);
  const canOpen = page => {
    if (page === 'store') return isMgmtRead();
    return isMgmtRead() || (state.access?.jobs || []).includes(pageRoles[page]);
  };
  const isPage = page => Object.hasOwn(pages,page);
  const recordPath = (base,id) => base + '/' + encodeURIComponent(id);
  const staffPath = id => recordPath('/crm/staff',id);
  const today = () => new Date().toLocaleDateString('sv-SE',{timeZone:'Asia/Shanghai'});
  const money = value => new Intl.NumberFormat('zh-CN',{style:'currency',currency:'CNY'}).format(value);
  const value = item => esc(item || '—');
  const option = (id,label,current) => '<option value="'+esc(id)+'"'+(id===current?' selected':'')+'>'+esc(label)+'</option>';
  const enumOptions = (items,current) => Object.entries(items).map(([id,label])=>option(id,label,current)).join('');
  const select = (name,label,options,attrs='') => '<label>'+label+'<select name="'+name+'" '+attrs+'>'+options+'</select></label>';
  const input = (name,label,current='',attrs='') => '<label>'+label+'<input name="'+name+'" value="'+esc(current)+'" '+attrs+'></label>';
  const notes = (name,label,current='',limit=1000) => '<label class="full">'+label+'<textarea name="'+name+'" maxlength="'+limit+'" rows="4">'+esc(current)+'</textarea></label>';
  const checkbox = (name,label,checked) => '<label class="check-label full"><input type="checkbox" name="'+name+'" '+(checked?'checked':'')+'>'+label+'</label>';
  const section = (title,body,actions='') => '<section class="detail-section"><div class="table-top"><h3>'+title+'</h3><div class="row-actions">'+actions+'</div></div>'+body+'</section>';
  const links = (name,id,label='查看',cls='row-link') => action(name,id,label,cls);
  const writeButton = (name,id,label) => action(name,id,label,'btn');
  const submitButton = (name,id,label) => action(name,id,label,'btn primary');
  const compactTable = (title,headers,rows) => table(title,headers,rows,rows.length,'');
  let lastImportSummary = null;

  function dates() {
    const end = today();
    return {from:state.crmRange?.from || end.slice(0,7)+'-01',to:state.crmRange?.to || end};
  }

  const MAX_IMPORT_BYTES = 20 * 1024 * 1024;
  const isServerPaged = page => page === 'customers' || page === 'business' || page === 'revenue';

  async function load(page) {
    if (page==='customers') {
      const f = state.filters.customers || {};
      const qs = new URLSearchParams({page: String(state.pages.customers || 1), size: '20'});
      if (f.q?.trim()) qs.set('keyword', f.q.trim());
      if (f.type) qs.set('type', f.type);
      const res = await api('/crm/summary/customers?' + qs);
      return Array.isArray(res) ? {customers:res, customersPage:null}
        : {customers:res.items || [], customersPage:res};
    }
    if (page==='business') {
      const f = state.filters.business || {};
      const qs = new URLSearchParams({page: String(state.pages.business || 1), size: '20'});
      if (f.q?.trim()) qs.set('keyword', f.q.trim());
      if (f.kind) qs.set('kind', f.kind);
      if (f.status) qs.set('status', f.status);
      const [res, overview] = await Promise.all([
        api('/crm/summary/business?' + qs),
        api('/crm/overview/business').catch(()=>[])
      ]);
      const items = Array.isArray(res) ? res : (res.items || []);
      const report = Array.isArray(res) ? null : res;
      return {business:items, businessPage:report, overview: Array.isArray(overview) ? overview : []};
    }
    if (page==='staff') {
      const [staff,expiring] = await Promise.all([api('/crm/staff'),api('/crm/contracts/expiring')]);
      return {staff, expiring};
    }
    if (page==='store') {
      return {storeSync: await api('/crm/store/sync')};
    }
    const range = new URLSearchParams(dates());
    const f = state.filters.revenue || {};
    range.set('page', String(state.pages.revenue || 1));
    range.set('size', '20');
    if (f.q?.trim()) range.set('keyword', f.q.trim());
    if (f.kind) range.set('kind', f.kind);
    if (f.status) range.set('status', f.status);
    return {revenue:await api('/crm/revenue?'+range)};
  }

  function toolbarTable(title,headers,list,row,extra,report=null) {
    const p=paginated(list, report);
    return toolbar(extra)+table(title,headers,p.items.map(row),report?.total ?? list.length,p.footer);
  }

  function readOnlyNotice() {
    return isMgmtRead() && !isMgmtWrite()
      ? '<p class="section-note">当前账号为股东/只读查看视图，仅可查看脱敏统计汇总，不可执行新增、修改、删除或附件下载操作。</p>' : '';
  }

  function customersPage() {
    const f=state.filters.customers || {};
    const report=state.data.customersPage;
    const list=report ? state.data.customers
      : state.data.customers.filter(c=>searchMatch(c.id) && (!f.type || c.type===f.type));
    return readOnlyNotice()+toolbarTable('客户档案',['客户编号','类型','归属状态'],list,c=>
      cell(esc(c.id))+cell(customerTypes[c.type])+cell(c.assigned===false?tag('待分配','amber'):tag('已分配','green')),
      selectFilter('type','客户类型',Object.entries(customerTypes)), report);
  }

  function businessPage() {
    const f=state.filters.business || {};
    const overview=state.data.overview || [];
    const report=state.data.businessPage;
    const overviewCards = overview.length
      ? '<section class="crm-overview-grid" aria-label="六大业务线开展概览">'+overview.map(item=>
          '<article class="crm-overview-card"><span>'+esc(kinds[item.kind] || item.kind)+'</span><strong>'+item.total+'</strong><small>待开展 '+item.planned+' · 进行中 '+item.inProgress+' · 已完成 '+item.completed+'</small></article>'
        ).join('')+'</section>' : '';
    const list=report ? state.data.business
      : state.data.business.filter(b=>searchMatch([b.id,b.customerId,kinds[b.kind],b.storeOrder?.orderNo,b.storeOrder?.tradeNo,b.storeOrder?.trackingNo].join(' ')) &&
        (!f.kind || b.kind===f.kind) && (!f.status || b.status===f.status));
    return readOnlyNotice()+overviewCards+toolbarTable('业务记录',['业务编号','客户编号','类型','日期','状态','商城脱敏明细'],list,b=>{
      const so = b.storeOrder;
      const soCell = so
        ? '<div class="cell-sub">单号 '+esc(so.orderNo)+(so.paidAmount!=null?' · 实付 '+money(so.paidAmount):'')+
          (so.orderStatusRaw?' · '+esc(so.orderStatusRaw):'')+' '+links('crm-store-order-detail',b.id,'查看脱敏明细')+'</div>'
        : '<span class="cell-sub">—</span>';
      return cell(esc(b.id))+cell(esc(b.customerId))+cell(kinds[b.kind])+cell(esc(b.businessDate))+
        cell(tag(statuses[b.status],b.status==='COMPLETED'?'green':''))+cell(soCell);
    }, selectFilter('kind','业务类型',Object.entries(kinds))+selectFilter('status','交付状态',Object.entries(statuses)), report);
  }

  function storeOrderMaskedDetail(businessId) {
    const biz = (state.data.business || []).find(b => b.id === businessId);
    const so = biz?.storeOrder;
    if (!so) return toast('该业务没有关联的商城订单明细', true);
    const orderedText = so.orderedAt ? String(so.orderedAt).replace('T', ' ').slice(0, 19) : '—';
    openDialog('线上商城订单（脱敏明细）',
      '<p class="section-note">为保护客户隐私，Web 管理端仅展示订单号、商品、金额与物流等脱敏业务信息；客户姓名、收货人、手机号与收货地址仅限授权运营在 App 端查看。</p>' +
      detailGrid([
        ['业务编号', biz.id],
        ['客户编号', biz.customerId],
        ['订单编号', so.orderNo || '—'],
        ['交易单号', so.tradeNo || '—'],
        ['订单金额', so.orderAmount != null ? money(so.orderAmount) : '—'],
        ['实付金额', so.paidAmount != null ? money(so.paidAmount) : '—'],
        ['下单时间', orderedText],
        ['商城订单状态', so.orderStatusRaw || '—'],
        ['商城支付状态', so.paymentStatusRaw || '—'],
        ['快递公司', so.expressCompany || '—'],
        ['快递单号', so.trackingNo || '—']
      ]) +
      section('商品信息', '<div class="prose">' + value(so.productInfo) + '</div>'),
      'MALL ORDER');
  }

  function revenuePage() {
    const {from,to}=dates(), report=state.data.revenue, writable=canWrite('FINANCE');
    const f=state.filters.revenue || {};
    const serverPaged = report.total != null && report.size != null;
    const entries = serverPaged ? (report.entries || [])
      : (report.entries || []).filter(r=>searchMatch([r.businessNumber,r.businessId,r.referenceNo,r.orderNo,kinds[r.kind]].join(' '))
        && (!f.kind || r.kind===f.kind) && (!f.status || r.status===f.status));
    const totalCount = serverPaged ? report.total : entries.length;
    const emptyHint = !totalCount && !f.q && !f.kind && !f.status
      ? '<p class="section-note">当前统计时段（'+esc(from)+' 至 '+esc(to)+'）暂无营收记录，可调整上方开始或结束日期查看跨月数据。</p>' : '';
    return readOnlyNotice()+
      '<form class="toolbar" id="crm-revenue-range">'+input('from','开始日期',from,'type="date" required')+
      input('to','结束日期',to,'type="date" required')+'<button class="btn" type="submit">查询时段</button>'+
      action('crm-export-revenue','','导出 Excel','btn')+'</form>'+
      '<p class="section-note">口径说明：净额 = 已收款 − 手工退款冲减（商城导入以实付金额入账，已退款订单不重复扣减）。</p>'+
      emptyHint+
      compactTable('按业务类型汇总',['业务类型','已收款','已退款','待收款','净额'],report.totals.map(t=>
        cell(kinds[t.kind])+cell(money(t.received))+cell(money(t.refunded))+cell(money(t.pending))+cell(money(t.net))))+
      toolbarTable('营收明细',['日期','业务类型','业务编号','流水 / 订单号','实付金额','状态','操作'],entries,r=>
        cell(esc(r.entryDate))+cell(kinds[r.kind])+cell(value(r.businessNumber))+
        cell(value(r.referenceNo)+(r.orderNo && r.orderNo!==r.referenceNo?'<div class="cell-sub">订单 '+esc(r.orderNo)+'</div>':''))+
        cell(money(r.amount)+(r.orderAmount!=null && Number(r.orderAmount)!==Number(r.amount)?'<div class="cell-sub">原价 '+money(r.orderAmount)+'</div>':''))+
        cell(paymentStatuses[r.status])+
        cell(r.imported?'商城导入':writable?'<div class="row-actions">'+links('crm-edit-revenue',r.id,'编辑')+links('crm-delete-revenue',r.id,'删除','row-link danger')+'</div>':'只读'),
        selectFilter('kind','业务类型',Object.entries(kinds))+selectFilter('status','收款状态',Object.entries(paymentStatuses)),
        serverPaged ? report : null);
  }

  function staffPage() {
    const {staff,expiring}=state.data;
    const f=state.filters.staff || {};
    const departments=[...new Set(staff.map(s=>s.department))].sort();
    const rows=staff.filter(s=>searchMatch([s.name,s.department,s.positionName].join(' ')) && (!f.department || s.department===f.department)
      && (!f.contractStatus || s.contractStatus===f.contractStatus));
    return readOnlyNotice()+
      '<div class="crm-page-actions">'+action('crm-export-staff','','导出员工参与统计 Excel','btn')+'</div>'+
      (expiring.length?compactTable('30 天内到期的合同',['员工','合同','到期日','操作'],expiring.map(c=>
        cell(esc(c.employeeName))+cell(esc(c.title))+cell(esc(c.endsOn))+cell(links('crm-staff',c.userId,'查看档案')))):
        '<p class="section-note">未来 30 天没有待到期的劳动合同。</p>')+
      toolbarTable('员工档案',['姓名','部门','岗位','入职日期','劳动合同','CRM 岗位','账号状态','操作'],rows,s=>cell(esc(s.name))+cell(esc(s.department))+
      cell(value(s.positionName))+cell(value(s.hiredOn))+cell(contractStatuses[s.contractStatus] || '—')+
      cell(value((s.jobs || []).map(job=>jobs[job]).join('、')))+cell(s.enabled?'在用':'已停用')+cell(links('crm-staff',s.id)),
      selectFilter('department','部门',departments.map(d=>[d,d]))+
      selectFilter('contractStatus','合同状态',Object.entries(contractStatuses)));
  }

  function storePage() {
    const sync = state.data.storeSync || {enabled:false,endpointConfigured:false,running:false,recentBatches:[]};
    const writable = isMgmtWrite();
    const statusCards = '<div class="highlight-summary">'+
      '<div><span>自动同步开关</span><strong>'+(sync.enabled?'已启用':'未启用')+'</strong><small>'+(sync.endpointConfigured?'已配置商城接口地址':'未配置接口地址')+'</small></div>'+
      '<div><span>当前执行状态</span><strong>'+(sync.running?'同步中':'空闲')+'</strong><small>支持定时拉取与手工触发</small></div>'+
      '<div><span>最近同步批次</span><strong>'+(sync.recentBatches?.length || 0)+'</strong><small>失败批次支持手工重试</small></div></div>';
    const importPanel = writable
      ? '<section class="panel"><div class="table-top"><h2>Web 脱敏直传导入（20 列单表 .xlsx / .csv）</h2><span>支持流式批量导入最多 20,000 行；仅返回导入计数与行号规则校验，绝不回显客户姓名或手机号</span></div>'+
        '<div class="crm-store-box"><div class="crm-page-actions">'+action('crm-store-template','','下载 20 列标准 Excel 模板','btn')+
        action('crm-store-sync','','立即同步线上商城','btn primary')+'</div>'+
        '<form id="crm-store-upload" class="toolbar"><label>选择商城导出 .xlsx 或 .csv 文件（≤ 20 MiB，最多 20,000 行）<input type="file" name="file" accept=".xlsx,.csv,text/csv,application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" required></label>'+
        '<button type="submit" class="btn primary">上传并脱敏导入</button></form>'+
        '<p id="crm-store-import-result" class="section-note" role="status"'+(lastImportSummary?'':' hidden')+'>'+esc(lastImportSummary || '')+'</p></div></section>'
      : '<p class="section-note">股东账号可只读查看线上商城同步批次状态；同步触发与表格导入操作仅限管理员和创始人。</p>';
    const batchRows = (sync.recentBatches || []).map(b=>
      cell(esc(b.id.slice(0,12)))+
      cell(tag(syncStatuses[b.status] || b.status, b.status==='SUCCEEDED'?'green':b.status==='FAILED'?'amber':''))+
      cell(esc(b.trigger || '—'))+
      cell(String(b.pages ?? 0))+
      cell(String(b.itemCount ?? 0))+
      cell((b.appliedCount ?? 0)+' / '+(b.skippedCount ?? 0))+
      cell(esc(String(b.startedAt || '').replace('T',' ').slice(0,16)))+
      cell(b.status==='FAILED'
        ? (writable ? action('crm-store-retry',b.id,'重试','row-link') : esc(b.error || '同步未完成'))
        : esc(b.error || '正常')));
    return readOnlyNotice()+statusCards+importPanel+
      compactTable('最近同步批次',['批次编号','状态','触发方式','页数','条目数','应用 / 跳过','开始时间','状态 / 操作'],batchRows);
  }

  const views = {customers:customersPage,business:businessPage,revenue:revenuePage,staff:staffPage,store:storePage};

  const primary = {
    revenue:()=>canWrite('FINANCE') ? ['crm-new-revenue','登记营收'] : null
  };

  function form(title,fields,path,method,message,onSuccess,transform=(_,data)=>data) {
    openDialog(title,'<form id="crm-form"><div class="form-grid">'+fields+'</div>'+formActions('保存')+'</form>',
      'CRM',{submit: async formElement=>{
        const data=new FormData(formElement);
        return mutate(async ()=>api(path,{method,body:await transform(formElement,Object.fromEntries(data),data)}),message,onSuccess);
      }});
  }

  function periodStatus(m,inactiveLabel) {
    const day=today();
    if (!m.active) return inactiveLabel;
    if (day<m.startsOn) return '尚未生效';
    if (day>m.endsOn) return '已到期';
    return '有效';
  }

  async function revenueForm(id='') {
    const record=state.data.revenue.entries.find(r=>r.id===id);
    const choices=record?[]:await api('/crm/revenue/business');
    if (!record && !choices.length) return toast('尚无业务记录，请先在业务记录中登记',true);
    form(record?'编辑营收':'登记营收',
      (record?'<input type="hidden" name="businessId" value="'+esc(record.businessId)+'">':
        select('businessId','关联业务',option('','请选择业务')+choices.map(b=>
          option(b.id,b.businessNumber+' · '+kinds[b.kind]+' · '+b.businessDate)).join(''),'required'))+
      input('entryDate','记账日期',record?.entryDate || today(),'type="date" required')+
      input('amount','金额（元）',record?.amount,'type="number" step="0.01" min="0" max="999999999999.99" required')+
      select('status','收款状态',enumOptions(paymentStatuses,record?.status))+
      input('referenceNo','流水单号（选填）',record?.referenceNo || '','maxlength="100" pattern="[A-Za-z0-9._/\\-]+" title="仅限字母、数字及 - _ / ." placeholder="如银行或支付平台单号"')+
      '<p class="form-hint full">按系统业务编号与非敏流水单号核对账目，单号中请勿填写客户姓名或手机号。</p>',
      record?recordPath('/crm/revenue',id):'/crm/revenue',record?'PUT':'POST','营收记录已保存');
  }

  function deleteRevenue(id) {
    confirmAction('删除这条营收记录？','仅允许删除非商城导入且未被退款记录依赖的手工营收记录，删除操作将记入系统审计日志。',
      ()=>mutate(()=>api(recordPath('/crm/revenue',id),{method:'DELETE'}),'营收记录已删除'),true);
  }

  async function staffDetail(id, range = null) {
    const params = new URLSearchParams();
    if (range?.from) params.set('from', range.from);
    if (range?.to) params.set('to', range.to);
    const query = params.toString() ? '?' + params : '';
    const {staff,contracts,participation,summary}=await api(staffPath(id)+query);
    const writable = canWrite('HR');
    const yearNow = today().slice(0,4);
    const sum = summary || {total:participation.length,responsibleCount:participation.filter(p=>p.responsible).length,
      participantCount:participation.filter(p=>!p.responsible).length,
      completedCount:participation.filter(p=>p.status==='COMPLETED').length,byKind:{}};
    const byKindText = Object.entries(sum.byKind || {}).map(([k,v])=>(kinds[k]||k)+' '+v).join(' · ') || '暂无分布';
    const summaryBlock = '<div class="highlight-summary">'+
      '<div><span>参与总计</span><strong>'+sum.total+'</strong><small>负责 '+sum.responsibleCount+' · 协办 '+sum.participantCount+'</small></div>'+
      '<div><span>已完成场次</span><strong>'+sum.completedCount+'</strong><small>非奖金化业务回顾参考</small></div>'+
      '<div><span>业务线分布</span><strong style="font-size:15px">'+esc(byKindText)+'</strong><small>'+(range?.from||range?.to?esc((range.from||'起')+' 至 '+(range.to||'今')):'全部时间')+'</small></div></div>';
    const rangeForm = '<form id="crm-staff-range" class="toolbar">'+
      input('from','开始日期',range?.from || '','type="date"')+
      input('to','结束日期',range?.to || '','type="date"')+
      '<button type="submit" class="btn">筛选时段</button>'+
      action('crm-staff-year',id+'/'+yearNow,yearNow+' 全年','btn')+
      action('crm-staff-all',id,'全部时段','btn text')+'</form>';
    const recordRows=participation.map(p=>cell(esc(p.businessNumber || p.businessId))+cell(kinds[p.kind])+cell(esc(p.businessDate))+
      cell(statuses[p.status])+cell(p.responsible?'负责人':'参与员工'));
    const contractRows=contracts.map(c=>{
      const attLinks = writable && (c.attachments || []).length
        ? '<div class="cell-sub">补充附件：'+(c.attachments || []).map(a=>links('crm-download-attachment',a.id,esc(a.fileName))).join(' · ')+'</div>'
        : (c.attachments || []).length ? '<div class="cell-sub">补充附件 '+(c.attachments.length)+' 份</div>' : '';
      const actionsHtml = writable
        ? '<div class="row-actions">'+links('crm-edit-contract',id+'/'+c.id,'编辑')+
          links('crm-renew-contract',id+'/'+c.id,'续签')+
          links('crm-upload-contract',c.id,c.fileName?'更换 PDF':'上传 PDF')+
          links('crm-add-attachment',c.id,'补充附件')+
          (c.fileName?links('crm-download-contract',c.id,'下载 PDF'):'')+
          (!c.active?links('crm-delete-contract',id+'/'+c.id,'删除','row-link danger'):'')+'</div>'
        : '<span class="cell-sub">只读</span>';
      return cell(esc(c.title)+(c.renewedFromId?' <span class="cell-sub">（续签）</span>':'')+attLinks)+
        cell(esc(c.startsOn)+' 至 '+esc(c.endsOn))+cell(periodStatus(c,'已归档'))+cell(actionsHtml);
    });
    const infoRows = [['部门',staff.department],['岗位',staff.positionName || '未填写'],['入职日期',staff.hiredOn || '未填写'],
      ...(staff.phone ? [['联系电话',staff.phone]] : []),['账号状态',staff.enabled?'在用':'已停用']];
    openDialog(staff.name,detailGrid(infoRows)+
      section('岗位职责','<div class="prose">'+value(staff.duties)+'</div>',writable?writeButton('crm-edit-staff',id,'编辑岗位职责'):'')+
      section('劳动合同',compactTable('合同档案',['合同','起止日期','状态','操作'],contractRows),
        writable?submitButton('crm-new-contract',id,'登记合同'):'')+
      section('业务参与统计与记录',rangeForm+summaryBlock+compactTable('参与历史',['业务编号','业务类型','业务日期','交付状态','参与方式'],recordRows)),'EMPLOYEE',
      {staffId:id,contracts,range});
  }

  function staffForm(id) {
    const staff=state.data.staff.find(s=>s.id===id);
    form('编辑岗位职责',input('positionName','岗位',staff?.positionName,'required maxlength="100"')+
      input('hiredOn','入职日期（选填）',staff?.hiredOn || '','type="date"')+
      notes('duties','工作职责',staff?.duties),staffPath(id),'PUT','员工档案已保存',()=>run(()=>staffDetail(id)),
      (_,data)=>({...data,hiredOn:data.hiredOn || null}));
  }

  async function contractForm(staffId,id,renew=false) {
    const existing=id?(await api(staffPath(staffId))).contracts.find(c=>c.id===id):null;
    const basePath=staffPath(staffId)+'/contracts';
    const targetPath=renew?recordPath(basePath,id)+'/renew':id?recordPath(basePath,id):basePath;
    const method=renew?'POST':id?'PUT':'POST';
    const defaultStart = renew && existing?.endsOn ? existing.endsOn : (existing?.startsOn || today());
    form(renew?'续签劳动合同':existing?'编辑劳动合同':'登记劳动合同',
      input('title','合同名称',renew?(existing?.title ? existing.title+'（续签）' : ''):existing?.title,'required maxlength="150"')+
      input('startsOn','开始日期',defaultStart,'type="date" required')+
      input('endsOn','结束日期',renew?'':existing?.endsOn,'type="date" required')+
      checkbox('active','有效合同（参与到期提醒）',renew?true:(existing?.active ?? true))+
      (renew?'<p class="form-hint full">续签保存后将自动把原合同标记为已归档，并关联至新合同。</p>':''),
      targetPath,method,renew?'合同已续签并归档原合同':'合同已保存',
      ()=>run(()=>staffDetail(staffId)),(_,data)=>({...data,active:data.active==='on'}));
  }

  function deleteContract(staffId, contractId) {
    confirmAction('删除这份归档合同？','仅允许删除已停用归档且未被续签引用的合同记录，操作将记入系统审计日志。',
      ()=>mutate(()=>api(recordPath(staffPath(staffId)+'/contracts',contractId),{method:'DELETE'}),'劳动合同已删除',
        ()=>run(()=>staffDetail(staffId))),true);
  }

  function contractFile(id,staffId,supplementary=false) {
    form(supplementary?'上传合同补充协议 PDF':'上传劳动合同 PDF',
      '<label class="full">PDF 文件（最多 8 MB）<input type="file" name="file" accept="application/pdf,.pdf" required></label>',
      recordPath('/crm/contracts',id)+(supplementary?'/attachments':'/file'),
      supplementary?'POST':'PUT',
      supplementary?'合同补充附件已上传':'合同附件已保存',
      ()=>run(()=>staffDetail(staffId)),(_,__,data)=>data);
  }

  function saveBlob(blob,name) {
    const url=URL.createObjectURL(blob), a=document.createElement('a');
    a.href=url;
    a.download=name;
    a.click();
    setTimeout(()=>URL.revokeObjectURL(url),1000);
  }

  async function roleForm(id) {
    const assigned=await api(recordPath('/admin/crm/roles',id));
    form('分配岗位权限',Object.entries(jobs).map(([code,label])=>checkbox(code,label,assigned.includes(code))).join('')+
      '<p class="form-hint full">业务运营可维护本人自建及分配给自己的客户与相关业务；财务管理营收台账；行政人事管理员工与劳动合同。</p>',
      recordPath('/admin/crm/roles',id),'PUT','岗位权限已保存',null,(_,data)=>({jobs:Object.keys(jobs).filter(job=>data[job]==='on')}));
  }

  async function submitForm(formEl, context) {
    if (formEl.id === 'crm-staff-range' && context?.staffId) {
      const data = Object.fromEntries(new FormData(formEl));
      if (data.from && data.to && data.from > data.to) return toast('开始日期不能晚于结束日期', true);
      return run(() => staffDetail(context.staffId, {from: data.from || '', to: data.to || ''}));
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
        const result = await api('/crm/store/import-excel', {method:'POST', body: fd});
        lastImportSummary = '导入完成：新增会员 '+result.membersCreated+' 条，更新 '+result.membersUpdated+' 条；新增订单 '+result.ordersCreated+' 条，更新 '+result.ordersUpdated+' 条。';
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

  const handlers = {
    'crm-new-revenue':()=>revenueForm(),'crm-edit-revenue':revenueForm,'crm-delete-revenue':deleteRevenue,
    'crm-export-revenue':async()=>{
      const {from,to}=dates();
      const blob=await api('/crm/revenue/export?'+new URLSearchParams({from,to}),{download:true});
      saveBlob(blob,'营收台账-'+from+'_'+to+'.xlsx');
      toast('已导出营收台账 Excel');
    },
    'crm-export-staff':async()=>{
      const blob=await api('/crm/staff/participation/export',{download:true});
      saveBlob(blob,'员工业务参与统计-'+today()+'.xlsx');
      toast('已导出员工业务参与统计 Excel');
    },
    'crm-staff':id=>staffDetail(id),
    'crm-staff-year':key=>{const [id,yr]=key.split('/'); return staffDetail(id,{from:yr+'-01-01',to:yr+'-12-31'});},
    'crm-staff-all':id=>staffDetail(id,null),
    'crm-edit-staff':staffForm,'crm-new-contract':id=>contractForm(id),
    'crm-edit-contract':key=>{const [s,c]=key.split('/'); return contractForm(s,c,false);},
    'crm-renew-contract':key=>{const [s,c]=key.split('/'); return contractForm(s,c,true);},
    'crm-delete-contract':key=>{const [s,c]=key.split('/'); return deleteContract(s,c);},
    'crm-upload-contract':(id,context)=>contractFile(id,context.staffId,false),
    'crm-add-attachment':(id,context)=>contractFile(id,context.staffId,true),
    'crm-download-contract':async(id,context)=>saveBlob(await api(recordPath('/crm/contracts',id)+'/file',{download:true}),
      context.contracts.find(c=>c.id===id)?.fileName || '劳动合同.pdf'),
    'crm-download-attachment':async(id,context)=>{
      const att=(context.contracts || []).flatMap(c=>c.attachments || []).find(a=>a.id===id);
      saveBlob(await api(recordPath('/crm/contracts/attachments',id),{download:true}), att?.fileName || '补充协议.pdf');
    },
    'crm-store-order-detail':storeOrderMaskedDetail,
    'crm-store-template':async()=>{
      saveBlob(await api('/crm/store/template',{download:true}), '线上商城订单导入模板.xlsx');
      toast('已下载 20 列导入模板');
    },
    'crm-store-sync':()=>mutate(()=>api('/crm/store/sync',{method:'POST'}),'已触发线上商城同步'),
    'crm-store-retry':id=>mutate(()=>api(recordPath('/crm/store/sync',id)+'/retry',{method:'POST'}),'已触发失败批次重试'),
    'crm-roles':roleForm
  };

  async function run(operation) {
    try {await operation();}
    catch(error) {toast(error.message,true);}
  }

  return {pages, isPage, isServerPaged, canOpen, load, render:page=>views[page](), primary:page=>primary[page]?.(),
    roleLabel: code=>jobs[code], handle:(name,id,context)=>run(()=>handlers[name](id,context)), submit:submitForm};
};
