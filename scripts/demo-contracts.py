"""Pandora local demo only. Python dependencies: reportlab, pypdf, pymysql."""
from pathlib import Path
import hashlib, io, json, os, sys
from reportlab.pdfgen import canvas
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab.lib.pagesizes import A4
from pypdf import PdfReader
import pymysql

SALARY = dict(admin=11500,chen=9200,founder=0,huang=21000,li=27500,lin=8200,liu=11500,
              manager=18500,sun=8000,wang=12500,wu=14500,yang=14800,zhang=16500,
              zhao=13800,zhou=15800,zhou2=7600)
W,H=A4
ink='#172E3B'
teal='#126558'
grey='#526571'
def check(ok,msg):
    if not ok: raise ValueError(msg)

def build(r,num):
    uid=r['user_id']
    partner=uid=='founder'
    title='合伙协议' if partner else '劳动合同'
    code=f"PDR-{'HH' if partner else 'LD'}-{r['starts_on'].year}-{num:03d}"
    out=io.BytesIO()
    doc=canvas.Canvas(out,pagesize=A4,invariant=1)
    doc.setTitle('潘多拉 · '+title+' · '+code)
    doc.setAuthor('潘多拉')
    def txt(x,y,t,size=12,color=ink,font='Song',right=False):
        doc.setFont(font,size)
        doc.setFillColor(color)
        (doc.drawRightString if right else doc.drawString)(x,H-y,str(t))
    def rule(y,x=54,end=W-54):
        doc.setStrokeColor('#BCCBC9')
        doc.setLineWidth(.55)
        doc.line(x,H-y,end,H-y)
    def block(y,t,size=12,step=23,indent=0):
        line=''
        for ch in t:
            if pdfmetrics.stringWidth(line+ch,'Song',size)>W-112-indent:
                txt(56+indent,y,line,size)
                y+=step
                line=''
            line+=ch
        txt(56+indent,y,line,size)
        return y+step
    def page(i,heading):
        txt(54,45,'潘多拉    /    '+title,12,teal,'Hei')
        txt(W-54,45,code,10,grey,'Helvetica',True)
        rule(60)
        txt(54,102,heading,22,ink,'Hei')
        rule(782)
        txt(54,805,'演示样本 · 未签署 · 不具法律效力',10,grey)
        txt(W-54,805,f'{i:02d}   /   06',10,teal,'Helvetica',True)
    def articles(i,heading,rows):
        page(i,heading)
        y=156
        for k,t in rows:
            txt(56,y,k,14,teal,'Hei')
            y=block(y+32,t)+29
        check(y<797,'条款溢出')
        doc.showPage()
    page(1,title)
    txt(55,142,'合同名称：'+title+'（'+code+'）',13)
    txt(55,171,'甲方：潘多拉',13)
    txt(55,198,'办公地点：上海市浦东新区示例路 18 号（虚构地址）',12,grey)
    rule(222)
    # Reserved placeholders, never use real ID or login phone.
    fields=[('乙方',r['name']),('性别',r['gender']),('手机号',f'1000000{num:04d}'),
            ('身份证号',f'00000019900101{num:04d}'),('所属部门',r['department']),
            ('岗位名称',r['position_name']),('入职日期',r['hired_on']),
            ('合同开始日期',r['starts_on']),('合同结束日期',r['ends_on'])]
    for k,(label,v) in enumerate(fields):
        txt(56,256+42*k,f'{label}：{v}',13)
        rule(270+42*k)
    block(648,'本期约定自上述合同开始日期起执行。入职日期仅供核对档案，不代表本期协议开始日期。')
    block(714,'本文件中的号码、地址及金额仅供软件演示，不能用于实际身份核验、签约、发薪或联系。',11)
    doc.showPage()
    duties=r['duties'].strip()
    if not partner:
        articles(2,'一    期限、岗位与工作地点',[
          ('第一条    合同期限',f"双方约定本期为固定期限，自 {r['starts_on']} 起至 {r['ends_on']} 止。本期不另行约定试用期。双方各留存一份内容一致的合同文本。"),
          ('第二条    工作安排',f"乙方在潘多拉{r['department']}担任{r['position_name']}。岗位职责：{duties}"),
          ('第三条    工作地点','乙方常驻上海。临时外出参访、活动执行或客户拜访按实际工作安排办理。需要长期变更工作地点的，双方事先协商并书面确认。'),
          ('第四条    工作条件','甲方按岗位提供设备、系统账号及必要培训。乙方妥善保管设备，按授权使用系统，遇到设备故障或安全风险及时报告并申请处理。')])
        articles(3,'二    工时、休假与劳动报酬',[
          ('第五条    工作时间','实行标准工时制，每周一至周五工作，上午九时至十二时，下午十三时至十八时。午间休息一小时。因工作需要延长工时的，按规定安排补休或支付加班工资。'),
          ('第六条    休息休假','乙方享有法定节假日、带薪年休假和符合条件的其他假期。乙方应提前说明休假期间需要接续的工作，突发情况可在条件允许后及时补办手续。'),
          ('第七条    工资标准',f"双方约定本岗位税前固定月工资为人民币 {SALARY[uid]:,} 元。甲方于每月 10 日以银行转账方式支付上月工资，遇休息日或法定节假日提前至最近工作日支付，并提供明细。"),
          ('第八条    费用与核对','个人承担的社会保险费及个人所得税按规定代扣代缴。经批准发生的差旅和客户服务等费用依报销流程结算。乙方对明细有疑问，可提出核查并获得答复。')])
        articles(4,'三    福利、保护与保密义务',[
          ('第九条    社会保障','甲乙双方按规定参加社会保险并缴纳相关费用，依法办理住房公积金手续。乙方发生工伤、患病或非因工负伤等情形，按相应规定享受待遇。'),
          ('第十条    劳动保护','甲方提供符合安全卫生要求的工作条件，告知岗位风险及应急措施。涉及活动现场、设备操作或外勤的，甲方安排必要的安全培训和防护措施。'),
          ('第十一条    规章制度','甲方向乙方公示与工作相关的制度，明确考勤、费用、数据使用和安全管理要求。乙方遵守已依法制定并告知的规章制度，有权对不安全作业提出异议。'),
          ('第十二条    数据与成果','乙方仅在工作需要及授权范围内处理客户、人员、交易和研发资料。对未公开的商业信息承担保密义务。职务成果按法律规定及双方专项书面约定处理。')])
        articles(5,'四    变更、解除与工作交接',[
          ('第十三条    合同变更','双方就岗位、工作地点、劳动报酬等约定发生变化时，经协商一致以书面方式变更。变更文本由双方各执一份，未变更部分继续执行。'),
          ('第十四条    续订与终止','合同期满前，双方沟通续订意向。续订时另行书面明确下一期起止时间和相关待遇。解除、终止或依法顺延劳动合同，按适用规定办理。'),
          ('第十五条    交接与结算','乙方按清单移交未完成任务、客户跟进记录及保管物品。甲方指定接任人员，收回系统权限，依法结清工资及应付费用，出具相应证明并办理有关转移手续。'),
          ('第十六条    争议处理','履行中如有分歧，双方可协商处理，也可依法申请调解、劳动仲裁或提起诉讼。任何内部沟通程序均不限制双方依法维护自身权益。')])
    else:
        pages=[
         ('一    合作目的与投入',[('合作范围','双方围绕潘多拉客户服务、会员运营和数字化产品开展合作。合作范围发生重大变更前，双方应书面确认新的目标与资源投入。'),('投入登记','甲方提供项目运营场地、系统与团队支持。乙方负责经营规划和资源协调。资金投入须经书面确认并记入独立台账，本样本不产生真实出资义务。'),('期限与续期','双方按首页列明的本期起止日安排工作。期满前共同评估项目成果，协商后续安排并签署新的文件。')]),
         ('二    经营管理与决策',[('分工','岗位职责：'+duties+'。甲方组织执行经营计划，按月汇总预算执行情况及重要客户服务进展。'),('决策程序','年度预算、重大支出、引入新合作人和对外担保等事项需提前披露资料并经双方书面确认。未经授权不得以对方名义承诺交易。'),('利益冲突','涉及关联方交易时，相关方须主动披露可能影响判断的利益安排，并保留会议纪要和决策依据。')]),
         ('三    结算、风险与资料管理',[('财务核对','双方按季度核对收入、支出、税费及未结款项，保存原始凭据。对账有异议的款项单独列示，核实后再纳入分配。'),('收益及风险','可分配收益及亏损承担依双方另行签署的分配清单和适用规则执行。未经确认不得预支收益或以项目资产清偿个人债务。'),('保密与成果','合作资料按授权范围查阅。原有知识产权归原权利人，新增成果另行书面明确归属。合作结束后停止使用未获许可的资料。')]),
         ('四    退出、清算与争议处理',[('退出安排','拟退出方应书面说明退出原因及交接计划，双方盘点存量客户、未结合同、应收应付款项和保管的资料。'),('清算与交接','双方核对资产负债，按已签署的结算方案处理剩余权益，完成资料移交及访问权限回收，留存书面确认。'),('争议解决','争议由双方先行协商，协商未果可依法向有管辖权的人民法院提起诉讼。争议期间继续妥善保管双方共有的业务资料。')])]
        for i,(heading,clauses) in enumerate(pages,2):
            articles(i,heading,[(f'第{(i-2)*3+k}条    '+label,body) for k,(label,body) in enumerate(clauses,1)])
    page(6,'五    补充约定与签署确认')
    block(159,'双方已阅读正文各项约定。对合同的补充应以双方书面确认的文件为准。本文本一式两份，甲乙双方各执一份。')
    txt(56,245,'补充约定',14,teal,'Hei')
    for y in [296,343,390]: rule(y)
    for x,who in [(56,'甲方（盖章）'),(314,'乙方（签字）')]:
        txt(x,450,who,14,teal,'Hei')
        txt(x,515,'签署：__________________')
        txt(x,568,'日期：____ 年 ____ 月 ____ 日')
    rule(610)
    txt(56,656,'文本领取确认',14,teal,'Hei')
    txt(56,697,'乙方确认已领取一份完整文本。')
    txt(56,744,'领取人：__________________            日期：____ 年 ____ 月 ____ 日')
    doc.showPage()
    doc.save()
    data=out.getvalue()
    pdf=PdfReader(io.BytesIO(data))
    check(len(pdf.pages)==6 and len(data)<8388608,'页数或体积异常')
    text=pdf.pages[0].extract_text()
    check(all(str(v) in text for k,v in fields),'档案核对失败')
    return code+'.pdf',data

