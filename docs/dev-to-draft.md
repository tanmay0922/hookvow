---
title: Your payment committed. Your webhook never left.
published: false
tags: java, springboot, postgres, webhooks
---

Here is some code that looks fine:

```java
@Transactional
public void markPaid(Payment payment) {
    payments.save(payment);
}
// ...then, after the commit:
webhookClient.send("payment.succeeded", payment);
```

Now stop the app between those two steps. A deploy will do it.

The payment is saved. The customer's server never hears about it. Nothing is in the logs, because the code that would
have logged it never ran.

Moving the call inside the transaction makes it worse. Now a rollback can leave the customer with a webhook for a payment
that does not exist, and a slow customer holds your database connection open.

## The fix is one row

Do not send the webhook. **Save** it, in the same transaction as the payment:

```java
@Transactional
public void markPaid(Payment payment) {
    payments.save(payment);
    webhooks.publish(payment.merchantId(), "payment.succeeded", toJson(payment));
}
```

`publish` only inserts a row. Either both rows commit or neither does. Something else sends it afterwards. This is called
the transactional outbox pattern, and it is not new. The interesting part is that "something else".

## Two copies, one row

You run more than one copy of your app, so two of them will look for work at the same moment. Postgres can share it out:

```sql
SELECT id FROM webhook_delivery
WHERE state = 'pending' AND due_at <= now()
LIMIT 10
FOR UPDATE SKIP LOCKED
```

`SKIP LOCKED` means "if another copy has this row, give me the next one". No Kafka, no Redis, no leader election.

## What if a copy dies while sending?

The obvious answer is a job that looks for stuck rows. There is a neater way: use the same column for both jobs.

- While a delivery waits, `due_at` is when to send it.
- While it is being sent, `due_at` is when the claim runs out.

If the copy dies, nobody has to notice. The row simply becomes due again.

There is a trap, though. What if the first copy was not dead, only slow? It wakes up and records "failed" over the second
copy's "delivered". So every claim gets a random token, and saving a result only works if the token still matches.

## The bug that needs two statements

I wanted at most 4 open requests per customer, across all copies. So: lock the customer's row, count what is in progress,
claim the difference. It is tempting to write that as one SQL statement.

It would be wrong. In Postgres's default mode a statement sees the data as it was when the statement *started*, not when
it got the lock. Another copy may have claimed work in between, and your count is already old. Locking in one statement and
counting in the next fixes it.

## Then I tried to break it

I started two copies as real processes, published 10,000 events, and killed one with `SIGKILL` part-way through.
I did that seven times, and restarted Postgres mid-send another seven.

- **Lost:** 0, every time.
- **Duplicates after a kill:** between 1 and 60.
- **Duplicates after a Postgres restart:** 0.

The duplicates are not a bug I could fix. If a copy dies after the customer got the message but before saving the result,
nobody can know it arrived. Sending again is the only safe choice, so every retry carries the same id and the receiver
skips repeats. Anyone promising exactly-once over plain HTTP is leaving something out.

## The surprise was my own app

I also measured what this costs the payment itself. The median went from about 0.6 to 1.0 ms, which was fine. The slowest
1% was not: up to 32 ms while webhooks were being sent.

The sender was borrowing too many of the app's shared database connections at once, to save results. Limiting it to two
at a time roughly halved that. I would not have found it by looking at averages.

## Try it

It is a library called hookvow, not a service: https://github.com/tanmay0922/hookvow. `./run.sh demo` gives you a payment app and a customer whose server you can
switch off.

If your app is not Java, or you send huge volumes, look at Svix or Hookdeck Outpost instead. And if you find a way to make
this lose an event, please open an issue. That is the one I most want to see.
