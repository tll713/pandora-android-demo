package com.pandora.server.crm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.pandora.server.crm.CrmAccessService.Actor;
import static com.pandora.server.crm.CrmAccessService.invalid;
import static com.pandora.server.crm.CrmAccessService.missing;
import static com.pandora.server.crm.CrmData.Access;
import static com.pandora.server.crm.CrmData.SyncApplyResult;
import static com.pandora.server.crm.CrmOperationsService.newId;
import static com.pandora.server.crm.CrmStoreSyncClient.Cursor;
import static com.pandora.server.crm.CrmStoreSyncClient.Item;
import static com.pandora.server.crm.CrmStoreSyncClient.ItemKind;
import static com.pandora.server.crm.CrmStoreSyncClient.Page;

@Service
public class CrmStoreSyncService {
    private static final Actor SYSTEM_ACTOR = new Actor("store-sync", new Access(true, false, Set.of()));

    private final JdbcClient db;
    private final CrmStoreSyncClient client;
    private final CrmStoreService store;
    private final CrmStoreSyncProperties properties;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final AtomicBoolean running = new AtomicBoolean();

    public CrmStoreSyncService(JdbcClient db, CrmStoreSyncClient client, CrmStoreService store,
                               CrmStoreSyncProperties properties, ObjectMapper json, TransactionTemplate transactions) {
        this.db = db;
        this.client = client;
        this.store = store;
        this.properties = properties;
        this.json = json;
        this.transactions = transactions;
    }

    public record SyncCursor(String source, Cursor cursor, OffsetDateTime savedAt) {}
    public record SyncBatch(String id, String source, String status, String trigger, boolean staged,
                            int pages, int itemCount, int appliedCount, int skippedCount, String error,
                            Cursor startCursor, Cursor targetCursor,
                            OffsetDateTime startedAt, OffsetDateTime finishedAt) {}
    public record SyncItem(String kind, String externalId, OffsetDateTime updatedAt,
                           long version, String status, String error) {}
    public record SyncStatus(boolean enabled, boolean endpointConfigured, boolean running,
                             SyncCursor cursor, List<SyncBatch> recentBatches) {}
    public record SyncBatchDetail(SyncBatch batch, List<SyncItem> items) {}

    @Scheduled(cron = "${pandora.crm.store-sync.cron:0 */5 * * * *}", zone = "Asia/Shanghai")
    public void scheduled() {
        if (properties.isEnabled()) run("SCHEDULED", null);
    }

    public SyncBatch syncNow(Actor actor) {
        actor.require(CrmData.Permission.MALL_IMPORT);
        return run("MANUAL", null);
    }

    public SyncBatch retry(Actor actor, String batchId) {
        actor.require(CrmData.Permission.MALL_IMPORT);
        return run("RETRY", batchId);
    }

    public SyncStatus status(Actor actor) {
        if (!actor.managementRead() && !actor.hasPermission(CrmData.Permission.MALL_IMPORT)) {
            throw CrmAccessService.forbidden();
        }
        String source = store.sourceName(properties.getSource());
        List<SyncBatch> batches = db.sql("SELECT * FROM crm_store_sync_batches ORDER BY started_at DESC LIMIT 20")
                .query(this::mapBatch).list();
        return new SyncStatus(properties.isEnabled(), !properties.getEndpoint().isBlank(), running.get(),
                cursor(source, false), batches);
    }

    public SyncBatchDetail detail(Actor actor, String batchId) {
        if (!actor.managementRead() && !actor.hasPermission(CrmData.Permission.MALL_IMPORT)) {
            throw CrmAccessService.forbidden();
        }
        List<SyncItem> items = db.sql("""
                SELECT item_kind,external_id,external_updated_at,external_version,status,error
                FROM crm_store_sync_items WHERE batch_id=?
                ORDER BY CASE item_kind WHEN 'MEMBER' THEN 0 ELSE 1 END,external_updated_at,external_id
                """).param(batchId).query((rs, rowNum) -> new SyncItem(rs.getString(1), rs.getString(2),
                OffsetDateTime.parse(rs.getString(3)), rs.getLong(4), rs.getString(5), rs.getString(6))).list();
        return new SyncBatchDetail(findBatch(batchId), items);
    }

