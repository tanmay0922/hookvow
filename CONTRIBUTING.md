# Contributing

1. Run `./run.sh` first. It starts its own Postgres and needs no accounts. The header of the script lists the packages it uses.
2. For anything bigger than a small fix, open an issue first so we agree on the shape.
3. A new promise needs a test that fails without your change. Crash behaviour is tested by killing real processes, not with mocks.
4. All SQL lives in `Store.java` and `WebhookAdmin.java`. Due times always come from the database clock.
5. The core must stay free of runtime dependencies.

Good first changes: a clearer sentence in `Explain.java` for a failure you have met, or a test for a receiver that misbehaves in a new way.
