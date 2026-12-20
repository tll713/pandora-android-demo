# 潘多拉智能掌上工作系统

每日事项默认自动错开配色，新建时优先选用当天未使用的颜色，也可通过“颜色”按钮手动修改；配色同步到事项月历和公司日历。首页已移除“00/06”计数、事项月份标题的小箭头和新增事项下方的配色选项，新建事项自动配色。写日志时自动列出所选日期的事项，可一键带入正文，保留已有填写内容。日志页只显示本人日志，关键词输入即筛选，可组合日期范围，中文输入过程中保留输入框与焦点。所有日期入口统一使用可输入或下拉选择的年份、月份下拉和日历选日，移除顶部完整日期输入栏。年份可直接输入1000–9999年，也可点击同一控件右侧箭头选择；下拉以所选年份为基准，显示前6年、当年和后5年，共12年（例如2026年显示2020–2031年），输入或选择后范围随新年份更新，接近边界时平移范围保证12项。未输入完整有效年份时提示并禁止确认，输入期间保留焦点与光标。切换年月时自动校正月底与闰年日期，继续遵守事项、日志的日期范围限制，保留“今天”和时间分钟选择；详情弹窗底部统一留白。

公司新增“通讯录”，按部门、岗位展开成员，支持搜索姓名、部门、岗位和手机号；成员任务清单支持关键词、状态和优先级筛选，筛选条件与本人任务列表独立。任务清单、任务月视图中的详情均沿用原有任务权限，可申请编辑、删除，负责人可记录进展和完成任务；变更仍需审核。任务月视图通过带“选择日期”提示的年月标题跳转，移除换月箭头；“回到今天”显示当天日期并提供悬停说明。通讯录日志复用原有详情与评论功能：管理员、创始人可查看和评论他人日志，部门负责人限本部门，团队长限本部门员工，员工仅可看本人日志；任何人都不能自评，本人最近三天日志可编辑。联系人接口只提供基本联系信息，不返回身份证号。公司任务列表只显示本人负责的任务（含共同负责），整行支持点击和键盘打开。任务起止时间、事项改期及日志日期筛选使用统一日期选择器，可直接切换年月、使用快捷日期并精确选择分钟。

公司日历的月、周视图均在左上角显示“选择日期”入口，点击可选年月或直接跳转日期。周视图显示当前周的日期范围，可用两侧箭头切换上一周、下一周。

新建任务由系统指定唯一直属上级审核。找不到直属上级或有多位候选人时，表单会提示联系管理员检查组织设置。编辑和删除任务可按部门、职位和姓名选择一位或多位启用成员审核，申请人不能选自己。被指定的成员可在首页消息的“待我审核”中处理申请。所有选定审核人通过后申请才生效，任意一人驳回即结束。每人只能提交一次意见，申请详情会显示逐人状态、备注与通过人数。历史上未指定审核人的待审申请，以及旧客户端未提交审核人字段的编辑和删除申请，沿用原有审核规则。

此更新需重启后端并刷新 App 页面。后端启动会自动补充事项颜色和审核人、审核记录字段，保留原有业务数据；Android APK 需重新构建以包含更新后的前端资源。

面向中小企业的任务协作与工作日志系统。按甲方诉求实现「全员 App 端 + 管理员 Web 端 + 统一后端」的全栈架构：员工在 App 上处理任务、记录进展、写每日日志；管理员在 Web 端维护组织账号、查看系统日志和管理十大内容，任务申请在 App 任务页提交，审核在首页消息中处理。

首页消息包含申请审核、事件纪与任务看板更新。管理员和创始人可以在“审核结果”查看可见申请的处理结果；普通成员查看本人提交或本人被指定审核的申请结果。首页内容发布、修改、撤下，以及任务创建生效、修改、进展、完成、删除会生成持久通知，只向相应查看范围内的成员发送。工作区在页面恢复可见时刷新，并每 30 秒同步一次；消息列表展示最近 200 条内容更新通知。

新建或编辑任务时，管理员和创始人可在标签选择区新建、编辑共享标签；其他角色只能选择标签。打开任务表单时会重新获取标签，已打开的表单也会同步更新，保存标签时保留任务草稿。日志按部门、职位、成员、日期及提交情况筛选，成员列表随部门和职位联动；每日日志记录全天工作，不再提供标签或关联任务的填写与筛选。

