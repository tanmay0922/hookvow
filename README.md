# hookvow

Send reliable webhooks from the app you already have, using the Postgres database you already have.

Your data and its webhook are saved in **one transaction**. A crash cannot leave a payment without its webhook, and a
payment that rolls back never sends one. There is no separate service, Kafka or Redis to run.

**Status: 0.1 development version, not released.**

## See it work

```
./run.sh demo
```

Open http://localhost:8080, take some payments, switch the customer's server off, and watch what happens.
Works on Mac and Linux. The top of `run.sh` says what to install first.

## Spring Boot

```xml
<dependency>
  <groupId>io.github.tanmay0922</groupId>
  <artifactId>hookvow-spring-boot-starter</artifactId>
  <version>0.1.0-SNAPSHOT</version> <!-- build it first with: mvn install -DskipTests -->
</dependency>
```

```yaml
hookvow:
  encryption-key: ${HOOKVOW_KEY}   # openssl rand -base64 32
```

```java
@Transactional
public void markPaid(Payment payment) {
    payments.save(payment);
    webhooks.publish(payment.merchantId(), "payment.succeeded", toJson(payment));   // WebhookPublisher
}
```

Register a customer's URL with the `Webhooks` bean:

```java
Endpoint endpoint = webhooks.registerEndpoint("merchant-7", URI.create("https://store.example/hooks"), Set.of());
// show endpoint.secret() to the customer once
```

The admin page stays off until you say who may open it. It then lives at `/hookvow-admin/`:

```java
@Bean
WebhookAdminAccess webhookAdminAccess() {
    return request -> request.isUserInRole("ADMIN");
}
```

It works with JdbcTemplate and with JPA/Hibernate, as long as they use the same `DataSource`. That is Spring Boot's default.

## Plain Java

```java
var webhooks   = new Webhooks(dataSource, cipher, UrlPolicy.publicHttpsOnly());
var dispatcher = new Dispatcher(dataSource, cipher, UrlPolicy.publicHttpsOnly(), Dispatcher.Options.defaults());
dispatcher.start();                                   // one per copy of the app; close() on shutdown
webhooks.publish(connection, "merchant-7", "payment.succeeded", json, "payment-42");   // on your transaction
```

## What receivers get

A POST in the [Standard Webhooks](https://www.standardwebhooks.com) format, so they can check it with an existing library.
Delivery is **at least once**: receivers must skip any `webhook-id` they have already handled. Order is not guaranteed.

## What happens when things go wrong

| Problem | What the library does |
| --- | --- |
| Your app crashes while sending | Another copy takes over when the claim expires, after 60 seconds by default |
| The customer's server is down | 10 attempts over about 75 hours, then `dead` until someone resends it |
| It replies 429 or 503 with `Retry-After` | Waits at least that long, up to 24 hours |
| It replies 410 | Disables the endpoint |
| It never answers | Gives up after 15 seconds. Other endpoints are not held up |
| Its address turns out to be internal | Never connects |
| A secret has to change | Both secrets sign for as long as you choose |

## Measured

28 Dec 2026. Eight runs on a 2-core Linux machine and three each on GitHub's Linux and Mac machines. The app, Postgres and
the receiver shared each machine.

| Test | Result |
| --- | --- |
| Kill one of two copies during 10,000 events | 0 lost in 14 runs; 1 to 64 duplicates |
| Restart Postgres during 10,000 events | 0 lost, 0 duplicates in 14 runs |
| Chaos: 125 kills, 8 Postgres restarts, failing receivers, 1 in 5 payments rolled back | 58,243 committed, 0 lost. 14,657 rolled back, 0 sent |
| Another endpoint is stuck | Slowest of 40 deliveries to a healthy endpoint: 65 ms, up to 220 ms on GitHub's machines |

What it costs your own transaction, at 200 payments a second on the 2-core machine
(`./run.sh cost`, three rounds):

| | Median | 99% finish within |
| --- | --- | --- |
| Payment only | 0.62 to 0.73 ms | 1.2 to 2.4 ms |
| Payment and webhook | 0.96 to 1.03 ms | 1.9 to 3.8 ms |
| Same, while also sending | 0.88 to 0.97 ms | 4.7 to 13.1 ms |

## Limits

- Java 21 and Postgres only. Tested on Postgres 14 to 18 and Spring Boot 4.2.
- Sending shares your app's database and memory. For very high volumes, use a separate service.
- Each request opens a new connection, and outbound HTTP proxies are not supported.
- A failing endpoint is retried but not paused automatically.
- Payloads stay in your database, unencrypted, until clean-up (30 days by default).

## Similar projects

[Svix](https://github.com/svix/svix-webhooks) and [Hookdeck Outpost](https://github.com/hookdeck/outpost) are full webhook
services, and better choices if you do not use Java or send very large volumes.
[external-api-client](https://github.com/viren97/external-api-client) also publishes in your transaction, with Kafka as an option.

Apache License 2.0.
