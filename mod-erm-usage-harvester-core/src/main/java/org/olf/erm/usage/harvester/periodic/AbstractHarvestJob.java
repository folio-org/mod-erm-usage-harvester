package org.olf.erm.usage.harvester.periodic;

import java.util.List;
import org.olf.erm.usage.harvester.FetchItem;
import org.olf.erm.usage.harvester.worker.FetchItemBatch;
import org.quartz.Job;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public abstract class AbstractHarvestJob implements Job {

  private static final Logger LOGGER = LoggerFactory.getLogger(AbstractHarvestJob.class);

  static final String DATAKEY_TENANT = "tenantId";
  static final String DATAKEY_JOB_ID = "jobId";
  static final String DATAKEY_PROVIDER_ID = "providerId";
  static final String DATAKEY_TIMESTAMP = "timestamp";
  static final String DATAKEY_RETRY_ITEMS = "retryItems";
  static final String DATAKEY_RETRY_COUNT = "retryCount";

  private String tenantId;
  private String providerId;
  private String retryItems;
  private int retryCount;

  public String getTenantId() {
    return tenantId;
  }

  public void setTenantId(String tenantId) {
    this.tenantId = tenantId;
  }

  public String getProviderId() {
    return providerId;
  }

  public void setProviderId(String providerId) {
    this.providerId = providerId;
  }

  public void setRetryItems(String retryItems) {
    this.retryItems = retryItems;
  }

  public void setRetryCount(int retryCount) {
    this.retryCount = retryCount;
  }

  /**
   * @return {@code true} if this is a retry run, i.e. its trigger carries retry items
   */
  boolean isRetryRun() {
    return retryItems != null;
  }

  /**
   * @return the items to retry with their retry count, or empty items (start with the provider's
   *     fetch list) if the job carries none or they can't be decoded
   */
  FetchItemBatch getInitialItems() {
    if (retryItems == null) {
      return FetchItemBatch.empty();
    }

    List<FetchItem> initialItemsToPass;
    try {
      initialItemsToPass = RetryItemsCodec.decode(retryItems);
    } catch (IllegalArgumentException e) {
      LOGGER.error(
          "Tenant: {}, Provider: {}, dropping retry items that can't be decoded: {}",
          tenantId,
          providerId,
          retryItems,
          e);
      initialItemsToPass = List.of();
    }

    return FetchItemBatch.of(initialItemsToPass, retryCount);
  }
}