    private SyncBatch run(String trigger, String batchId) {
        if (!running.compareAndSet(false, true)) {
            if ("SCHEDULED".equals(trigger)) return null;
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已有商城同步批次正在运行");
        }
        try {
            if (batchId != null) {
                SyncBatch existing = findBatch(batchId);
                if (!"FAILED".equals(existing.status())) throw invalid("仅失败的商城同步批次可以重试");
                if (existing.staged()) return apply(batchId);
                if (!existing.source().equals(store.sourceName(properties.getSource()))) {
                    throw invalid("当前商城来源与待重试批次不同，请恢复原来源设置后重试");
                }
                prepareFetchRetry(batchId);
                Cursor resume = existing.targetCursor() != null ? existing.targetCursor() : existing.startCursor();
                return poll(batchId, resume);
            }
            String source = store.sourceName(properties.getSource());
            Cursor start = cursor(source, false).cursor();
            String id = createBatch(source, trigger, start);
            return poll(id, start);
        } finally {
            running.set(false);
        }
    }

    private String createBatch(String source, String trigger, Cursor start) {
        String id = newId();
        transactions.executeWithoutResult(ignored -> db.sql("""
                INSERT INTO crm_store_sync_batches
                (id,source_name,status,trigger_name,start_updated_at,start_external_id,started_at)
                VALUES (?,?,'FETCHING',?,?,?,?)
                """).params(id, source, trigger, timestamp(start), start == null ? "" : start.externalId(),
                timestamp(now())).update());
        return id;
    }

    private void prepareFetchRetry(String batchId) {
        transactions.executeWithoutResult(ignored -> {
            db.sql("UPDATE crm_store_sync_batches SET status='FETCHING',error=NULL,finished_at=NULL WHERE id=?")
                    .param(batchId).update();
            db.sql("UPDATE crm_store_sync_items SET status='PENDING',error=NULL WHERE batch_id=?")
                    .param(batchId).update();
        });
    }

