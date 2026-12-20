# Spec Delta

## Purpose

将用户头像与员工劳动合同 PDF 从 MySQL 文本/二进制大字段解耦到可插拔对象存储架构，消除接口 JSON 膨胀与 JVM 整包内存加载，并清理交付目录历史冗余旧 APK。

## ADDED Requirements

### Requirement: 提供可插拔 FileStorageService 抽象并支持本地磁盘与 S3/OSS 兼容实现
系统 SHALL 定义统一的文件存储抽象接口（`FileStorageService`），支持通过配置项 `pandora.storage.provider=local|s3` 在零外部依赖的本地独立文件目录存储与标准 S3/阿里云 OSS 兼容对象存储之间无缝切换；本地实现 MUST 使用服务端生成的随机存储键名并校验规范化路径防止路径穿越，S3/OSS 实现 MUST 通过标准签名 HTTP 请求完成存取而无需强绑定云厂商重型专有 SDK。

#### Scenario: 默认本地配置与切换对象存储配置分别读写文件
- **WHEN** 系统在默认 `local` 模式运行，以及通过配置对象存储端点和密钥切换至 `s3` 模式运行
- **THEN** 两种模式下业务代码均通过同一 `FileStorageService` 完成文件持久化、流式读取与删除，且本地模式零外部依赖即可正常启动运行

### Requirement: 用户头像解耦存储并支持鉴权流式访问与 HTTP 缓存
系统 MUST 将新上传的用户头像持久化至 `FileStorageService` 并在 `users` 表保存存储元数据（`avatar_storage_key`、`avatar_mime`、`avatar_sha256`），同时提供带登录鉴权与 `ETag` / `Cache-Control` 缓存头的只读访问端点（`GET /api/files/avatars/{userId}`）；`/api/directory`、`/api/workspace`、`/api/auth/me` 与 `/api/admin/users` MUST NOT 在列表 JSON 中内嵌 Base64 头像大字符串，对历史仅存 `avatar_data` 的老账号 SHALL 保持平滑兼容读取。

#### Scenario: 成员上传头像后加载百人通讯录列表
- **WHEN** 成员上传新头像并刷新通讯录列表
- **THEN** `/api/directory` 响应体仅返回轻量头像访问标识/URL 而不含 Base64 文本，浏览器/WebView 通过 `/api/files/avatars/{userId}` 拉取图片并命中 `ETag` 缓存复用

#### Scenario: 读取尚未重新上传头像的历史存量账号
- **WHEN** 请求访问仅在旧字段 `avatar_data` 留存数据的存量账号头像端点
- **THEN** 服务端自动从历史字段解码输出对应图片流，前端展示无破损

### Requirement: 员工劳动合同与补充协议 PDF 采用解耦存储与流式下载
员工主劳动合同与补充协议 PDF 上传 MUST 在完成格式与大小校验后写入 `FileStorageService`，数据库表（`crm_contracts`、`crm_contract_attachments`）仅记录 `storage_key`、`file_size` 与 `file_sha256` 等元数据；下载接口 MUST 采用 `StreamingResponseBody` 流式输出以控制堆内存占用，并对历史已存入 `LONGBLOB` 列的老合同文件保持兼容可读。

#### Scenario: 上传并流式下载员工劳动合同与补充协议 PDF
- **WHEN** 行政人事或管理员上传新的主合同或补充协议 PDF 并在员工详情页点击下载
- **THEN** 文件写入配置的存储后端（本地目录或对象存储），下载通过流式响应返回完整 PDF，且旧库中已存在的 `LONGBLOB` 合同仍可正常下载

### Requirement: 清理历史冗余交付 APK 产物
项目交付与静态资源目录（`web-admin/assets/`）MUST 移除历史过期旧版本 APK 文件，仅保留当前最新有效演示安装包与构建校验元数据，避免外部直接下载过时配置包及仓库体积无序膨胀。

#### Scenario: 核查交付目录中的 APK 资产
- **WHEN** 清理完成并重新构建最新演示 APK 同步至 `web-admin/assets/`
- **THEN** `web-admin/assets/` 下仅存在当前最新版本 APK 文件，历史旧版本 APK 已全部清理
