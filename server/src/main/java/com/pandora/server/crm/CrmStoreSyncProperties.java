package com.pandora.server.crm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "pandora.crm.store-sync")
public class CrmStoreSyncProperties {
    private boolean enabled = false;
    private String cron = "0 */5 * * * *";
    private String endpoint = "";
    private String source = "mall";
    private String token = "";
    private int pageSize = 200;
    private int maxPages = 100;
    private long overlapSeconds = 60;
    private long timeoutSeconds = 10;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getCron() { return cron; }
    public void setCron(String cron) { this.cron = cron; }
    public String getEndpoint() { return endpoint; }
    public void setEndpoint(String endpoint) { this.endpoint = endpoint; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }
    public int getPageSize() { return pageSize; }
    public void setPageSize(int pageSize) { this.pageSize = pageSize; }
    public int getMaxPages() { return maxPages; }
    public void setMaxPages(int maxPages) { this.maxPages = maxPages; }
    public long getOverlapSeconds() { return overlapSeconds; }
    public void setOverlapSeconds(long overlapSeconds) { this.overlapSeconds = overlapSeconds; }
    public long getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(long timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
}