本次更新后需重启后端并刷新 App 页面。后端启动时自动创建 `workspace_notifications` 表并保留现有数据，更新通知从本次版本启用后的变更开始记录。

## 系统架构

```
┌──────────────┐   ┌──────────────┐
│   App 端      │   │  Web 管理端   │
│ (安卓 WebView │   │  (原生 JS，   │
│  /浏览器预览)  │   │  由后端托管)  │
└──────┬───────┘   └──────┬───────┘
       │   HTTPS + JWT     │
       └────────┬─────────┘
        ┌───────▼────────┐
        │  Spring Boot    │
        │  后端 (8080)    │
        └───────┬────────┘
        ┌───────▼────────┐
        │   MySQL (pandora)│
        └────────────────┘
```

- `server/`：后端服务。Java 21、Spring Boot 3.3、Spring Security + JWT 登录鉴权、Spring Data JPA、MySQL 8。
- `web-admin/`：Web 管理端，原生 HTML/CSS/JS，由 Spring Boot 静态托管，与后端同端口（8080）。
- `pandora-app/`：App 端，原生 HTML/CSS/JS 页面 + 安卓 WebView 外壳；也可直接在浏览器预览调试。

## 核心功能

- 任务支持多个负责人，截止时间精确到分钟。
- 任务详情记录文字进展（不做百分比进度），任务完成无需审核。
- 任务的创建、编辑、删除需提交申请，由具备审核权限的角色审核通过后生效；不能审核自己的申请，驳回必须填写原因。
- 每人每天一篇综合工作日志，可补写或编辑最近三天；每次修改保留旧版本，更早日志只读。
- 月、周、日视图按月／周／日组织日志与关联任务，可直接选日期；公司任务表格仅显示本人负责的任务，支持关键词、状态和优先级筛选。
- 普通成员可申请创建本人任务，管理角色可分派管理范围内的负责人；编辑、删除权限由服务端校验。
- 使用手机号或姓名登录，管理员建号自动生成 18 位随机强密码，创建后仅展示一次。
- 个人资料可查看性别、身份证号、手机号；“我的”页可更换头像。
- 每日事项按天记录，仅本人可见，可在首页勾选完成。
- Web 管理端提供组织与账号、系统日志、十大内容和按岗位授权的 CRM 摘要与台账；App 保留任务标签，采用浅色背景与深色文字，没有选标签的任务按「长期任务」显示。系统日志汇总登录、写日志、评价日志、任务进展与审核、每日事项、账号操作等全部流水；十大内容按 01—10 位置与 App 首页「事件纪」一一对应。

## 二期 CRM 与员工档案

将后端和 Android App 一起升级。后端启动时创建所需 CRM 表，原有账号和资料继续使用。管理员在 Web 的「组织与账号 → 岗位权限」分配岗位。

| 岗位 | 可使用的功能 |
| --- | --- |
| 系统管理员、创始人 | 在 App 管理客户、会员和业务并导入 Excel。在 Web 核对摘要、营收及员工档案。岗位授权由系统管理员维护 |
| 业务运营 | 在 App 录入并维护本人负责的客户和会员，查看本人负责或参与的业务 |
| 财务 | 按日期和业务类型查看营收及登记手工流水；可见业务编号、日期和类型 |
| 行政人事 | 维护岗位职责、归档合同 PDF，查看员工参与的业务类型、日期和交付状态 |

