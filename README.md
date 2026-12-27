# Webhooks for Java apps (name to be decided)

Send reliable webhooks from an app you already have, using the Postgres database you already have.
Your data and its webhook are saved in one transaction, so a crash cannot leave a payment without its webhook.

**Status: early core, not released.** The Spring Boot starter is not written yet.

## Use

```java
var cipher   = new SecretCipher(key32Bytes);          // keep the key outside the database
var webhooks = new Webhooks(dataSource, cipher, UrlPolicy.publicHttpsOnly());
webhooks.createSchema();

Endpoint endpoint = webhooks.registerEndpoint("merchant-7", URI.create("https://store.example/hooks"), Set.of());
// show endpoint.secret() to the customer once

try (Connection tx = dataSource.getConnection()) {
    tx.setAutoCommit(false);
    savePayment(tx, payment);
    webhooks.publish(tx, "merchant-7", "payment.succeeded", paymentJson, "payment-" + payment.id());
    tx.commit();
}

var dispatcher = new Dispatcher(dataSource, cipher, UrlPolicy.publicHttpsOnly(), Dispatcher.Options.defaults());
dispatcher.start();   // one per copy of the app; close() on shutdown
```

## What receivers get

A POST in the [Standard Webhooks](https://www.standardwebhooks.com) format: `webhook-id`, `webhook-timestamp`
and `webhook-signature` headers, and a body of `{"type", "timestamp", "data"}`.

Delivery is **at least once**. Receivers must skip any `webhook-id` they have already handled.

## Tests

`./run-tests.sh` starts a throwaway Postgres and runs everything. The crash tests use real processes and SIGKILL.

| Test | Result on 28 Dec 2026, 2-core Linux machine |
| --- | --- |
| Kill one of two copies during 10,000 events | 0 lost in 3 runs; 1, 52 and 56 duplicates |
| Restart Postgres during 10,000 events | 0 lost, 0 duplicates in 3 runs |
| Kill after the receiver has the event | Sent again with the same `webhook-id` |
| A neighbour endpoint is stuck | Slowest of 40 deliveries to the healthy endpoint: 64 ms |

## Not done yet

- **Address check has a gap.** Internal addresses are blocked at registration and just before sending, but not on
  the connection itself. A name that changes its address in between could still get through.
- No secret changeover, clean-up of old rows, replay, admin page or endpoint updates.
- No ordering guarantee.
- The cost to the host app has not been measured.
