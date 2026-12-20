# Spec Delta

## Purpose

将站内通知由纯前台短轮询升级为多端持久化已读 + 服务端 SSE 准实时推送 + Android 原生系统通知栏提醒，同时修复 Android 安全区适配与 Web 管理端员工档案关联体验。

## ADDED Requirements

### Requirement: 站内通知已读状态持久化到服务端并支持跨端同步
系统 MUST 在 `workspace_notifications` 表中持久化通知已读时间戳（`read_at`），并提供已读标记端点（`POST /api/notifications/read`）支持按通知 ID 集合或一键全部标记已读；用户在新设备登录或清除本地浏览器/WebView 缓存后，已读通知 MUST 保持已读状态。

#### Scenario: 用户在设备 A 标记消息已读后在设备 B 登录查看
- **WHEN** 员工在 Web 或手机端将某条合同到期或任务变更通知标记为已读，随后切换另一台设备登录同一账号
- **THEN** 服务端返回该通知的已读状态，新设备未读角标不再将该条通知计为未读

### Requirement: 服务端提供基于 SSE 的准实时通知推送与安全鉴权降级
服务端 MUST 提供 SSE 事件流端点（`GET /api/notifications/stream`），当新任务通知、审批通知或定时到期提醒写入时即时推送通知摘要至在线客户端；鉴权方式 MUST 避免将长期登录 JWT 暴露在浏览器地址栏或服务器访问日志的 URL 查询参数中（采用受限请求头流式读取或短期一次性流票据）；客户端 SHALL 支持心跳检测、401 鉴权失效停止重连、断线指数退避重连及低频轮询兜底。

#### Scenario: 管理员派发新任务后目标员工在线即时收到通知
- **WHEN** 管理员向某在线员工创建并分派一条新任务
- **THEN** 服务端在写入通知的同时通过 SSE 流向该员工客户端推送事件，客户端无需等待 30 秒轮询周期即可立即刷新未读数与通知列表

### Requirement: Android 原生端支持系统级通知栏弹窗提醒
Android 客户端 MUST 在 `AndroidManifest.xml` 中声明 `POST_NOTIFICATIONS` 权限并在 Android 13（API 33）及以上按需申请授权；原生桥接层 MUST 提供受限通知能力，通过系统 `NotificationManager` 与 `NotificationChannel` 在收到新站内通知时弹出系统通知栏提醒（带标题、摘要与防重复通知 ID），用户点击通知栏条目可唤起或切回潘多拉 App 界面。

#### Scenario: 手机 App 运行期间收到新的任务或审批推送
- **WHEN** 手机端已开启通知权限且通过 SSE 或刷新接收到一条新的未读系统通知
- **THEN** Android 客户端通过原生桥接在系统通知栏弹出对应标题与内容摘要提醒，且同一通知不会重复轰炸弹窗

### Requirement: 修复 Android 安全区 WindowInsets 适配与管理端人事快捷流转
Android `MainActivity` MUST 使用系统 `WindowInsets` 监听动态获取状态栏、导航栏及软键盘安全边距，替代基于 `densityDpi / 160` 整数除法的粗略估算；同时 Web 管理端「员工档案」的「导出员工参与统计 Excel」MUST 透传界面选定的 `from`/`to` 日期区间参数，并在「组织与账号」与「员工档案」页面及弹窗间提供双向快捷跳转入口。

#### Scenario: 在不同 DPI 与全面屏手势导航机型上运行 App 并从管理端互跳人事档案
- **WHEN** 用户在高分屏 Android 设备打开 App，以及管理员在 Web 管理端从「组织与账号」查看成员或按年度在「员工档案」导出参与统计
- **THEN** App 顶部与底部内容不被状态栏或手势导航条遮挡；管理员可一键从成员行跳转对应员工档案，且全员导出 Excel 按所选日期区间过滤统计结果
