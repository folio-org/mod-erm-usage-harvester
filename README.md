# mod-erm-usage-harvester

Copyright (C) 2018-2024 The Open Library Foundation

This software is distributed under the terms of the Apache License, Version 2.0. See the
file "[LICENSE](LICENSE)" for more information.

![Development funded by European Regional Development Fund (EFRE)](assets/EFRE_2015_quer_RGB_klein.jpg)

## Introduction

Module for harvesting counter reports.

## Requirements

* The module needs to know about the Okapi URL ([see here](#setting-the-okapi-url)).
* Environment variables for database connectivity need to be
  provided ([see here](https://github.com/folio-org/raml-module-builder#environment-variables)).

## Installation

```
$ git clone ...
$ cd mod-erm-usage-harvester
$ mvn clean install
```

### Run plain jar

```
$ env OKAPI_URL=http://127.0.0.1:9130 java -jar \
  mod-erm-usage-harvester-bundle/target/mod-erm-usage-harvester-bundle-fat.jar
```

### Run via Docker

#### Build docker image

```
$ docker build -t mod-erm-usage-harvester .
```

#### Run docker image

```
$ docker run -e OKAPI_URL=http://127.0.0.1:9130 -p 8081:8081 mod-erm-usage-harvester
```

## Configuration

### Listening port

The default listening port is `8081` and can be set by using `-Dhttp.port` parameter when running
the jar file or using the `-p` flag when using `docker run`.

### Setting the Okapi URL

Use the environment variable named `OKAPI_URL` to provide the URL to Okapi.

### Proxy configuration

Proxy settings are configured via JVM system properties if you are running the plain jar.

* `http.proxyHost`, `http.proxyPort`, `https.proxyHost`, `https.proxyPort`, `http.nonProxyHosts`

And via environment variables if you are running the Docker container.

* `HTTP_PROXY`, `HTTPS_PROXY`, `NO_PROXY`  
  These get translated into JVM system properties by
  the [base image](https://github.com/folio-org/folio-tools/tree/master/folio-java-docker/openjdk17).

### Quartz scheduler

Quartz configuration is located
in [quartz.properties](mod-erm-usage-harvester-bundle/src/main/resources/org/quartz/quartz.properties)
. If you wish to use another file, you must define the system property `org.quartz.properties` to
point to the file you want. You can also set individual quartz properties using system properties (
e.g. `-Dorg.quartz.threadPool.threadCount=8`). The `org.quartz.threadPool.threadCount` 
property controls how many providers are harvested concurrently.

### Hazelcast

The default Quartz configuration uses the `HazelcastJobStore` for clustering which relies on 
Hazelcast. By default the [standard configuration](https://github.com/hazelcast/hazelcast/blob/master/hazelcast/src/main/resources/hazelcast-default.xml)
shipped with hazelcast is used. You can supply your own XML or YAML configuration through the 
`hazelcast.config` system property or just put it into the working directory. If you're using 
clustering, make sure that member discovery is working by inspecting the logs. You might want to 
tailor the Hazelcast configuration to suit your particular deployment environment. You can read
about Hazelcast discovery mechanisms [here](https://docs.hazelcast.com/hazelcast/5.3/clusters/discovery-mechanisms).

## Periodic harvesting

Periodic harvesting uses a system user that is automatically created and managed by the platform on
Eureka deployments. The system user is granted the `ermusageharvester.start-all.get` permission as
defined in the module descriptor's `metadata.user` section.

Periodic harvesting is set up through the `erm-usage-harvester/periodic` API. Configuration is done
for each tenant separately by using the `X-Okapi-Tenant` header.
See [PeriodicConfig](ramls/schemas/periodicConfig.json)
and [periodic.raml](ramls/periodic.raml).

Example:

```
curl --request POST \
  --url http://localhost:9130/erm-usage-harvester/periodic \
  --header 'content-type: application/json' \
  --header 'x-okapi-tenant: diku' \
  --data '{
  "startAt": "2019-01-01T08:00:00.000+0000",
  "periodicInterval": "daily"
}'
```

This request will create a schedule which triggers harvesting for tenant `diku` each day at 8am UTC
starting on `2019-01-01`.

__Note:__ Using `"periodicInterval: "monthly"`  and `startAt` with days > 28 will result in a _'last
day of month'_ schedule.

Example 2:

```json
{
  "startAt": "2019-01-29T08:00:00.000+0000",
  "periodicInterval": "monthly"
}
```

This configuration will trigger harvesting every last day of month at 8am UTC starting
on `2019-01-31`
followed by `2019-02-28`, `2019-03-31`, `2019-04-30`, ... .

## Delayed retries

An error handling strategy can answer a failed fetch with `RetryLater` (see
[ErrorHandlingResult](mod-erm-usage-harvester-spi/src/main/java/org/olf/erm/usage/harvester/endpoints/ErrorHandlingResult.java)),
e.g. when a provider asks to try again later. The default strategy doesn't do this yet.

* The run doesn't wait for the retry. It parks the items and, when it has ended, hands all of them
  to one Quartz job `retry::<providerId>` in the tenant's group. The job fires once, when the last
  of the items is due, so no item is retried before it is due.
* When it fires, it starts a _retry run_ of the provider, which fetches only those items. If the
  provider is busy then (a run is in progress or pending), the items are dropped: that run fetches
  their months anyway. A retry run is recorded in the job history like any other run of the
  provider. Retries aren't counted as failed attempts until the strategy gives up.
* Each item carries a retry count, which the strategy gets with every error (`Attempts`). It is
  separate from the throttle count for "too many requests", which starts at 0 in every run.
* A regular run (`/start`, `/start/{id}` or periodic harvesting) always takes precedence: it
  deletes the provider's waiting retry job (its months are in the regular run's fetch list anyway),
  and a retry run in progress cancels itself within a few seconds. Its job is recorded as failed
  with "Cancelled: a regular harvest was requested", and the regular run follows. Waiting retries
  and retry runs never block a harvest of the tenant.
* Disabling a tenant deletes its retry jobs. Deleting the periodic configuration keeps them.

Retry jobs are stored in the Quartz job store, i.e. in Hazelcast with the default configuration.
They survive the restart of a single module instance as long as other members of the cluster are
up, but are lost if the whole cluster is restarted. Lost retries aren't counted: the next regular
run fetches their months again.

## ServiceEndpoint implementations

The [ServiceEndpoint](mod-erm-usage-harvester-spi/src/main/java/org/olf/erm/usage/harvester/endpoints/ServiceEndpoint.java)
implementation defines how reports are fetched for a provider. To provide additional implementations
you will need to implement the
[ServiceEndpointProvider](mod-erm-usage-harvester-spi/src/main/java/org/olf/erm/usage/harvester/endpoints/ServiceEndpointProvider.java)
interface and make it available on the classpath.

So far 2 implementations are provided:

* `mod-erm-usage-harvester-cs50`
  – [Counter Sushi 5.0 API](https://app.swaggerhub.com/apis/COUNTER/counter-sushi_5_0_api/1.0.0)
* `mod-erm-usage-harvester-cs51`
  – [COUNTER Release 5.1.0.1](https://cop5.countermetrics.org/en/5.1.0.1/)

Implementations available at runtime can be listed at `/erm-usage-harvester/impl`.

```
{
  "implementations": [
    {
      "name": "Counter 5.0",
      "description": "Implementation for Counter/Sushi 5",
      "type": "cs50",
      "reportRelease": "5",
      "supportedReports": ["DR", "IR", "PR", "TR"]
    },
    {
      "name": "Counter 5.1",
      "description": "Implementation for Counter/Sushi 5.1",
      "type": "cs51",
      "isDefault": true,
      "reportRelease": "5.1",
      "supportedReports": ["DR", "IR", "PR", "TR"]
    }
  ]
}
```

### mod-erm-usage-harvester-cs50

#### Request parameters

To enable the creation of standard views, master reports are retrieved with the following additional parameters:

| Report | Attributes_To_Show                                                                     | Include_Parent_Details |
| ------ | -------------------------------------------------------------------------------------- | ---------------------- |
| DR     | Data_Type\|Access_Method                                                               |                        |
| IR     | Authors\|Publication_Date\|Article_Version\|Data_Type\|YOP\|Access_Type\|Access_Method | True                   |
| PR     | Data_Type\|Access_Method                                                               |                        |
| TR     | Data_Type\|Section_Type\|YOP\|Access_Type\|Access_Method                               |                        |

_Example:_  
`/reports/dr?requestor_id=xxx&customer_id=xxx&begin_date=2021-01&end_date=2021-12&attributes_to_show=Data_Type|Access_Method`

#### Additional processing

Due to providers responding in various ways the provider response is intercepted and adjusted before processing.  
This is nescessary as some providers use `2xx` status codes to send sushi errors, but the generated client expects `2xx` codes to return counter reports and different codes to return sushi errors.  
So if reponses with status code `2xx` are received, it is checked whether the response data structure matches one of the 4 counter master reports (`TR`, `PR`, `DR` and `IR`). If it does match, no changes are made to the response. If it does not match, the response gets transformed into a `400 - Bad Request` response, preserving the original response body in cases listed below.

Some observations and how they are handled so far:

* Providers use `2xx` status codes to return sushi errors, not reports (gets routed and handled as `400` with original response body)
* Providers return sushi errors as array instead of object (array makes it into the response body)
* Providers return `"null"` instead of sushi error (returns a `InvalidReportException: null`)
* Providers return reports with a `Report_Header` that contains a `Exception` object instead of a `Exceptions` array (not handled, will be interpreted as report without `Exceptions`)

## Additional information

### Issue tracker

See project [MODEUSHARV](https://issues.folio.org/browse/MODEUSHARV)
at the [FOLIO issue tracker](https://dev.folio.org/guidelines/issue-tracker).

### Other documentation

Other [modules](https://dev.folio.org/source-code/#server-side) are described, with further FOLIO
Developer documentation at [dev.folio.org](https://dev.folio.org/)
