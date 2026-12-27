CREATE TABLE IF NOT EXISTS nodes(
 id text PRIMARY KEY, label text NOT NULL, kind text NOT NULL, key_hash bytea NOT NULL UNIQUE,
 last_seen timestamptz NOT NULL DEFAULT clock_timestamp(), revoked_at timestamptz);
CREATE TABLE IF NOT EXISTS swarms(
 id text PRIMARY KEY, title text NOT NULL, coordinator text NOT NULL, head bigint NOT NULL DEFAULT 0,
 limits jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT clock_timestamp(), closed_at timestamptz);
CREATE TABLE IF NOT EXISTS invites(
 code_hash bytea PRIMARY KEY, swarm_id text NOT NULL REFERENCES swarms, expires_at timestamptz NOT NULL,
 uses_left int NOT NULL CHECK(uses_left>=0));
CREATE TABLE IF NOT EXISTS devices(
 swarm_id text REFERENCES swarms, node_id text REFERENCES nodes, PRIMARY KEY(swarm_id,node_id));
CREATE TABLE IF NOT EXISTS members(
 swarm_id text REFERENCES swarms, name text, conversation_id text NOT NULL UNIQUE, node_id text NOT NULL REFERENCES nodes,
 role text NOT NULL, added_by text NOT NULL, channels jsonb NOT NULL, brief text NOT NULL,
 wake_mode text NOT NULL DEFAULT 'mention', desired_state text NOT NULL DEFAULT 'active', phase text NOT NULL,
 desired_model text NOT NULL DEFAULT '', applied_model text NOT NULL DEFAULT '', workspace_mode text NOT NULL DEFAULT 'separate',
 last_read bigint NOT NULL DEFAULT 0, last_nudged bigint NOT NULL DEFAULT 0, last_park_blocked bigint NOT NULL DEFAULT 0,
 updated_at timestamptz NOT NULL DEFAULT clock_timestamp(), PRIMARY KEY(swarm_id,name),
 FOREIGN KEY(swarm_id,node_id) REFERENCES devices);
CREATE TABLE IF NOT EXISTS channels(
 swarm_id text REFERENCES swarms, name text, topic text, created_by text, archived boolean NOT NULL DEFAULT false,
 PRIMARY KEY(swarm_id,name));
CREATE TABLE IF NOT EXISTS messages(
 swarm_id text REFERENCES swarms, seq bigint, author text, kind text NOT NULL, channel text NOT NULL, body text NOT NULL,
 request_id text NOT NULL, control jsonb, at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(swarm_id,seq), UNIQUE(swarm_id,author,request_id), FOREIGN KEY(swarm_id,author) REFERENCES members);
CREATE INDEX IF NOT EXISTS messages_rate ON messages(swarm_id,at);
CREATE TABLE IF NOT EXISTS executions(
 conversation_id text PRIMARY KEY REFERENCES members(conversation_id), epoch bigint NOT NULL, node_id text REFERENCES nodes,
 mode text NOT NULL, lease_until timestamptz NOT NULL, closed boolean NOT NULL DEFAULT false);
CREATE TABLE IF NOT EXISTS turns(
 conversation_id text REFERENCES members(conversation_id), turn bigint, epoch bigint NOT NULL,
 node_id text NOT NULL REFERENCES nodes, body text NOT NULL, at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(conversation_id,turn));
CREATE TABLE IF NOT EXISTS usage(
 swarm_id text, member text, turn_id bigint, input_tokens bigint NOT NULL CHECK(input_tokens>=0),
 output_tokens bigint NOT NULL CHECK(output_tokens>=0), PRIMARY KEY(swarm_id,member,turn_id),
 FOREIGN KEY(swarm_id,member) REFERENCES members);
CREATE TABLE IF NOT EXISTS artifacts(
 id text PRIMARY KEY, swarm_id text NOT NULL REFERENCES swarms, sha256 text NOT NULL, bytes bigint NOT NULL, path text NOT NULL);
ALTER TABLE turns ADD COLUMN IF NOT EXISTS request_hash bytea;