def run(mode):
    check(mode in ['preview','apply','rollback'],'请选择 preview、apply 或 rollback')
    env=dict(l.strip().split('=',1) for l in Path('.env').read_text(encoding='utf-8-sig').splitlines() if '=' in l and not l.startswith('#'))
    env.update(os.environ)
    check(env.get('SPRING_PROFILES_ACTIVE')=='demo' and env.get('PANDORA_DEMO_DATA_ENABLED','true').lower()=='true','仅限演示配置')
    root=Path('tmp/pandora-contracts')
    backup=root/'backup'
    root.mkdir(parents=True,exist_ok=True)
    pdfmetrics.registerFont(TTFont('Song','C:/Windows/Fonts/simsun.ttc',subfontIndex=0))
    pdfmetrics.registerFont(TTFont('Hei','C:/Windows/Fonts/simhei.ttf'))
    db=pymysql.connect(host='127.0.0.1',user=env['PANDORA_DB_USERNAME'].strip('"'),password=env['PANDORA_DB_PASSWORD'].strip('"'),database='pandora',charset='utf8mb4',cursorclass=pymysql.cursors.DictCursor)
    try:
        cur=db.cursor()
        cur.execute("""SELECT c.*,s.hired_on,s.duties,s.position_name,u.name,u.gender,u.department
          FROM crm_contracts c JOIN users u ON u.id=c.user_id JOIN crm_staff s ON s.user_id=u.id
          ORDER BY c.user_id FOR UPDATE""")
        rows=cur.fetchall()
        check(len(rows)==16 and {r['user_id'] for r in rows}==set(SALARY),'预置账号不匹配')
        cur.execute("""SELECT p.business_id,p.user_id FROM crm_participants p JOIN crm_business b ON b.id=p.business_id
            WHERE b.kind<>'MALL_ORDER' AND b.id REGEXP '^crm-business-[0-9]+$'
            AND p.user_id=COALESCE(b.recorded_by,b.owner_id) FOR UPDATE""")
        dup=list(cur.fetchall())
        manifest=backup/'manifest.json'
        old=json.loads(manifest.read_text('utf8')) if manifest.exists() else None
        records={}
        changes=[]
        sha=lambda data:hashlib.sha256(data).hexdigest()
        for num,r in enumerate(rows,1):
            uid=r['user_id']
            check(r['contract_type']==('PARTNER' if uid=='founder' else 'LABOR') and r['active'] and not r['storage_key'] and r['file_data'] and sha(r['file_data'])==r['file_sha256'],'合同类型或指纹异常')
            name,data=build(r,num)
            (root/name).write_bytes(data)
            record=dict(id=r['id'],old_name=r['file_name'],before=r['file_sha256'],after=sha(data),name=name)
            if old:
                saved=old['records'][uid]
                check(saved['id']==r['id'] and saved['after']==sha(data) and sha((backup/(uid+'.pdf')).read_bytes())==saved['before'],'备份或模板已变动')
                record=saved
            else:
                check('演示未签署' in r['file_name'] and len(PdfReader(io.BytesIO(r['file_data'])).pages)==1 and '演示样本' in PdfReader(io.BytesIO(r['file_data'])).pages[0].extract_text(),'非旧演示附件，跳过整批')
            check((r['file_name'],r['file_sha256']) in [(record['old_name'],record['before']),(record['name'],record['after'])],'合同已被编辑')
            records[uid]=record
            if mode=='rollback':
                check(old,'缺备份')
                name,data=record['old_name'],(backup/(uid+'.pdf')).read_bytes()
            if sha(data)!=r['file_sha256']:changes.append((name,data,len(data),sha(data),r['id'],r['file_sha256']))
        if mode=='preview':
            if not old:
                backup.mkdir(exist_ok=False)
                for r in rows:(backup/(r['user_id']+'.pdf')).write_bytes(r['file_data'])
                manifest.write_text(json.dumps(dict(records=records,duplicates=dup),ensure_ascii=False,indent=2),'utf8')
            db.rollback()
        else:
            check(old,'先执行预览备份')
            for params in changes:
                cur.execute('UPDATE crm_contracts SET file_name=%s,file_data=%s,file_size=%s,file_sha256=%s WHERE id=%s AND file_sha256=%s',params)
                check(cur.rowcount==1,'合同有变动')
            for item in old['duplicates']:
                keys=(item['business_id'],item['user_id'])
                if mode=='apply' and item in dup:
                    cur.execute('DELETE FROM crm_participants WHERE business_id=%s AND user_id=%s',keys)
                elif mode=='rollback' and changes:
                    cur.execute("""INSERT IGNORE INTO crm_participants(business_id,user_id) SELECT id,%s FROM crm_business
                    WHERE id=%s AND COALESCE(recorded_by,owner_id)=%s""",(keys[1],*keys))
            db.commit()
        print(mode,'contracts',len(rows),'changes',len(changes),'duplicates',len(dup))
    finally:db.close()

if __name__=='__main__':run(sys.argv[1] if len(sys.argv)>1 else 'preview')