- Android App 从「公司 → 客户与业务」进入客户档案和业务记录。Web 客户摘要只有系统编号和类型，业务摘要包含业务编号、客户编号、类型、日期和交付状态。
- 「营收台账」按记账日期统计已收款、已退款、待收款和净额。仅手工待收款可修改和删除。手工退款在原收款上填写退款日期、金额及原因，逐笔累计不得超出原实收。历史无原单的退款需先人工核对。商城按下单日统计，全额退款净额为零。部分退款缺少退款金额时列为待核对，暂不计入收退款金额。财务根据凭证核对累计退款后，台账、导出和手机端显示已确认金额。相同状态与实付金额的重导保留核对，变化后按新状态处理。
- 「员工档案」支持每份合同上传一份不超过 8 MB 的 PDF，列出 30 天内到期的有效合同。服务每天北京时间 09:00 向管理员、创始人和行政人事发站内提醒，同一合同到期日仅发送一次。业务参与记录可用于日后考核参考。
- App 的「客户与业务 → 导入 Excel」提供中文 `.xlsx` 模板。会员和订单每表最多 500 条、文件最多 2 MiB。导入使用商城来源和文本外部编号匹配记录，需要关联已有客户时填写系统客户编号。同一份文件可重复导入，更新结果按表显示。
- CRM 正式部署需使用 HTTPS，并通过 `PANDORA_CRM_ANDROID_SIGNERS` 配置发布 APK 签名证书的 SHA-256 指纹。演示包随本仓库的 `start.cmd` 启动演示后端后可用它的签名指纹进行验证。支持范围需用目标 Android 手机确认。

## 演示账号

仅显式启用 `demo` 配置时，首次启动后端才会写入演示种子数据。登录填写下表的姓名和演示密码；内部 ID 仅用于数据关联，不再作为登录名。已有账号无手机号时可先用姓名登录，由管理员补全个人资料。

| 演示密码 | 姓名（登录填写） | 角色 | 部门 |
| --- | --- | --- | --- |
| `admin` | 系统管理员 | 管理员 | 管理中心 |
| `founder` | 许文清 | 创始人 | 管理中心 |
| `manager` | 沈知夏 | 部门经理 | 产品设计部 |
| `zhou` | 周一鸣 | 团队长 | 产品设计部 |
| `lin` | 林予安 | 员工 | 产品设计部 |
| `chen` | 陈嘉宁 | 员工 | 市场运营部 |

新演示库首次启用 `demo` 配置启动时，会为全部 16 个预置演示账号写入员工档案（岗位、职责与示例入职日期），与演示权限和合同初始化分离；已有档案或手动修改不会在日常重启时被覆盖，`PANDORA_DEMO_DATA_ENABLED=false` 或正式环境不会写入。上述入职日期均为演示用示例日期，不代表真实入职时间或工龄依据。

如需为本机旧版演示库显式补录缺失的员工档案字段，可先停止后端进程，再使用打包后的服务端 JAR 执行只读预览、事务补录（自动生成脱敏备份）或按备份撤回：

```powershell
java -jar server/target/server-0.0.1-SNAPSHOT.jar --demo-staff-backfill --mode=preview --expected-db=pandora
java -jar server/target/server-0.0.1-SNAPSHOT.jar --demo-staff-backfill --mode=apply --expected-db=pandora --backup=tmp/demo-staff-backfill-backup.json
java -jar server/target/server-0.0.1-SNAPSHOT.jar --demo-staff-backfill --mode=rollback --expected-db=pandora --backup=tmp/demo-staff-backfill-backup.json
```

补录入口仅允许本机 MySQL 且必须启用演示数据配置，先核对 16 个预置账号身份，仅填充空白岗位/职责与空入职日期；撤回仅还原仍与补录结果一致的字段或删除未再编辑的新增档案，保留任何后续人工修改。

## 合同与工作交接

[人事操作说明](web-admin/README.md) 包括合同自动识别、续签、停用和离职交接。App 事项登记的经办人由登录身份确定，协同人员可选。打开事件纪单项可写仅自己可见的备注，清空后保存即可删除。

本机旧演示库的 16 份样本可在 Windows 项目根目录用下列命令更新。仅供保留 2026 年 12 月旧版单页未签样本的本机 pandora 演示库使用，依赖 .env 的 demo 配置、宋体与黑体，以及 Python reportlab、pypdf、pymysql。预览会生成 6 页样本并备份原件，写入之前请核对 tmp/pandora-contracts/backup/manifest.json。apply 同时清除预置服务事项中与经办人重复的协同记录。切勿提交本机备份。

```powershell
python scripts/demo-contracts.py preview
python scripts/demo-contracts.py apply
# 如需恢复尚未二次编辑的样本及重复协同关系，保留原脚本、字体与依赖
python scripts/demo-contracts.py rollback
```

