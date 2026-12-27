# Security

Please report problems privately through **Security > Report a vulnerability** on GitHub, not in a public issue.

What the library protects against:

- customers registering internal addresses, including names that change their address later
- forged or replayed webhooks, when the receiver checks the signature and timestamp
- a leaked database backup revealing signing secrets, as long as the encryption key is kept elsewhere

What it leaves to you:

- `WebhookAdmin` acts on every owner's data. Check who is asking before exposing it
- the admin page shows payloads. Only let in people who may see them
- `UrlPolicy.unsafeAllowAll()` is for development only
