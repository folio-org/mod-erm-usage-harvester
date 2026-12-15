package org.olf.erm.usage.harvester.errorhandling;

import java.util.Objects;
import org.folio.rest.jaxrs.model.ErrorHandling;
import org.folio.rest.jaxrs.model.UsageDataProvider;

/**
 * Resolves the effective error handling settings a provider's harvest run gets: every option is
 * set. {@code maxFailedAttempts} is the tenant's value, or else its default. For the options per
 * COUNTER exception code, this is the only place that changes as the settings are rolled out.
 */
public final class ErrorHandlingResolver {

  /**
   * @param provider the provider the settings are for
   * @param errorHandlingSettingsForTenant the tenant's stored error handling settings
   * @return a new instance with every option set; the {@code id} of the stored record is not set
   */
  @SuppressWarnings("unused")
  public static ErrorHandling resolve(
      final UsageDataProvider provider, final ErrorHandling errorHandlingSettingsForTenant) {
    final var maxFailedAttempts =
        Objects.requireNonNullElse(
            errorHandlingSettingsForTenant.getMaxFailedAttempts(),
            ErrorHandlingDefaults.MAX_FAILED_ATTEMPTS);
    // Once those settings are stored, they could be retrieved here, since right now we just use the
    // defaults.
    final var counterExceptionOptions = ErrorHandlingDefaults.counterExceptionOptions();

    return new ErrorHandling()
        .withMaxFailedAttempts(maxFailedAttempts)
        .withCounterExceptionOptions(counterExceptionOptions);
  }

  private ErrorHandlingResolver() {}
}