演示文件统一使用潘多拉，工作地点假设为上海。身份、联系号码及金额均为演示占位，岗位间的薪资差异参考[国家统计局分岗位工资调查](https://www.stats.gov.cn/sj/zxfbhjd/202605/t20260515_1963707.html)，不代表实际工资或录用条件。合同结构参考[人社部门通用示范文本](https://rsj.ezhou.gov.cn/hdjl/xzzq/202205/t20220523_469368.html)。

## 本地运行

本地演示模式首次升级时，为内置账号一次性初始化近 30 天的普通工作日志，按账号和日期保留部分未提交状态。旧演示日志转为普通已提交记录并去掉标题末尾的“（演示）”，所选未提交日期仅清理未修改、无评论的演示记录；本人提交、版本和评论保留。日志保存到数据库后参与提交统计；启动时及每天北京时间 00:05 只为尚未初始化、且按规则应提交的日期补齐演示日志，已删除的日志不会重新生成，本人提交、版本和评论始终保留。上述内容属于本地初始化数据，不表示员工本人曾执行提交操作，普通新建账号也不会自动生成日志。

每日事项在启动时及每天北京时间 00:05 为内置账号补齐近 7 天和本月剩余日期（月末至少覆盖未来 3 天），每个尚未初始化的日期补足至 6 项，保留已有事项和完成状态；初始化后删除的事项不会重新生成。任务看板的演示任务在启动时补齐近 7 天至两个月后的月末，任务列表可一直查看跨月、跨年排期。`PANDORA_DEMO_DATA_ENABLED=false` 关闭内置账号初始化及定时补充，正式环境默认关闭。

此次更新需重启后端完成日志转换，再刷新 App 和 Web 管理端。手机首页已移除公司公告；组织账号输入关键词即时筛选。App 日志页仅显示本人日志，其他成员日志通过公司通讯录按原有权限查看与评论。

环境要求：JDK 21、Node.js 20+、MySQL 8（本地 root 密码见团队内部记录）。Windows PowerShell 下 npm 命令请使用 `npm.cmd`。

### 一键启动（Windows）

首次按下方说明准备好数据库，之后只需：

1. 启动本机 MySQL 服务，确认已经准备好下方的 `pandora` 数据库及对应账号。
2. 双击项目根目录的 `start.cmd`。首次启动后端时，按提示输入实际 MySQL 用户名和密码；脚本自动生成随机 JWT 密钥，将配置保存到 Git 忽略的根目录 `.env`，以后无需重复填写。也可手动复制 `.env.example` 为 `.env` 并填写。
3. 等待提示“启动完成”。
4. 打开 App 浏览器预览 `http://127.0.0.1:5173`，或 Web 管理端 `http://127.0.0.1:8080`。
5. 使用完毕后双击 `stop.cmd`。

启动窗口可以关闭，服务在后台继续运行。重复启动时会复用已经运行的潘多拉服务，无需重新填写配置；若端口被其他程序占用，会给出提示。后端代码更新后，先双击 `stop.cmd`，再双击 `start.cmd`，使新代码生效；只刷新浏览器不会更新后端进程。停止脚本仅结束由本项目启动脚本启动的进程，记录文件丢失时按当前脚本的完整路径恢复识别，不会停止 MySQL 或单独运行的其他服务。

前后端日志位于 `tmp/run/`，每次启动生成单独的 `.log` 和 `.error.log`。数据库账号或连接出错时查看 Backend 日志。首次启动需要联网下载 Maven 依赖，脚本优先使用已安装或已缓存的 Maven；等待超过 3 分钟会停止本次新启动的服务并提示重试。

仅检查环境而不启动服务，可在根目录执行：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\workspace.ps1 -Check
```

手机 APK 连接后端同样需要运行 `start.cmd`，手机与电脑连接同一网络；电脑 Wi-Fi IP 若变化，需更新 APK 中的服务器地址。脚本不会修改数据库账号、系统服务或防火墙设置。

### 1. 准备数据库

用 root 登录 MySQL 执行：

```sql
CREATE DATABASE pandora DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'pandora_app'@'localhost' IDENTIFIED BY '请替换为独立随机数据库密码';
GRANT ALL PRIVILEGES ON pandora.* TO 'pandora_app'@'localhost';
FLUSH PRIVILEGES;
```

将上面设置的实际密码填写到 `.env` 的 `PANDORA_DB_PASSWORD`。表结构由后端按 `server/src/main/resources/schema.sql` 创建；只有演示配置会写入演示数据。

### 2. 启动后端（端口 8080）

```powershell
# 手动启动不会自动读取根目录 .env，需先在当前终端设置环境变量
$env:SPRING_PROFILES_ACTIVE='demo'
$env:PANDORA_DB_PASSWORD='填写实际数据库密码'
$env:PANDORA_JWT_SECRET='填写至少32字节的随机密钥'
cd server
.\mvnw.cmd spring-boot:run
```

启动后即可访问：

- Web 管理端：`http://127.0.0.1:8080`
- 接口前缀：`http://127.0.0.1:8080/api`

### 3. 浏览器预览 App 端（端口 5173）

```powershell
cd pandora-app
npm.cmd start
```

访问 `http://127.0.0.1:5173`，用演示账号登录。日常修改 `pandora-app/src/` 代码后刷新页面即可验证，无需打包。

### 4. 运行测试

```powershell
cd pandora-app
npm.cmd ci
npm.cmd test
npm.cmd run check
npm.cmd run test:ui  # 自动启动预览服务，运行全部 9 组模拟 API 浏览器检查
```

### 5. 打包安卓 APK

```powershell
cd pandora-app
npm.cmd run build:android -- --api-base http://10.0.2.2:8080/api --allow-http
```

构建脚本使用独立缓存的 Android 35 平台与构建工具，首次构建自动下载，无需安装 Android Studio 或 Gradle。

打包时用 `--api-base` 指定后端，不再修改 Java 源码或硬编码电脑 IP。上例仅用于模拟器；真机演示请填写电脑实际局域网地址，并保证同一网络。默认要求 HTTPS，只有显式 `--allow-http` 才允许本地 HTTP 演示。构建不会修改源清单或自动递增版本号。

正式签名必须使用 `--release --api-base https://实际域名/api --keystore 受保护密钥路径 --key-alias 发布别名 --version-code 新整数`，并在环境变量设置 `PANDORA_KEYSTORE_PASSWORD`（可另设 `PANDORA_KEY_PASSWORD`）。正式构建拒绝 HTTP 和默认演示签名；不带 `--release` 的包始终标记为演示包。本机演示包见[安装与演示说明](pandora-app/deliverables/安装与演示说明.md)。服务器地址变化后需重新打包。

## 正式部署与升级

- 正式环境不启用 `demo` profile。注入独立的 `PANDORA_DB_URL`、`PANDORA_DB_USERNAME`、`PANDORA_DB_PASSWORD` 和 `PANDORA_JWT_SECRET`；默认不创建演示账号、不生成演示业务数据。曾提交过的数据库密码和 JWT 密钥应轮换，删掉源码中的值不能消除历史泄露。
- 首次空库部署可设置 `PANDORA_BOOTSTRAP_ENABLED=true`、`PANDORA_BOOTSTRAP_ADMIN_PHONE`、`PANDORA_BOOTSTRAP_ADMIN_PASSWORD`（12～64 位且不超过 72 字节）。如需同时初始化创始人，请一次性配齐 `PANDORA_BOOTSTRAP_FOUNDER_PHONE` 和 `PANDORA_BOOTSTRAP_FOUNDER_PASSWORD`，使用不同手机号和独立密码，密码长度要求相同。只填一项或号码重复时两人都不会创建。已有账号的数据库不会追加或重置账号。首次启动完成后移除全部初始化变量。管理员再从 Web 端创建公司成员，公开注册接口始终拒绝建号。
- 升级前停止写入并备份数据库与附件。旧岗位及客户负责人仅在首次升级到动态授权时迁入，已有动态授权表的库以当前名单为准。升级后请复核历史授权、待核对订单和遗留退款。Web 与 App 应配套更新。
- 本地打包后可运行 `node scripts/check-mysql-operations.mjs`。脚本使用本机 MySQL 3306 和项目数据库凭据，要求能创建与删除隔离测试库。它用同一个 JAR 验证空库、模拟旧库和两次重启，自动清理本次创建的临时库。
- 默认监听 `127.0.0.1:8080` 并要求 HTTPS。在同机反向代理配置有效 TLS 证书，将业务路径转发到该端口，覆盖客户端传入的 `Forwarded`/`X-Forwarded-*` 并写入可信协议、主机信息。不要将接受转发头的后端端口直接暴露公网。HTTPS 代理和证书需在实际环境配置。
- 用户只能补充姓名、性别、身份证格式资料；部门、手机号、角色和启用状态由管理员维护。填写资料不代表身份已经核验。旧的“待分配”账号无法登录；过去已自行填过部门的注册账号无法仅凭现有字段可靠识别，需要管理员核对成员名单并停用非公司账号。
- 后端 JAR 包含 Web 管理端资源，可独立运行；数据库仍需单独备份及配置。并发审核和任务写入使用数据库行锁，部署时请保留事务支持。

### 登录和退出

App 和 Web 登录失败达到限制后，会显示何时可以重试。部署可配置 `pandora.login.max-failures`（默认 8）及 `pandora.login.window-seconds`（默认 300）。同一个账号在两台设备登录时，退出其中一台会撤销该设备的会话。离线退出会清理本机登录状态，恢复网络后补办服务端退出。更新前签发的会话按原有效期结束，重新登录后使用新的退出机制。

### MySQL 升级、备份和恢复

1. 记录当前应用版本、MySQL 版本、备份时间和目标版本。升级前停止业务写入，从 MySQL 客户端配置登录路径，例如 `mysql_config_editor set --login-path=pandora-backup --host=服务器 --user=备份用户 --password`，根据提示输入密码。
2. 用 `mysqldump --login-path=pandora-backup --single-transaction --no-tablespaces --result-file=pandora-before.sql 数据库名` 生成备份。保存到受控位置，记录文件大小及 SHA-256，并确认备份完整。
3. 建立两个隔离测试库。一个用于启动新 JAR 检查空库安装，另一个用 SQL 备份恢复后运行新 JAR，检查旧库升级。重启新 JAR 并核对账号、任务负责人、审批、日志版本、客户会员及订单营收关联。
4. 通过隔离实例的 MySQL 客户端连接到空库，再执行 `source pandora-before.sql` 演练恢复并计时。用与该库兼容的应用版本验证登录和代表性查询，对照升级前的记录标识、数量、关系和金额。
5. 发布遇到异常时，保留失败后的数据库副本与启动日志。需要恢复时，先在隔离库核对备份及应用版本，再切换到已验证的恢复库。

真实前后端端到端检查使用独立 H2 数据库，不连接本地 MySQL，也不使用演示密码。安装浏览器依赖后，在根目录运行：

```powershell
cd pandora-app
npm.cmd ci
npx.cmd playwright install chromium
cd ..
$env:PANDORA_E2E='true'
.\server\mvnw.cmd -f server/pom.xml verify
```

Windows 默认使用 Edge；其他系统使用 Playwright Chromium。可用 `PANDORA_BROWSER_CHANNEL` 指定浏览器渠道。`verify` 覆盖后端、真实浏览器业务闭环、Android 来源与 CSP，并构建 JAR。CI 工作流位于 `.github/workflows/verify.yml`。

## 接口概览

所有业务接口位于 `/api` 下，除登录外均需 `Authorization: Bearer <token>`。

| 接口 | 说明 |
| --- | --- |
| `POST /api/auth/login`、`GET /api/auth/me` | 登录、当前用户 |
| `GET /api/workspace` | 工作区聚合数据（任务、成员、公告等） |
| `GET /api/calendar/metadata?year=2026` | 自动同步的年度假期、调休、节气与同步状态，只读 |
| `POST /api/tasks/requests` | 提交任务创建／编辑／删除申请 |
| `POST /api/tasks/requests/{id}/review` | 审核变更申请 |
| `POST /api/tasks/{id}/progress` | 记录任务文字进展 |
| `POST /api/tasks/{id}/complete` | 标记任务完成（免审核） |
| `POST /api/tasks/{id}/pin` | 置顶／取消置顶任务 |
| `POST /api/logs`、`GET /api/logs/history` | 保存最近三天的日志、查询历史日志 |
| `GET /api/announcements` | 公告列表 |
| `GET/POST /api/admin/users` | 账号查询与创建 |
| `GET /api/admin/tasks`、`/admin/requests`、`/admin/logs`、`/admin/stats` | 管理端查询与统计 |
| `POST/DELETE /api/admin/announcements` | 公告维护 |
| `GET/POST /api/admin/highlights`、`PUT/DELETE /api/admin/highlights/{id}` | 十大内容查询、录入、编辑、发布与删除 |

数据库共 17 张表：`users`、`tasks`、`task_owners`、`task_history`、`change_requests`、`work_logs`、`log_versions`、`announcements`、`pins`、`highlights`、`tags`、`log_comments`、`daily_todos`、`demo_activity_days`、`operation_logs`、`workspace_notifications`、`calendar_years`，定义见 `server/src/main/resources/schema.sql`。

### 日历自动更新

- 日期和“今天”跟随设备本地时间，跨零点自动刷新；从后台恢复、重新联网或修改系统时间后也会检查。用户主动查看的其他日期保留，正在编辑的任务、事项与日志草稿不会改写日期。
- 农历由浏览器中文历法计算；24 节气由服务端 `lunar-java 1.7.8` 按北京时间计算，支持 1900～2100 年，不需每年更新日期表。
- 放假与调休无法仅靠日期算法推算。服务端启动后异步检查当年、次年，此后每 6 小时检查；浏览其他年份时也自动检查。使用 [holiday-cn](https://github.com/NateScarlet/holiday-cn) 提供的结构化数据及其中的政府公告来源。该项目是第三方整理源，并非政府实时接口；公告发布、数据源收录和下一次检查之间存在延迟。
- 自动同步验证年份、有效日期、重复日期、休班类型和 HTTPS 政府公告链接。主地址不可用时自动尝试同一仓库的 jsDelivr 分发地址；全部失败、404 或响应无效时保留最近有效数据，不把未知安排当作已公布。数据库 `calendar_years` 和 App 本地缓存支持后续断网使用；首次启动预置已核实的 [2025 年公告](https://www.gov.cn/zhengce/zhengceku/202411/content_6986383.htm)及 [2026 年公告](https://www.gov.cn/zhengce/zhengceku/202511/content_7047091.htm)作为备用。新年度首次获取数据需服务端能访问 `raw.githubusercontent.com:443` 或 `fastly.jsdelivr.net:443`；分发缓存也可能产生更新延迟。
- 无日历人工编辑页面或写入 API。重启更新后的后端会自动创建缓存表；Android 已安装的旧包需重新构建安装后才包含本次跨日刷新和自动加载逻辑。

## 项目结构

```
├── server/            后端：Spring Boot 应用（controller/service/model/repository/config）
├── web-admin/         Web 管理端：index.html + app.js + style.css
├── pandora-app/       App 端
│   ├── src/           页面与业务逻辑（app.js、domain.js、样式）
│   ├── android/       安卓 WebView 外壳源码
│   ├── scripts/       安卓构建脚本 build_android.py
│   ├── tests/         业务规则测试与浏览器操作检查
│   └── deliverables/  安装演示说明与验证记录
└── 潘多拉智能掌上工作系统PDR需求评审稿.docx   需求评审稿（甲方诉求对照）
```

## 当前边界

- 一期按甲方核心诉求交付任务—审核—日志闭环，未接入 AI 功能。
- 任务变更支持指定单人审核或多人全员通过；选择菜单按组织分层展示，会签不设固定先后顺序。
- 演示口令只用于显式演示环境；正式环境的初始管理员、密码和签名密钥由外部配置。
- 安卓包为演示签名，正式发布需替换为受保护的发布签名。
- 后端默认本机 MySQL（localhost:3306），多环境连接由环境变量配置。

## Web 管理后台升级

管理端支持成员维护、公告编辑与置顶，以及公司重要事项、公司派发任务的录入维护。个人事项属于成员隐私，管理端不展示、不可维护；每日事项只在本人 App 内可见。任务申请在 App 任务页提交，审核在首页消息中处理。具体权限、数据库升级及验收方式见 [Web 管理端说明](web-admin/README.md)。
