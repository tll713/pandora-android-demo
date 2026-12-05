#!/usr/bin/env node
/**
 * 线上商城 20 列订单压测数据生成脚本（零第三方依赖）
 *
 * 用法：
 *   node scripts/generate-mall-orders.mjs --rows 10000 --format both --out output/perf
 *   node scripts/generate-mall-orders.mjs --rows 20000 --format csv --out output/perf
 *   node scripts/generate-mall-orders.mjs --rows 1000 --format xlsx --out output/perf
 *
 * 生成字段严格对齐最新 20 列单表「线上商城订单」模板：
 *   序号,用户名称,会员到期日,会员备注,会员权益已省金额,活动参与次数,未中奖次数,
 *   订单编号,收货人,手机号,收货地址,交易单号,快递公司,快递单号,商品信息,
 *   订单金额,实付金额,订单状态,下单时间,支付状态
 */
import { mkdir, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { deflateRawSync } from 'node:zlib';

const COLUMNS = [
  '序号', '用户名称', '会员到期日', '会员备注', '会员权益已省金额',
  '活动参与次数', '未中奖次数', '订单编号', '收货人', '手机号',
  '收货地址', '交易单号', '快递公司', '快递单号', '商品信息',
  '订单金额', '实付金额', '订单状态', '下单时间', '支付状态'
];

const SURNAMES = ['林', '周', '陈', '张', '王', '李', '赵', '刘', '杨', '吴', '徐', '孙', '胡', '朱', '高', '何'];
const GIVEN_NAMES = ['予安', '一鸣', '嘉宁', '晚晴', '知夏', '文清', '思远', '明轩', '子墨', '诗涵', '若曦', '浩然', '雨泽', '宇航', '景行', '清扬'];
const CITIES = ['上海市静安区南京西路', '北京市朝阳区建国门外大街', '杭州市西湖区文三路', '深圳市南山区科技园南区', '成都市高新区天府大道', '广州市天河区珠江新城'];
const EXPRESS = ['顺丰速运', '中通快递', '圆通速递', '京东物流', '韵达快递'];
const PRODUCTS = [
  '潘多拉年度限定茶具礼盒（含紫砂壶、四杯一托、礼盒手提袋与定制贺卡） x1',
  '高阶会员专享·精选单品挂耳咖啡季度礼盒装（30袋/盒，深烘+中烘混合口味） x2',
  '城市音乐节联名定制周边套装（帆布袋+不锈钢保温杯+黑胶纪念明信片+徽章套组，附限量编号收藏证书与礼盒包装） x1',
  '高端商务参访定制笔记本礼盒（头层牛皮封面+签字笔+金属书签） x1',
  '非遗手工丝绸方巾礼盒（桑蚕丝90x90cm，支持礼品包装与代写贺卡服务） x1',
  '超长商品描述压力测试专款：2026秋冬限量珍藏版综合礼盒【含定制有机茶叶2罐、手工陶艺品茗杯2只、精品茶点礼盒1份、品牌专属金属书签1枚、高端礼袋与手写祝福卡，适用于企业客户答谢及重要会员节日回馈场景，全链路冷链或顺丰特快配送保障】 x1'
];

function parseArgs(argv) {
  const opts = { rows: 10000, format: 'both', out: 'output/perf', seed: 20261205 };
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--rows' && argv[i + 1]) opts.rows = Math.max(1, Number(argv[++i]));
    else if (arg === '--format' && argv[i + 1]) opts.format = String(argv[++i]).toLowerCase();
    else if (arg === '--out' && argv[i + 1]) opts.out = argv[++i];
    else if (arg === '--seed' && argv[i + 1]) opts.seed = Number(argv[++i]);
  }
  if (!['csv', 'xlsx', 'both'].includes(opts.format)) {
    throw new Error(`Unsupported --format: ${opts.format} (use csv | xlsx | both)`);
  }
  return opts;
}

