-- Four product roles: READER, AUTHOR, EDITOR, ADMIN.
UPDATE users_auth SET role = 'READER' WHERE role = 'USER';
UPDATE users_auth SET role = 'ADMIN' WHERE role = 'SUPER_ADMIN';
ALTER TABLE users_auth ADD CONSTRAINT ck_users_auth_role
    CHECK (role IN ('READER', 'AUTHOR', 'EDITOR', 'ADMIN'));

-- Who changed whose role. The id also orders user.role.changed events for consumers.
CREATE TABLE role_changes (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    UUID NOT NULL REFERENCES users_auth (id),
    changed_by UUID REFERENCES users_auth (id), -- NULL: BOOTSTRAP_ADMIN_EMAIL
    old_role   VARCHAR(20) NOT NULL,
    new_role   VARCHAR(20) NOT NULL,
    changed_at TIMESTAMP(6) WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE INDEX idx_role_changes_user_id ON role_changes (user_id);
CREATE INDEX idx_users_auth_created_at ON users_auth (created_at DESC, id);
