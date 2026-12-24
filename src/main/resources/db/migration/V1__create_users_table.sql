CREATE TABLE users (
                       id BIGSERIAL PRIMARY KEY,

                       name VARCHAR(255) NOT NULL,

                       email VARCHAR(255) NOT NULL UNIQUE,

                       password_hash VARCHAR(255) NOT NULL,

                       role VARCHAR(50) NOT NULL,

                       created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,

                       CONSTRAINT chk_user_role
                           CHECK (role IN (
                                           'CUSTOMER',
                                           'RESTAURANT',
                                           'RIDER',
                                           'ADMIN'
                               ))
);