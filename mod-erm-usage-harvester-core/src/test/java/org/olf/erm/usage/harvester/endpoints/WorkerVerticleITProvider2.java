package org.olf.erm.usage.harvester.endpoints;

/**
 * Each fetch takes 200 ms. Fetching 2018 as a whole fails with an invalid report, and so does
 * fetching 2018-03 alone.
 */
public class WorkerVerticleITProvider2 extends AbstractWorkerVerticleITHttpProvider {

  public WorkerVerticleITProvider2() {
    this("wvitp2", "Test Provider with errors");
  }

  protected WorkerVerticleITProvider2(final String serviceType, final String serviceDescription) {
    super(serviceType, serviceDescription, 200);
  }

  @Override
  protected FetchCheck newFetchCheck() {
    return (beginDate, endDate) -> {
      if (beginDate.equals("2018-01-01") && endDate.equals("2018-12-31")) {
        throw new InvalidReportException("Missing data for Month 2018-03");
      }
      if (beginDate.equals("2018-03-01") && endDate.equals("2018-03-31")) {
        throw new InvalidReportException("No data for Month 2018-03");
      }
    };
  }
}
