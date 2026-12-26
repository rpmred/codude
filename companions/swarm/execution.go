package main

import (
	"context"
	"encoding/json"
	"github.com/jackc/pgx/v5"
)

// The caller holds the swarm row lock. Only the server clock determines lease validity.
func execute(ctx context.Context, tx pgx.Tx, node, owner string, q request, cap limits, leader string, head int64) (reply, error) {
	var conversation, assigned, desired, phase string
	err := tx.QueryRow(ctx, "SELECT conversation_id,node_id,desired_state,phase FROM members WHERE swarm_id=$1 AND name=$2", q.Swarm, q.Actor).Scan(&conversation, &assigned, &desired, &phase)
	if err != nil {
		return nil, err
	}
	var epoch int64
	if q.Op == "latest" {
		var turn int64
		var body string
		err = tx.QueryRow(ctx, "SELECT turn,body FROM turns WHERE conversation_id=$1 ORDER BY turn DESC LIMIT 1", conversation).Scan(&turn, &body)
		if err == pgx.ErrNoRows {
			return reply{"turn": 0}, nil
		}
		return reply{"turn": turn, "body": body}, err
	}
	var fingerprint []byte
	if q.Op == "save" {
		data, err := json.Marshal(q)
		if err != nil {
			return nil, invalid
		}
		fingerprint = digest(string(data))
		// A retry after a lost response may arrive after expiry. Only an exact replay is accepted.
		var same bool
		err = tx.QueryRow(ctx, `SELECT t.node_id=$3 AND t.epoch=$4 AND t.body=$5 AND u.input_tokens=$6 AND u.output_tokens=$7 AND t.request_hash IS NOT DISTINCT FROM $10
    FROM turns t JOIN usage u ON u.turn_id=t.turn AND u.swarm_id=$8 AND u.member=$9
    WHERE t.conversation_id=$1 AND t.turn=$2`, conversation, q.Turn, node, q.Epoch, q.Body, q.Input, q.Output, q.Swarm, q.Actor, fingerprint).Scan(&same)
		if err == nil {
			if same {
				return reply{"turn": q.Turn}, nil
			}
			return nil, conflict
		}
		if err != pgx.ErrNoRows {
			return nil, err
		}
	}
	if q.Op == "release" {
		tag, err := tx.Exec(ctx, `UPDATE executions SET closed=true WHERE conversation_id=$1 AND node_id=$2 AND epoch=$3 AND NOT closed`, conversation, node, q.Epoch)
		if err != nil {
			return nil, err
		}
		if tag.RowsAffected() != 1 {
			return nil, conflict
		}
		_, err = tx.Exec(ctx, `UPDATE members SET phase=CASE WHEN desired_state='stop' THEN 'stopped' WHEN phase IN ('quota','error','stuck') THEN phase
   WHEN last_nudged>last_read THEN 'queued' ELSE 'idle' END WHERE conversation_id=$1`, conversation)
		return reply{}, err
	}
	if desired != "active" {
		return nil, conflict
	}
	if q.Op == "acquire" {
		if phase != "queued" && phase != "working" && q.Actor != leader {
			return nil, conflict
		}
		if q.Actor == leader && q.Node != "" && q.Node != node {
			return nil, denied
		}
		target := node
		if q.Node != "" && q.Node != node {
			if owner != node {
				return nil, denied
			}
			target = q.Node
		} else if assigned != node && !(owner == node && q.Node == node) {
			return nil, denied
		}
		var count int
		var used int64
		err = tx.QueryRow(ctx, `SELECT count(*),(SELECT coalesce(sum(input_tokens+output_tokens),0) FROM usage WHERE swarm_id=$1)
    FROM executions JOIN members USING(conversation_id) WHERE swarm_id=$1 AND NOT closed AND lease_until>clock_timestamp()`, q.Swarm).Scan(&count, &used)
		if err != nil {
			return nil, err
		}
		if count >= cap.Working || used >= cap.Tokens {
			return nil, conflict
		}
		err = tx.QueryRow(ctx, `INSERT INTO executions(conversation_id,epoch,node_id,mode,lease_until)
   SELECT $1,1,$2,'run',clock_timestamp()+interval '30 seconds' FROM devices d JOIN nodes n ON n.id=d.node_id
    WHERE d.swarm_id=$3 AND d.node_id=$2 AND n.revoked_at IS NULL
   ON CONFLICT(conversation_id) DO UPDATE SET epoch=executions.epoch+1,node_id=excluded.node_id,
    lease_until=excluded.lease_until,closed=false WHERE executions.closed OR executions.lease_until<=clock_timestamp()
   RETURNING epoch`, conversation, target, q.Swarm).Scan(&epoch)
		if err == pgx.ErrNoRows {
			return nil, conflict
		}
		if err != nil {
			return nil, err
		}
		_, err = tx.Exec(ctx, "UPDATE members SET node_id=$2,phase='working' WHERE conversation_id=$1", conversation, target)
		return reply{"epoch": epoch, "leaseMs": 30000}, err
	}
	if assigned != node {
		return nil, denied
	}
	if q.Op == "renew" {
		tag, err := tx.Exec(ctx, `UPDATE executions SET lease_until=clock_timestamp()+interval '30 seconds'
   WHERE conversation_id=$1 AND node_id=$2 AND epoch=$3 AND NOT closed AND lease_until>clock_timestamp()`, conversation, node, q.Epoch)
		if err != nil {
			return nil, err
		}
		if tag.RowsAffected() != 1 {
			return nil, conflict
		}
		return reply{"epoch": q.Epoch, "leaseMs": 30000}, nil
	}
	if q.Op != "save" || q.Input < 0 || q.Output < 0 || q.Turn < 1 || q.Body == "" {
		return nil, invalid
	}
	tag, err := tx.Exec(ctx, `INSERT INTO turns(conversation_id,turn,epoch,node_id,body,request_hash)
 SELECT $1,$2,$3,$4,$5,$6 FROM executions WHERE conversation_id=$1 AND epoch=$3 AND node_id=$4 AND NOT closed
  AND lease_until>clock_timestamp() AND $2=(SELECT coalesce(max(turn),0)+1 FROM turns WHERE conversation_id=$1)`,
		conversation, q.Turn, q.Epoch, node, q.Body, fingerprint)
	if err != nil {
		return nil, err
	}
	if tag.RowsAffected() != 1 {
		return nil, conflict
	}
	if _, err = tx.Exec(ctx, "INSERT INTO usage VALUES($1,$2,$3,$4,$5)", q.Swarm, q.Actor, q.Turn, q.Input, q.Output); err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, "UPDATE members SET applied_model=$2 WHERE conversation_id=$1", conversation, q.Model)
	if err != nil {
		return nil, err
	}
	if q.Kind != "" {
		// A terminal checkpoint, its public result, usage, cursor and release commit together.
		if q.RequestID == "" || q.Through < 0 || q.Through > head || q.Channel != "" {
			return nil, invalid
		}
		tag, err = tx.Exec(ctx, `UPDATE members SET last_read=$2 WHERE conversation_id=$1 AND last_read<=$2 AND last_read+100>=$2`, conversation, q.Through)
		if err != nil {
			return nil, err
		}
		if tag.RowsAffected() != 1 {
			return nil, conflict
		}
		posted, err := post(ctx, tx, q, leader, head)
		if err != nil {
			return nil, err
		}
		if posted["seq"] != head+1 {
			return nil, conflict
		}
		q.Op = "release"
		if _, err = execute(ctx, tx, node, owner, q, cap, leader, head+1); err != nil {
			return nil, err
		}
	}
	return reply{"turn": q.Turn}, nil
}
