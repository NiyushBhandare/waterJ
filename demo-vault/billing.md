# Billing & Reliability Notes

Checkout API endpoints require a billing idempotency key on every retry so transient network drops never double-bill a customer.

Staging database connection string: postgres://billing_svc:DemoPass8821@db.internal:5432/payments (contact ops@acme-demo.test).

Staging Stripe webhook signing key: sk-demotest000000000000000000000000 never paste raw into external chat tools.
