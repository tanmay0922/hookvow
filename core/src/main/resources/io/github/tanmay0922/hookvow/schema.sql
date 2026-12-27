-- due_at means two things, on purpose:
--   pending: when the next attempt may start
--   sending: when the current claim expires and another copy may take over
-- A crashed copy therefore needs no clean-up job. Its rows simply become due again.

CREATE TABLE IF NOT EXISTS webhook_endpoint (
    id              uuid PRIMARY KEY,
    owner           text        NOT NULL,
    url             text        NOT NULL,
    event_types     text[]      NOT NULL DEFAULT '{}',   -- empty = every type
    secret          bytea       NOT NULL,                -- encrypted, see SecretCipher
    -- During a secret changeover both secrets sign, until this one runs out.
    previous_secret       bytea,
    previous_secret_until timestamptz,
    -- active: sending.  paused: by a person, events still queue.
    -- disabled: the receiver replied 410, no new events.  deleted: kept only for its history.
    status          text        NOT NULL DEFAULT 'active'
                                CHECK (status IN ('active', 'paused', 'disabled', 'deleted')),
    max_in_flight   int         NOT NULL DEFAULT 4 CHECK (max_in_flight > 0),
    last_claimed_at timestamptz,
    created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS webhook_endpoint_owner ON webhook_endpoint (owner);

CREATE TABLE IF NOT EXISTS webhook_event (
    id         text        PRIMARY KEY,                  -- sent as the webhook-id header
    owner      text        NOT NULL,
    type       text        NOT NULL,
    payload    json        NOT NULL,                     -- json, not jsonb: keeps the exact text
    dedup_key  text,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (owner, dedup_key)
);

CREATE TABLE IF NOT EXISTS webhook_delivery (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id    text        NOT NULL REFERENCES webhook_event (id),
    endpoint_id uuid        NOT NULL REFERENCES webhook_endpoint (id),
    state       text        NOT NULL DEFAULT 'pending'
                            CHECK (state IN ('pending', 'sending', 'delivered', 'dead')),
    attempts    int         NOT NULL DEFAULT 0,          -- all attempts ever made
    round_start int         NOT NULL DEFAULT 0,          -- attempts made before the last replay
    due_at      timestamptz NOT NULL DEFAULT now(),
    claim_token uuid,
    last_error  text,
    finished_at timestamptz,
    UNIQUE (event_id, endpoint_id)
);
CREATE INDEX IF NOT EXISTS webhook_delivery_open ON webhook_delivery (endpoint_id, due_at, id)
    WHERE state IN ('pending', 'sending');
CREATE INDEX IF NOT EXISTS webhook_delivery_finished ON webhook_delivery (finished_at)
    WHERE state IN ('delivered', 'dead');
CREATE INDEX IF NOT EXISTS webhook_delivery_by_endpoint ON webhook_delivery (endpoint_id, state, id DESC);
CREATE INDEX IF NOT EXISTS webhook_event_created ON webhook_event (created_at);

-- Written when the attempt starts. outcome stays NULL if the copy died before recording a result.
CREATE TABLE IF NOT EXISTS webhook_attempt (
    delivery_id bigint      NOT NULL REFERENCES webhook_delivery (id) ON DELETE CASCADE,
    number      int         NOT NULL,
    started_at  timestamptz NOT NULL DEFAULT now(),
    outcome     text,
    status_code int,
    duration_ms bigint,
    detail      text,
    response    text,
    PRIMARY KEY (delivery_id, number)
);
