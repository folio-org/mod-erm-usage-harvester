package org.olf.erm.usage.harvester.rest.impl;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.olf.erm.usage.harvester.TestUtil.ENTITLEMENTS_URL_PATTERN;
import static org.olf.erm.usage.harvester.TestUtil.shutdownSchedulers;
import static org.olf.erm.usage.harvester.periodic.SchedulingUtil.PERIODIC_JOB_KEY;

import com.github.tomakehurst.wiremock.junit.WireMockRule;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.unit.TestContext;
import io.vertx.ext.unit.junit.VertxUnitRunner;
import java.sql.Date;
import java.time.Duration;
import java.time.Instant;
import org.folio.rest.RestVerticle;
import org.folio.rest.jaxrs.model.PeriodicConfig;
import org.folio.rest.jaxrs.model.PeriodicConfig.PeriodicInterval;
import org.folio.rest.tools.utils.NetworkUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.olf.erm.usage.harvester.PostgresContainerRule;
import org.olf.erm.usage.harvester.periodic.PeriodicConfigPgUtil;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.TriggerKey;
import org.quartz.impl.StdSchedulerFactory;

@RunWith(VertxUnitRunner.class)
public class PostDeployImplIT {
  private static final String TENANT = "testtenant";
  private static final String TENANT2 = "tenant2";
  private static final Vertx vertx = Vertx.vertx();
  private static Scheduler scheduler;

  @ClassRule
  public static WireMockRule wireMockRule = new WireMockRule(wireMockConfig().dynamicPort());

  @ClassRule
  public static PostgresContainerRule pgRule = new PostgresContainerRule(vertx, TENANT, TENANT2);

  private static final DeploymentOptions options = new DeploymentOptions();

  @BeforeClass
  public static void beforeClass(TestContext context) throws SchedulerException {
    // start from a fresh default scheduler, whatever earlier ITs left behind
    shutdownSchedulers();
    scheduler = StdSchedulerFactory.getDefaultScheduler();

    int port = NetworkUtils.nextFreePort();
    options.setConfig(
        new JsonObject()
            .put("http.port", port)
            .put("okapiUrl", "http://localhost:" + wireMockRule.port())
            .put("testing", true));

    JsonArray entitlementsResponse = new JsonArray().add(TENANT).add(TENANT2);
    wireMockRule.stubFor(
        get(urlPathMatching(ENTITLEMENTS_URL_PATTERN))
            .willReturn(aResponse().withBody(entitlementsResponse.encodePrettily())));

    PeriodicConfig config =
        new PeriodicConfig()
            .withStartAt(Date.from(Instant.now().plusSeconds(3600)))
            .withPeriodicInterval(PeriodicInterval.MONTHLY);

    PeriodicConfigPgUtil.upsert(vertx.getOrCreateContext(), TENANT, config)
        .compose(s -> PeriodicConfigPgUtil.upsert(vertx.getOrCreateContext(), TENANT2, config))
        .onComplete(context.asyncAssertSuccess());
  }

  @AfterClass
  public static void afterClass() throws SchedulerException {
    shutdownSchedulers();
  }

  @Test
  public void testThatPostDeployImplIsSchedulingJobs() {
    options.getConfig().put("testing", false);
    vertx.deployVerticle(RestVerticle.class.getName(), options).await();

    // PostDeployImpl schedules the periodic jobs of both tenants after the deployment
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              assertThat(scheduler.checkExists(new JobKey(PERIODIC_JOB_KEY, TENANT))).isTrue();
              assertThat(scheduler.checkExists(new TriggerKey(PERIODIC_JOB_KEY, TENANT))).isTrue();
              assertThat(scheduler.checkExists(new JobKey(PERIODIC_JOB_KEY, TENANT2))).isTrue();
              assertThat(scheduler.checkExists(new TriggerKey(PERIODIC_JOB_KEY, TENANT2))).isTrue();
            });
  }
}
