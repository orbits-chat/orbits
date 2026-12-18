ALTER TABLE workspaces ADD COLUMN description VARCHAR(500) NOT NULL DEFAULT '';
ALTER TABLE workspaces ADD COLUMN listed BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE workspaces ADD COLUMN open_join BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE workspaces ADD COLUMN avatar BYTEA;
ALTER TABLE workspaces ADD CONSTRAINT workspace_open_join_requires_listing CHECK (NOT open_join OR listed);
