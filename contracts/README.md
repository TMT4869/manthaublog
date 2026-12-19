# Event contracts

One sample per event, exactly as it travels through RabbitMQ. Java and Go tests on both sides read
these files: producers must emit the same fields with the same JSON types, consumers must be able to
decode them. To change an event, change the file first and let the tests show who is affected.
Rules and field meanings: `docs/14-event-contract.md`.
