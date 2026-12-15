package org.olf.erm.usage.harvester.errorhandling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.util.stream.Stream;
import org.folio.rest.jaxrs.model.CounterExceptionOptions;
import org.folio.rest.jaxrs.model.ErrorHandling;
import org.folio.rest.jaxrs.model.UsageDataProvider;
import org.folio.rest.jaxrs.model.WaitOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ErrorHandlingResolverTest {

  private static final UsageDataProvider PROVIDER = new UsageDataProvider();

  @ParameterizedTest
  @MethodSource("tenantsWithoutOptions")
  void testEveryOptionIsSet(ErrorHandling tenant) {
    final var resolved = ErrorHandlingResolver.resolve(PROVIDER, tenant);

    assertThat(resolved).hasNoNullFieldsOrPropertiesExcept("id");
    assertThat(resolved.getId()).isNull();
    assertThat(resolved.getCounterExceptionOptions()).hasNoNullFieldsOrProperties();
  }

  @ParameterizedTest
  @MethodSource("tenantsWithAndWithoutCounterExceptionOptions")
  void testCounterExceptionOptionsAreTheDefaultsWhateverTheTenantStored(ErrorHandling tenant) {
    assertThat(ErrorHandlingResolver.resolve(PROVIDER, tenant).getCounterExceptionOptions())
        .usingRecursiveComparison()
        .isEqualTo(ErrorHandlingDefaults.counterExceptionOptions());
  }

  private static Stream<Arguments> tenantsWithoutOptions() {
    return Stream.of(
        arguments(named("nothing stored", new ErrorHandling())),
        arguments(named("stored, with its id", new ErrorHandling().withId("stored-id"))));
  }

  private static Stream<Arguments> tenantsWithAndWithoutCounterExceptionOptions() {
    return Stream.of(
        arguments(
            named(
                "1000 and 1011 stored",
                new ErrorHandling()
                    .withCounterExceptionOptions(
                        new CounterExceptionOptions()
                            .withCode1000(new WaitOption().withWaitMinutes(5))
                            .withCode1011(new WaitOption().withWaitMinutes(7))))),
        arguments(named("nothing stored", new ErrorHandling())));
  }

  @Test
  void testMaxFailedAttemptsOfTheTenant() {
    assertThat(
            ErrorHandlingResolver.resolve(PROVIDER, new ErrorHandling().withMaxFailedAttempts(7))
                .getMaxFailedAttempts())
        .isEqualTo(7);
  }

  @Test
  void testMaxFailedAttemptsDefaultIfNotSet() {
    assertThat(ErrorHandlingResolver.resolve(PROVIDER, new ErrorHandling()).getMaxFailedAttempts())
        .isEqualTo(ErrorHandlingDefaults.MAX_FAILED_ATTEMPTS);
  }

  @Test
  void testReturnsNewInstance() {
    final var tenant = new ErrorHandling();
    ErrorHandlingResolver.resolve(PROVIDER, tenant)
        .getCounterExceptionOptions()
        .getCode1000()
        .setWaitMinutes(1);

    assertThat(
            ErrorHandlingResolver.resolve(PROVIDER, tenant)
                .getCounterExceptionOptions()
                .getCode1000()
                .getWaitMinutes())
        .isEqualTo(ErrorHandlingDefaults.CODE_1000_WAIT_MINUTES);
  }
}
