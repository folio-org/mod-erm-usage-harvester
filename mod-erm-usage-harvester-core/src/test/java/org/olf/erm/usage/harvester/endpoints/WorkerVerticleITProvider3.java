package org.olf.erm.usage.harvester.endpoints;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Like {@link WorkerVerticleITProvider2}, and the first two fetches of 2020-01 to 2020-04 of an
 * endpoint fail with too many requests.
 */
public class WorkerVerticleITProvider3 extends WorkerVerticleITProvider2 {

  public WorkerVerticleITProvider3() {
    super("wvitp3", "Test Provider with too many requests error");
  }

  @Override
  protected FetchCheck newFetchCheck() {
    final var tooManyRequests = new AtomicInteger();
    final var invalidReports = super.newFetchCheck();
    return (beginDate, endDate) -> {
      if (beginDate.equals("2020-01-01")
          && endDate.equals("2020-04-30")
          && tooManyRequests.incrementAndGet() <= 2) {
        throw new TooManyRequestsException();
      }
      invalidReports.check(beginDate, endDate);
    };
  }
}
