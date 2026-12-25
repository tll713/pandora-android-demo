## ADDED Requirements

### Requirement: 商城多页增量同步仅在首页应用重叠窗口且不回退分页游标
外部商城自动同步客户端 `HttpCrmStoreSyncClient` MUST 仅在单次轮询的第 1 页请求中对初始游标时间前移 `overlapSeconds` 重叠窗口，且前移时 MUST NOT 附带原时刻对应的 `afterId`；从第 2 页起 MUST 严格使用上一页返回的精确 `(updatedAt, externalId)` 游标向后拉取，不得再次减去 `overlapSeconds`。

#### Scenario: 高峰期单批超过一页的多页同步正常推进完成
- **WHEN** 商城在 60 秒内产生超过单页上限（200 条）的更新且 `overlapSeconds` 设为 60 秒，定时或手动同步拉取第 1 页与第 2 页
- **THEN** 第 1 页请求仅携带前移 60 秒的 `updatedSince`（不带错位 `afterId`），第 2 页请求精确携带第 1 页返回的 `updatedAt` 与 `afterId`，整个批次顺利推进完成而不再报“下一页游标未向前推进”
