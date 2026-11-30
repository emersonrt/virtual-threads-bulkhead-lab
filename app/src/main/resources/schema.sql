-- Lab only: the table is recreated on every startup so each benchmark run starts from the same state.
DROP TABLE IF EXISTS payments;

CREATE TABLE payments (
    id                 uuid PRIMARY KEY,
    amount             numeric(12, 2) NOT NULL,
    currency           char(3)        NOT NULL,
    status             varchar(16)    NOT NULL,
    provider_reference varchar(64),
    created_at         timestamptz    NOT NULL
);

-- 10,000 payments with predictable ids (00000000-0000-0000-0000-000000000001 ...),
-- so the read traffic in k6 can pick an existing id without creating one first.
INSERT INTO payments (id, amount, currency, status, provider_reference, created_at)
SELECT ('00000000-0000-0000-0000-' || lpad(n::text, 12, '0'))::uuid,
       (n % 500) + 10,
       'BRL',
       'APPROVED',
       'seed-' || n,
       now()
FROM generate_series(1, 10000) AS n;