    private SyncBatch poll(String batchId, Cursor initialCursor) {
        try {
            Cursor cursor = initialCursor;
            for (int fetched = 0; ; fetched++) {
                if (fetched >= properties.getMaxPages()) throw invalid("商城同步超过单批最大页数，请重试继续拉取");
                Page page = client.fetch(cursor, fetched == 0);
                if (page == null || page.items() == null) throw new IOException("商城同步接口未返回有效分页数据");
                Cursor next = page.cursor() != null ? page.cursor() : cursor;
                if (page.hasMore() && (next == null || cursor != null && compare(next, cursor) <= 0))
                    throw new IOException("商城同步接口的下一页游标未向前推进");
                stagePage(batchId, page.items(), next);
                if (!page.hasMore()) {
                    transactions.executeWithoutResult(ignored -> db.sql(
                            "UPDATE crm_store_sync_batches SET staged=TRUE,status='STAGED' WHERE id=?")
                            .param(batchId).update());
                    return apply(batchId);
                }
                cursor = next;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail(batchId, e);
        } catch (Exception e) {
            return fail(batchId, e);
        }
    }

    private void stagePage(String batchId, List<Item> items, Cursor target) {
        transactions.executeWithoutResult(ignored -> {
            for (Item item : items) {
                validate(item);
                StagedVersion existing = db.sql("""
                        SELECT external_updated_at,external_version FROM crm_store_sync_items
                        WHERE batch_id=? AND item_kind=? AND external_id=? FOR UPDATE
                        """).params(batchId, item.kind().name(), item.externalId())
                        .query((rs, rowNum) -> new StagedVersion(OffsetDateTime.parse(rs.getString(1)), rs.getLong(2)))
                        .optional().orElse(null);
                String payload = payload(item);
                if (existing == null) {
                    db.sql("""
                            INSERT INTO crm_store_sync_items
                            (batch_id,item_kind,external_id,external_updated_at,external_version,payload,status)
                            VALUES (?,?,?,?,?,?,'PENDING')
                            """).params(batchId, item.kind().name(), item.externalId(), timestamp(item.updatedAt()),
                            item.version(), payload).update();
                } else if (item.version() > existing.version()
                        || item.version() == existing.version() && item.updatedAt().isAfter(existing.updatedAt())) {
                    db.sql("""
                            UPDATE crm_store_sync_items
                            SET external_updated_at=?,external_version=?,payload=?,status='PENDING',error=NULL
                            WHERE batch_id=? AND item_kind=? AND external_id=?
                            """).params(timestamp(item.updatedAt()), item.version(), payload,
                            batchId, item.kind().name(), item.externalId()).update();
                }
            }
            int pages = findBatch(batchId).pages() + 1;
            int itemCount = db.sql("SELECT COUNT(*) FROM crm_store_sync_items WHERE batch_id=?")
                    .param(batchId).query(Integer.class).single();
            db.sql("""
                    UPDATE crm_store_sync_batches SET pages=?,item_count=?,target_updated_at=?,target_external_id=?
                    WHERE id=?
                    """).params(pages, itemCount, timestamp(target), target == null ? "" : target.externalId(), batchId).update();
        });
    }

    private SyncBatch apply(String batchId) {
        try {
            transactions.executeWithoutResult(ignored -> {
                db.sql("UPDATE crm_store_sync_batches SET status='RUNNING',error=NULL,finished_at=NULL WHERE id=?")
                        .param(batchId).update();
                db.sql("UPDATE crm_store_sync_items SET status='PENDING',error=NULL WHERE batch_id=?")
                        .param(batchId).update();
            });
            SyncBatch batch = findBatch(batchId);
            transactions.executeWithoutResult(ignored -> {
                List<Item> items = readItems(batchId);
                SyncApplyResult result = store.applySynced(SYSTEM_ACTOR, batchId, batch.source(), items);
                if (batch.targetCursor() != null) advanceCursor(batch.source(), batch.targetCursor());
                int applied = result.imported().membersCreated() + result.imported().membersUpdated()
                        + result.imported().ordersCreated() + result.imported().ordersUpdated();
                db.sql("""
                        UPDATE crm_store_sync_batches
                        SET status='SUCCEEDED',applied_count=?,skipped_count=?,error=NULL,finished_at=? WHERE id=?
                        """).params(applied, result.skipped(), timestamp(now()), batchId).update();
            });
        } catch (Exception e) {
            return fail(batchId, e);
        }
        return findBatch(batchId);
    }

    private List<Item> readItems(String batchId) {
        return db.sql("""
                SELECT item_kind,external_id,external_updated_at,external_version,payload
                FROM crm_store_sync_items WHERE batch_id=?
                ORDER BY CASE item_kind WHEN 'MEMBER' THEN 0 ELSE 1 END,external_updated_at,external_id
                """).param(batchId).query(this::mapItem).list();
    }

    private Item mapItem(ResultSet rs, int rowNum) throws SQLException {
        try {
            return new Item(ItemKind.valueOf(rs.getString(1)), rs.getString(2),
                    OffsetDateTime.parse(rs.getString(3)), rs.getLong(4), json.readTree(rs.getString(5)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("商城同步批次中的数据格式无效", e);
        }
    }

    private void advanceCursor(String source, Cursor target) {
        SyncCursor current = cursor(source, true);
        if (current.cursor() != null && compare(target, current.cursor()) <= 0) return;
        int changed = db.sql("""
                UPDATE crm_store_sync_cursor SET cursor_updated_at=?,cursor_external_id=?,saved_at=? WHERE source_name=?
                """).params(timestamp(target), target.externalId(), timestamp(now()), source).update();
        if (changed == 0) db.sql("""
                INSERT INTO crm_store_sync_cursor (source_name,cursor_updated_at,cursor_external_id,saved_at)
                VALUES (?,?,?,?)
                """).params(source, timestamp(target), target.externalId(), timestamp(now())).update();
    }

    private SyncBatch fail(String batchId, Exception error) {
        String message = message(error);
        transactions.executeWithoutResult(ignored -> {
            db.sql("UPDATE crm_store_sync_batches SET status='FAILED',error=?,finished_at=? WHERE id=?")
                    .params(message, timestamp(now()), batchId).update();
            db.sql("UPDATE crm_store_sync_items SET status='FAILED',error=? WHERE batch_id=? AND status='PENDING'")
                    .params(message, batchId).update();
        });
        return findBatch(batchId);
    }

    private SyncCursor cursor(String source, boolean lock) {
        return db.sql("SELECT cursor_updated_at,cursor_external_id,saved_at FROM crm_store_sync_cursor WHERE source_name=?"
                        + (lock ? " FOR UPDATE" : ""))
                .param(source).query((rs, rowNum) -> new SyncCursor(source,
                        cursor(rs.getString(1), rs.getString(2)), OffsetDateTime.parse(rs.getString(3))))
                .optional().orElse(new SyncCursor(source, null, null));
    }

    private SyncBatch findBatch(String id) {
        return db.sql("SELECT * FROM crm_store_sync_batches WHERE id=?").param(id)
                .query(this::mapBatch).optional().orElseThrow(() -> missing("商城同步批次"));
    }

    private SyncBatch mapBatch(ResultSet rs, int rowNum) throws SQLException {
        return new SyncBatch(rs.getString("id"), rs.getString("source_name"), rs.getString("status"),
                rs.getString("trigger_name"), rs.getBoolean("staged"), rs.getInt("pages"), rs.getInt("item_count"),
                rs.getInt("applied_count"), rs.getInt("skipped_count"), rs.getString("error"),
                cursor(rs.getString("start_updated_at"), rs.getString("start_external_id")),
                cursor(rs.getString("target_updated_at"), rs.getString("target_external_id")),
                OffsetDateTime.parse(rs.getString("started_at")),
                rs.getString("finished_at") == null ? null : OffsetDateTime.parse(rs.getString("finished_at")));
    }

    private void validate(Item item) {
        if (item == null || item.kind() == null || item.externalId() == null || item.externalId().isBlank()
                || item.externalId().length() > 100 || item.updatedAt() == null || item.version() < 0
                || item.payload() == null || !item.payload().isObject())
            throw invalid("商城同步明细缺少有效的类型、编号、时间、版本或内容");
    }

    private String payload(Item item) {
        try {
            return json.writeValueAsString(item.payload());
        } catch (JsonProcessingException e) {
            throw invalid("商城同步明细内容无法保存");
        }
    }

    private static Cursor cursor(String updatedAt, String externalId) {
        return updatedAt == null ? null : new Cursor(OffsetDateTime.parse(updatedAt), externalId);
    }

    private static String timestamp(Cursor cursor) {
        return cursor == null ? null : timestamp(cursor.updatedAt());
    }

    private static String timestamp(OffsetDateTime value) {
        return value == null ? null : value.toString();
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    private static int compare(Cursor first, Cursor second) {
        int time = first.updatedAt().compareTo(second.updatedAt());
        return time != 0 ? time : first.externalId().compareTo(second.externalId());
    }

    private static String message(Exception error) {
        String message = error instanceof ResponseStatusException status ? status.getReason() : error.getMessage();
        if (message == null || message.isBlank()) message = error.getClass().getSimpleName();
        return message.length() <= 1000 ? message : message.substring(0, 1000);
    }

    private record StagedVersion(OffsetDateTime updatedAt, long version) {}
}
