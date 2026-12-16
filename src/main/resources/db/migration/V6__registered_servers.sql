CREATE TABLE proxmox_servers (
    server_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code text NOT NULL UNIQUE CHECK (code ~ '^[a-z][a-z0-9-]{1,31}$'),
    display_name text NOT NULL CHECK (length(btrim(display_name)) BETWEEN 1 AND 80),
    vmid_domain text NOT NULL CHECK (vmid_domain ~ '^[a-z][a-z0-9-]{1,31}$'),
    token_hash text CHECK (token_hash ~ '^[a-f0-9]{64}$'),
    accepting boolean NOT NULL DEFAULT true,
    last_seen timestamptz,
    healthy boolean,
    node_name varchar(80),
    health_detail varchar(300),
    storage_free_gib bigint CHECK (storage_free_gib >= 0),
    free_vmids integer CHECK (free_vmids BETWEEN 0 AND 1024)
);

INSERT INTO proxmox_servers (code, display_name, vmid_domain)
VALUES ('default', '기본 Proxmox 서버', 'default');

ALTER TABLE resource_pools ADD COLUMN server_id bigint REFERENCES proxmox_servers;
UPDATE resource_pools SET server_id = (SELECT server_id FROM proxmox_servers WHERE code = 'default');
ALTER TABLE resource_pools ALTER COLUMN server_id SET NOT NULL;
ALTER TABLE resource_pools ALTER COLUMN server_id SET DEFAULT 1;

ALTER TABLE vm_instances ADD COLUMN vmid_domain text;
UPDATE vm_instances SET vmid_domain = 'default';
ALTER TABLE vm_instances ALTER COLUMN vmid_domain SET NOT NULL;
ALTER TABLE vm_instances ALTER COLUMN vmid_domain SET DEFAULT 'default';
DROP INDEX vm_instances_active_vmid;
CREATE UNIQUE INDEX vm_instances_active_vmid ON vm_instances (vmid_domain, external_vm_id) WHERE released_at IS NULL;

CREATE TABLE server_templates (
    server_id bigint NOT NULL REFERENCES proxmox_servers,
    vmid integer NOT NULL CHECK (vmid BETWEEN 100 AND 999999999),
    display_name varchar(100) NOT NULL,
    ready boolean NOT NULL DEFAULT true,
    PRIMARY KEY (server_id, vmid)
);
ALTER TABLE labs ADD COLUMN template_vmid integer CHECK (template_vmid BETWEEN 100 AND 999999999);

CREATE TABLE audit_events (
    event_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at timestamptz NOT NULL DEFAULT now(),
    actor varchar(120) NOT NULL,
    action varchar(40) NOT NULL,
    reference varchar(160) NOT NULL
);
CREATE INDEX audit_events_recent ON audit_events (event_id DESC);
