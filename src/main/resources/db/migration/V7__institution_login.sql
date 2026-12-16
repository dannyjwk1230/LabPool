ALTER TABLE app_users
    ADD COLUMN oidc_issuer varchar(400),
    ADD COLUMN oidc_subject varchar(255),
    ADD CONSTRAINT app_users_complete_oidc_link CHECK ((oidc_issuer IS NULL) = (oidc_subject IS NULL)),
    ADD CONSTRAINT app_users_oidc_identity UNIQUE (oidc_issuer, oidc_subject);
