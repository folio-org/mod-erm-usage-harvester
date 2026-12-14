package org.olf.erm.usage.harvester.periodic;

import org.olf.erm.usage.harvester.worker.FetchItemBatch;
import org.quartz.Job;

public abstract class AbstractHarvestJob implements Job {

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
   * @return {@code true} if this is a regular run, i.e. its trigger does not carry retry items
   */
  boolean isRegularRun() {
    return !isRetryRun();
  }

  /**
   * @return the items to retry with their retry count, or empty items (start with the provider's
   *     fetch list) if the job carries none
   * @throws IllegalArgumentException if the retry items can't be decoded (see {@link
   *     RetryItemsCodec#decode})
   */
  FetchItemBatch getInitialItems() {
    if (retryItems == null) {
      return FetchItemBatch.empty();
    }

    final var initialItemsToPass = RetryItemsCodec.decode(retryItems);
    return FetchItemBatch.of(initialItemsToPass, retryCount);
  }
}
