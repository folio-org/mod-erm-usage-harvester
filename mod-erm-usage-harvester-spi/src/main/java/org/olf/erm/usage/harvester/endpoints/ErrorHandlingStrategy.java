package org.olf.erm.usage.harvester.endpoints;

import org.olf.erm.usage.harvester.FetchItem;

/**
 * Decides how a failed download is handled. A {@link ServiceEndpoint} may ship its own, see {@link
 * ServiceEndpoint#getErrorHandlingStrategy(org.folio.rest.jaxrs.model.UsageDataProvider)};
 * otherwise the harvester uses its default.
 */
@FunctionalInterface
public interface ErrorHandlingStrategy {

  /**
   * Handles an error that occurred while downloading a report.
   *
   * @param fetchItem the fetch item to handle the error for
   * @param retryCount the number of retries already performed
   * @param t the {@link Throwable} to take care of
   * @return the error handling result
   */
  ErrorHandlingResult handleDownloadError(FetchItem fetchItem, int retryCount, Throwable t);
}
