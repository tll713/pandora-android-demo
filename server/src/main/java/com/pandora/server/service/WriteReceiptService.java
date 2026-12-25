package com.pandora.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.Supplier;

@Service
public class WriteReceiptService {
    private static final Duration RETENTION = Duration.ofDays(7);
    private final JdbcClient db;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Clock clock;

    public WriteReceiptService(JdbcClient db, TransactionTemplate transactions, ObjectMapper json) {
        this(db, transactions, json, Clock.system(ZoneId.of("Asia/Shanghai")));
    }

    @Autowired
    public WriteReceiptService(JdbcClient db, TransactionTemplate transactions, ObjectMapper json, Clock clock) {
        this.db = db;
        this.transactions = transactions;
        this.json = json;
        this.clock = clock;
    }

    public Map<String, Object> execute(String actor, String operation, String key, Map<String, ?> body,
                                      Supplier<Map<String, Object>> write) {
        if (key == null) return write.get();
        if (!key.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("提交标识格式不正确");
        String receiptKey = hash(actor + "\n" + operation + "\n" + key);
        String bodyHash;
        try {
            bodyHash = hash(json.writer(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(body));
        } catch (JsonProcessingException error) {
            throw new IllegalArgumentException("提交内容无法读取", error);
        }
        try {
            return transactions.execute(status -> {
                try {
                    db.sql("INSERT INTO write_receipts (receipt_key, body_hash, created_at) VALUES (?, ?, ?)")
                            .params(receiptKey, bodyHash, Timestamp.from(Instant.now(clock))).update();
                } catch (DuplicateKeyException existing) {
                    throw new ReceiptExists(existing);
                }
                Map<String, Object> result = write.get();
                String id = (String) result.get("id");
                db.sql("UPDATE write_receipts SET resource_id=? WHERE receipt_key=?").params(id, receiptKey).update();
                return result;
            });
        } catch (ReceiptExists existing) {
            return db.sql("SELECT body_hash, resource_id FROM write_receipts WHERE receipt_key=?")
                    .param(receiptKey).query((rs, row) -> {
                        if (!bodyHash.equals(rs.getString(1))) {
                            throw new ResponseStatusException(HttpStatus.CONFLICT, "同一次提交的内容已改变");
                        }
                        return Map.<String, Object>of("id", rs.getString(2));
                    }).single();
        }
    }

    public int clearByResourceId(String resourceId) {
        if (resourceId == null || resourceId.isBlank()) return 0;
        Long exists = db.sql("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE LOWER(TABLE_NAME) = 'write_receipts'")
                .query(Long.class).single();
        if (exists == null || exists == 0) return 0;
        return db.sql("DELETE FROM write_receipts WHERE resource_id = ?").param(resourceId).update();
    }

    @Scheduled(fixedDelay = 3600000)
    public int removeExpired() {
        return db.sql("DELETE FROM write_receipts WHERE created_at <= ?")
                .param(Timestamp.from(Instant.now(clock).minus(RETENTION))).update();
    }

    public static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static class ReceiptExists extends RuntimeException {
        ReceiptExists(DuplicateKeyException cause) { super(cause); }
    }
}
