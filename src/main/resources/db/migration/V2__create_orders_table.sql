CREATE TABLE orders (
                        id VARCHAR(255) PRIMARY KEY,

                        customer_id VARCHAR(255) NOT NULL,

                        restaurant_id VARCHAR(255) NOT NULL,

                        rider_id VARCHAR(255),

                        status VARCHAR(30) NOT NULL DEFAULT 'PLACED',

                        total NUMERIC(12,2) NOT NULL,

                        idempotency_key VARCHAR(255) NOT NULL UNIQUE,

                        created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);