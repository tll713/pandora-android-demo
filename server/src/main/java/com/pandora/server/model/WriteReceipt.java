package com.pandora.server.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "write_receipts")
public class WriteReceipt {
    @Id
    @Column(name = "receipt_key", length = 64)
    private String receiptKey;

    @Column(name = "body_hash", nullable = false, length = 64)
    private String bodyHash;

    @Column(name = "resource_id", length = 60)
    private String resourceId;

    @Column(name = "created_at", nullable = false)
    private java.time.Instant createdAt = java.time.Instant.now();
}