function mulberry32(seed) {
  let a = seed >>> 0;
  return () => {
    a |= 0;
    a = (a + 0x6D2B79F5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function pad2(n) {
  return String(n).padStart(2, '0');
}

function generateRows(totalRows, seed) {
  const rand = mulberry32(seed);
  const distinctCustomers = Math.max(1, Math.min(totalRows, Math.round(totalRows * 0.35)));
  const customers = Array.from({ length: distinctCustomers }, (_, idx) => {
    const n = idx + 1;
    const name = SURNAMES[idx % SURNAMES.length] + GIVEN_NAMES[(idx * 7) % GIVEN_NAMES.length] + (n > 256 ? n : '');
    const phone = '13' + String(5 + (idx % 5)) + String(10000000 + n).slice(-8);
    const isMember = idx % 5 !== 0; // ~80% members, ~20% non-members (blank expiry)
    const expiryYear = 2026 + (idx % 2);
    const expiryMonth = 1 + (idx % 12);
    const expiryDay = 1 + (idx % 28);
    return {
      name,
      phone,
      address: `${CITIES[idx % CITIES.length]}${10 + (idx % 900)}号${1 + (idx % 20)}栋${101 + (idx % 900)}室`,
      isMember,
      expiry: isMember ? `${expiryYear}-${pad2(expiryMonth)}-${pad2(expiryDay)}` : '',
      notes: isMember ? (idx % 3 === 0 ? '高净值复购老客' : '年度权益会员') : '',
      saved: isMember ? (15 + Math.floor(rand() * 500) + 0.5).toFixed(2) : '0.00',
      actCount: isMember ? 1 + (idx % 15) : 0,
      missedCount: isMember ? idx % 4 : 0
    };
  });

  const rows = new Array(totalRows);
  const statusPool = [
    ['已完成', '已支付'],
    ['已完成', '已支付'],
    ['已发货', '已支付'],
    ['待发货', '已支付'],
    ['待付款', '未支付'],
    ['已取消', '未支付'],
    ['已退款', '已退款']
  ];

  const baseEpoch = Date.UTC(2026, 9, 1, 8, 0, 0);
  for (let i = 0; i < totalRows; i++) {
    const seq = i + 1;
    // Skewed distribution: some customers have multiple orders in the same file
    const cIdx = Math.floor(rand() * distinctCustomers);
    const cust = customers[cIdx];
    const [orderStatus, payStatus] = statusPool[i % statusPool.length];
    const orderAmount = Number((49 + Math.floor(rand() * 1200) + (i % 10) * 0.1).toFixed(2));
    const discount = payStatus === '未支付' ? 0 : Number((orderAmount * (0.05 + (i % 15) * 0.01)).toFixed(2));
    const paidAmount = Math.max(0, Number((orderAmount - discount).toFixed(2)));
    const ts = new Date(baseEpoch + i * 60_000 * 3);
    const orderedAt = `${ts.getUTCFullYear()}-${pad2(ts.getUTCMonth() + 1)}-${pad2(ts.getUTCDate())} ${pad2(ts.getUTCHours())}:${pad2(ts.getUTCMinutes())}:${pad2(ts.getUTCSeconds())}`;
    const hasShip = orderStatus === '已完成' || orderStatus === '已发货';
    const exp = hasShip ? EXPRESS[i % EXPRESS.length] : '';
    const track = hasShip ? `${['SF', 'ZT', 'YT', 'JD', 'YD'][i % 5]}${String(1000000000 + seq)}` : '';
    const tradeNo = payStatus === '未支付' ? '' : `TR202612${String(seq).padStart(8, '0')}`;
    const product = PRODUCTS[i % PRODUCTS.length];

    rows[i] = [
      String(seq),
      cust.name,
      cust.expiry,
      cust.notes,
      cust.saved,
      String(cust.actCount),
      String(cust.missedCount),
      `ORD202612${String(seq).padStart(8, '0')}`,
      cust.name,
      cust.phone,
      cust.address,
      tradeNo,
      exp,
      track,
      product,
      orderAmount.toFixed(2),
      paidAmount.toFixed(2),
      orderStatus,
      orderedAt,
      payStatus
    ];
  }
  return rows;
}

function csvCell(val) {
  const s = String(val ?? '');
  return /[",\r\n]/.test(s) ? `"${s.replaceAll('"', '""')}"` : s;
}

function buildCsvBuffer(rows) {
  const lines = new Array(rows.length + 1);
  lines[0] = '\uFEFF' + COLUMNS.map(csvCell).join(',');
  for (let i = 0; i < rows.length; i++) {
    lines[i + 1] = rows[i].map(csvCell).join(',');
  }
  return Buffer.from(lines.join('\r\n') + '\r\n', 'utf8');
}

function xmlEsc(s) {
  return String(s ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll('\'', '&apos;');
}

function colRef(c) {
  let n = c + 1;
  let out = '';
  while (n > 0) {
    const rem = (n - 1) % 26;
    out = String.fromCharCode(65 + rem) + out;
    n = Math.floor((n - 1) / 26);
  }
  return out;
}

const CRC_TABLE = (() => {
  const t = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1);
    t[i] = c >>> 0;
  }
  return t;
})();

function crc32(buf) {
  let c = 0xFFFFFFFF;
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xFF] ^ (c >>> 8);
  return (c ^ 0xFFFFFFFF) >>> 0;
}

function buildZip(entries) {
  const locals = [];
  const centrals = [];
  let offset = 0;
  for (const { name, data } of entries) {
    const nameBuf = Buffer.from(name, 'utf8');
    const rawBuf = Buffer.isBuffer(data) ? data : Buffer.from(data, 'utf8');
    const compBuf = deflateRawSync(rawBuf, { level: 6 });
    const crc = crc32(rawBuf);

    const local = Buffer.alloc(30 + nameBuf.length);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(0, 6);
    local.writeUInt16LE(8, 8);
    local.writeUInt16LE(0, 10);
    local.writeUInt16LE(0, 12);
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(compBuf.length, 18);
    local.writeUInt32LE(rawBuf.length, 22);
    local.writeUInt16LE(nameBuf.length, 26);
    local.writeUInt16LE(0, 28);
    nameBuf.copy(local, 30);
    locals.push(local, compBuf);

    const central = Buffer.alloc(46 + nameBuf.length);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt16LE(0, 8);
    central.writeUInt16LE(8, 10);
    central.writeUInt16LE(0, 12);
    central.writeUInt16LE(0, 14);
    central.writeUInt32LE(crc, 16);
    central.writeUInt32LE(compBuf.length, 20);
    central.writeUInt32LE(rawBuf.length, 24);
    central.writeUInt16LE(nameBuf.length, 28);
    central.writeUInt16LE(0, 30);
    central.writeUInt16LE(0, 32);
    central.writeUInt16LE(0, 34);
    central.writeUInt16LE(0, 36);
    central.writeUInt32LE(0, 38);
    central.writeUInt32LE(offset, 42);
    nameBuf.copy(central, 46);
    centrals.push(central);

    offset += local.length + compBuf.length;
  }
  const cdSize = centrals.reduce((s, b) => s + b.length, 0);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.length, 8);
  eocd.writeUInt16LE(entries.length, 10);
  eocd.writeUInt32LE(cdSize, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);
  return Buffer.concat([...locals, ...centrals, eocd]);
}

function buildXlsxBuffer(rows) {
  const colRefs = COLUMNS.map((_, idx) => colRef(idx));
  const chunks = [
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>',
    '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>',
    `<row r="1">${COLUMNS.map((h, c) => `<c r="${colRefs[c]}1" t="inlineStr"><is><t>${xmlEsc(h)}</t></is></c>`).join('')}</row>`
  ];
  for (let i = 0; i < rows.length; i++) {
    const rNum = i + 2;
    const row = rows[i];
    let cells = '';
    for (let c = 0; c < row.length; c++) {
      const val = row[c];
      if (!val) continue;
      cells += `<c r="${colRefs[c]}${rNum}" t="inlineStr"><is><t>${xmlEsc(val)}</t></is></c>`;
    }
    chunks.push(`<row r="${rNum}">${cells}</row>`);
  }
  chunks.push('</sheetData></worksheet>');

  const contentTypes = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
  <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
</Types>`;
  const rels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>`;
  const workbook = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets><sheet name="线上商城订单" sheetId="1" r:id="rId1"/></sheets>
</workbook>`;
  const wbRels = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>`;
  const styles = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>
  <fills count="1"><fill><patternFill patternType="none"/></fill></fills>
  <borders count="1"><border/></borders>
  <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
  <cellXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/></cellXfs>
</styleSheet>`;

  return buildZip([
    { name: '[Content_Types].xml', data: contentTypes },
    { name: '_rels/.rels', data: rels },
    { name: 'xl/workbook.xml', data: workbook },
    { name: 'xl/_rels/workbook.xml.rels', data: wbRels },
    { name: 'xl/styles.xml', data: styles },
    { name: 'xl/worksheets/sheet1.xml', data: chunks.join('') }
  ]);
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const outDir = path.resolve(opts.out);
  await mkdir(outDir, { recursive: true });
  const t0 = performance.now();
  const rows = generateRows(opts.rows, opts.seed);
  const generated = [];
  if (opts.format === 'csv' || opts.format === 'both') {
    const csvPath = path.join(outDir, `mall-orders-${opts.rows}.csv`);
    const buf = buildCsvBuffer(rows);
    await writeFile(csvPath, buf);
    generated.push(`${csvPath} (${(buf.length / 1024 / 1024).toFixed(2)} MiB)`);
  }
  if (opts.format === 'xlsx' || opts.format === 'both') {
    const xlsxPath = path.join(outDir, `mall-orders-${opts.rows}.xlsx`);
    const buf = buildXlsxBuffer(rows);
    await writeFile(xlsxPath, buf);
    generated.push(`${xlsxPath} (${(buf.length / 1024 / 1024).toFixed(2)} MiB)`);
  }
  const elapsed = (performance.now() - t0).toFixed(0);
  console.log(`Generated ${opts.rows} mall order rows in ${elapsed}ms:`);
  for (const file of generated) console.log('  - ' + file);
}

main().catch(err => {
  console.error(err);
  process.exit(1);
});
