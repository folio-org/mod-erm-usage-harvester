package org.olf.erm.usage.harvester.periodic;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.Json;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.folio.rest.jaxrs.model.UsageDataProvider;

/**
 * Answers the Okapi requests of a {@link HarvestProviderJob} run for one provider: it returns the
 * provider, accepts its harvesting date, finds no stored reports and stores every uploaded one.
 * Records each request as {@code "<method> <path>"}.
 */
final class FakeOkapi {

  private static final String COUNTER_REPORTS = "/counter-reports";

  private final UsageDataProvider provider;
  private final List<String> requests = new CopyOnWriteArrayList<>();
  private volatile boolean failCounterReports;
  private HttpServer server;

  private FakeOkapi(final UsageDataProvider provider) {
    this.provider = provider;
  }

  /**
   * @return a started fake for the provider, closed with its Vert.x instance
   */
  static FakeOkapi start(final Vertx vertx, final UsageDataProvider provider) {
    final var okapi = new FakeOkapi(provider);
    okapi.server = vertx.createHttpServer().requestHandler(okapi::handle).listen(0).await();
    return okapi;
  }

  String url() {
    return "http://localhost:" + server.actualPort();
  }

  /** Makes every request for counter reports fail, so uploads fail. */
  void failCounterReports() {
    failCounterReports = true;
  }

  List<String> requests() {
    return List.copyOf(requests);
  }

  private void handle(final HttpServerRequest request) {
    final var path = request.path();
    requests.add(request.method() + " " + path);
    final var response = request.response();
    request
        .body()
        .onComplete(
            ar -> {
              if (path.equals("/usage-data-providers/" + provider.getId())) {
                switch (request.method().name()) {
                  case "GET" ->
                      response
                          .putHeader("Content-Type", "application/json")
                          .end(Json.encode(provider));
                  case "PUT" -> response.setStatusCode(204).end();
                  default -> response.setStatusCode(405).end();
                }
              } else if (path.startsWith(COUNTER_REPORTS)) {
                if (failCounterReports) {
                  response.setStatusCode(500).end("counter reports unavailable");
                } else if (request.method().name().equals("GET")) {
                  response
                      .putHeader("Content-Type", "application/json")
                      .end("{\"counterReports\":[],\"totalRecords\":0}");
                } else {
                  response
                      .setStatusCode(201)
                      .putHeader("Content-Type", "application/json")
                      .end("{}");
                }
              } else {
                response.setStatusCode(404).end();
              }
            });
  }
}
