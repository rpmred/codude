package main

import (
	"context"
	"github.com/jackc/pgx/v5"
	"regexp"
	"strings"
)

var validName = regexp.MustCompile("^[a-z][a-z0-9_-]{0,62}$")
var mentions = regexp.MustCompile("(^|[^a-zA-Z0-9_@])@(#?[a-z][a-z0-9_-]*)")

func nameOK(name string) bool { return name != "all" && validName.MatchString(name) }
func (l limits) valid() bool  { return l.Working > 0 && l.Members > 0 && l.Tokens > 0 }

func insert(ctx context.Context, tx pgx.Tx, id, actor string, m spec) error {
	if !nameOK(m.Name) || strings.TrimSpace(m.Brief) == "" || m.Node == "" {
		return invalid
	}
	for _, ch := range m.Channels {
		if !nameOK(ch) {
			return invalid
		}
	}
	if m.Channels == nil {
		m.Channels = []string{}
	}
	phase := "queued"
	if m.Role == "coordinator" {
		phase = "idle"
	}
	tag, err := tx.Exec(ctx, `INSERT INTO members(swarm_id,name,conversation_id,node_id,role,added_by,channels,brief,phase,desired_model)
 SELECT $1,$2,$3,$4,$5,$6,$7,$8,$9,$10 FROM devices d JOIN nodes n ON n.id=d.node_id
 WHERE d.swarm_id=$1 AND n.id=$4 AND n.revoked_at IS NULL ON CONFLICT DO NOTHING`, id, m.Name, secret(), m.Node, m.Role, actor, m.Channels, m.Brief, phase, m.Model)
	if err != nil {
		return err
	}
	if tag.RowsAffected() != 1 {
		return conflict
	}
	return nil
}

func apply(ctx context.Context, tx pgx.Tx, node string, q request) (reply, error) {
	id := q.Swarm
	if q.Op == "create" {
		if !q.Limits.valid() || !nameOK(q.Actor) {
			return nil, invalid
		}
		tag, err := tx.Exec(ctx, "INSERT INTO swarms(id,title,coordinator,limits) VALUES($1,$2,$3,$4) ON CONFLICT DO NOTHING", id, q.Title, q.Actor, q.Limits)
		if err != nil {
			return nil, err
		}
		if tag.RowsAffected() != 1 {
			return nil, conflict
		}
		if _, err = tx.Exec(ctx, "INSERT INTO devices VALUES($1,$2)", id, node); err != nil {
			return nil, err
		}
		return reply{}, insert(ctx, tx, id, q.Actor, spec{Name: q.Actor, Node: node, Role: "coordinator", Brief: q.Title})
	}
	var leader string
	var head int64
	var cap limits
	err := tx.QueryRow(ctx, `SELECT coordinator,head,limits FROM swarms s JOIN devices d ON s.id=d.swarm_id
 WHERE s.id=$1 AND d.node_id=$2 AND closed_at IS NULL FOR UPDATE OF s`, id, node).Scan(&leader, &head, &cap)
	if err != nil {
		return nil, err
	}
	var owner string
	if err = tx.QueryRow(ctx, "SELECT node_id FROM members WHERE swarm_id=$1 AND name=$2", id, leader).Scan(&owner); err != nil {
		return nil, err
	}
	switch q.Op {
	case "read":
		if q.After < 0 || q.Count < 1 || q.Count > 100 {
			return nil, invalid
		}
		rows, err := tx.Query(ctx, `SELECT seq,author,request_id,kind,body,channel FROM messages WHERE swarm_id=$1 AND seq>$2 ORDER BY seq LIMIT $3`, id, q.After, q.Count)
		if err != nil {
			return nil, err
		}
		defer rows.Close()
		list := []reply{}
		for rows.Next() {
			var seq int64
			var author, key, kind, body, ch string
			if err = rows.Scan(&seq, &author, &key, &kind, &body, &ch); err != nil {
				return nil, err
			}
			list = append(list, reply{"seq": seq, "post": reply{"author": author, "requestId": key, "kind": kind, "body": body, "channel": ch}})
		}
		return reply{"messages": list, "head": head}, rows.Err()
	case "members":
		// An expired or revoked executor is never reported as still working.
		_, err = tx.Exec(ctx, `UPDATE members m SET phase=CASE WHEN desired_state='stop' THEN 'stopped' ELSE 'queued' END
         WHERE swarm_id=$1 AND phase='working' AND NOT EXISTS (
          SELECT 1 FROM executions e JOIN nodes n ON n.id=e.node_id WHERE e.conversation_id=m.conversation_id
          AND NOT e.closed AND n.revoked_at IS NULL AND e.lease_until>clock_timestamp())`, id)
		if err != nil {
			return nil, err
		}
		rows, err := tx.Query(ctx, `SELECT name,node_id,role,brief,channels,phase,last_read,last_nudged,desired_state,desired_model,applied_model,conversation_id FROM members WHERE swarm_id=$1 ORDER BY name`, id)
		if err != nil {
			return nil, err
		}
		defer rows.Close()
		list := []reply{}
		for rows.Next() {
			var name, n, role, brief, phase, state, desired, applied, conv string
			var channels []string
			var read, nudged int64
			if err = rows.Scan(&name, &n, &role, &brief, &channels, &phase, &read, &nudged, &state, &desired, &applied, &conv); err != nil {
				return nil, err
			}
			list = append(list, reply{"spec": reply{"name": name, "node": n, "role": role, "brief": brief, "channels": channels, "model": desired}, "phase": phase, "lastRead": read, "lastNudged": nudged, "stopped": state == "stop", "desiredModel": desired, "appliedModel": applied, "conversation": conv})
		}
		if err = rows.Err(); err != nil {
			return nil, err
		}
		var used int64
		err = tx.QueryRow(ctx, "SELECT coalesce(sum(input_tokens+output_tokens),0) FROM usage WHERE swarm_id=$1", id).Scan(&used)
		return reply{"members": list, "head": head, "used": used, "limits": reply{"working": cap.Working, "members": cap.Members, "tokens": cap.Tokens}}, err
	case "invite", "add", "control", "limits", "revoke", "devices", "reassign":
		if owner != node || q.Actor != leader {
			return nil, denied
		}
		switch q.Op {
		case "reassign":
			if q.Member == leader {
				return nil, denied
			}
			tag, err := tx.Exec(ctx, `UPDATE members m SET node_id=$3,phase='queued'
             WHERE swarm_id=$1 AND name=$2 AND desired_state='active'
             AND EXISTS (SELECT 1 FROM devices d JOIN nodes n ON n.id=d.node_id WHERE d.swarm_id=$1 AND d.node_id=$3 AND n.revoked_at IS NULL)
             AND NOT EXISTS (SELECT 1 FROM executions e JOIN nodes n ON n.id=e.node_id WHERE e.conversation_id=m.conversation_id AND NOT e.closed AND n.revoked_at IS NULL AND e.lease_until>clock_timestamp())`, id, q.Member, q.Node)
			if err != nil {
				return nil, err
			}
			if tag.RowsAffected() != 1 {
				return nil, conflict
			}
			_, err = tx.Exec(ctx, `UPDATE executions SET closed=true WHERE conversation_id=(SELECT conversation_id FROM members WHERE swarm_id=$1 AND name=$2)`, id, q.Member)
			return reply{}, err
		case "devices":
			rows, err := tx.Query(ctx, "SELECT n.id,n.label,n.kind FROM devices d JOIN nodes n ON n.id=d.node_id WHERE d.swarm_id=$1 AND n.revoked_at IS NULL", id)
			if err != nil {
				return nil, err
			}
			defer rows.Close()
			list := []reply{}
			for rows.Next() {
				var uid, label, kind string
				if err = rows.Scan(&uid, &label, &kind); err != nil {
					return nil, err
				}
				list = append(list, reply{"node": uid, "label": label, "kind": kind})
			}
			return reply{"devices": list}, rows.Err()
		case "invite":
			code := secret()
			_, err = tx.Exec(ctx, "INSERT INTO invites VALUES($1,$2,clock_timestamp()+interval '10 minutes',1)", digest(code), id)
			return reply{"code": code}, err
		case "revoke":
			if q.Node == node {
				return nil, denied
			}
			tag, err := tx.Exec(ctx, `UPDATE nodes SET revoked_at=clock_timestamp() WHERE id=$2 AND EXISTS(SELECT 1 FROM devices WHERE swarm_id=$1 AND node_id=$2)`, id, q.Node)
			if err != nil {
				return nil, err
			}
			if tag.RowsAffected() != 1 {
				return nil, denied
			}
			return reply{}, nil
		case "limits":
			if !q.Limits.valid() {
				return nil, invalid
			}
			_, err = tx.Exec(ctx, "UPDATE swarms SET limits=$2 WHERE id=$1", id, q.Limits)
			return reply{}, err
		case "add":
			var total int
			if err = tx.QueryRow(ctx, "SELECT count(*) FROM members WHERE swarm_id=$1 AND desired_state='active'", id).Scan(&total); err != nil {
				return nil, err
			}
			if len(q.Members) == 0 || len(q.Members)+total > cap.Members {
				return nil, conflict
			}
			for _, m := range q.Members {
				switch m.Role {
				case "worker", "verifier", "monitor", "narrator":
				default:
					return nil, invalid
				}
				if err = insert(ctx, tx, id, q.Actor, m); err != nil {
					return nil, err
				}
			}
			return reply{}, nil
		case "control":
			if q.Member == leader || (!q.Stop && strings.TrimSpace(q.Model) == "") {
				return nil, invalid
			}
			tag, err := tx.Exec(ctx, `UPDATE members SET desired_state=CASE WHEN $3 THEN 'stop' ELSE desired_state END,
    desired_model=CASE WHEN $3 THEN desired_model ELSE $4 END,
    phase=CASE WHEN $3 AND phase!='working' THEN 'stopped' WHEN NOT $3 AND phase IN ('quota','error') THEN 'queued' ELSE phase END
    WHERE swarm_id=$1 AND name=$2 AND desired_state='active'`, id, q.Member, q.Stop, q.Model)
			if err != nil {
				return nil, err
			}
			if tag.RowsAffected() != 1 {
				return nil, conflict
			}
			return reply{}, nil
		}
	}
	if q.Op == "acquire" || q.Op == "renew" || q.Op == "save" || q.Op == "release" || q.Op == "latest" {
		return execute(ctx, tx, node, owner, q, cap, leader, head)
	}
	// After leasing begins, writes must be fenced by the current epoch.
	if q.Actor != leader {
		var permitted bool
		err = tx.QueryRow(ctx, `SELECT NOT EXISTS(SELECT 1 FROM members m JOIN executions e USING(conversation_id)
            WHERE m.swarm_id=$1 AND m.name=$2 AND (e.closed OR e.epoch<>$3 OR e.node_id<>$4 OR e.lease_until<=clock_timestamp()))`, id, q.Actor, q.Epoch, node).Scan(&permitted)
		if err != nil {
			return nil, err
		}
		if !permitted {
			return nil, conflict
		}
	}
	var last, nudged int64
	var phase string
	var channels []string
	err = tx.QueryRow(ctx, `SELECT last_read,last_nudged,phase,channels FROM members WHERE swarm_id=$1 AND name=$2 AND node_id=$3 AND desired_state='active'`, id, q.Actor, node).Scan(&last, &nudged, &phase, &channels)
	if err != nil {
		return nil, err
	}
	switch q.Op {
	case "ack":
		if q.Through > head || q.Through-last > 100 || q.Through < 0 {
			return nil, invalid
		}
		_, err = tx.Exec(ctx, "UPDATE members SET last_read=greatest(last_read,$3) WHERE swarm_id=$1 AND name=$2", id, q.Actor, q.Through)
		return reply{}, err
	case "park":
		if phase != "idle" && phase != "queued" && phase != "working" {
			return reply{"parked": false}, nil
		}
		next := "idle"
		if last < nudged {
			next = "queued"
		}
		_, err = tx.Exec(ctx, "UPDATE members SET phase=$3 WHERE swarm_id=$1 AND name=$2", id, q.Actor, next)
		return reply{"parked": next == "idle"}, err
	case "post":
		if q.Channel != "" && q.Actor != leader && !contains(channels, q.Channel) {
			return nil, denied
		}
		return post(ctx, tx, q, leader, head)
	}
	return nil, invalid
}

func contains(values []string, name string) bool {
	for _, v := range values {
		if v == name {
			return true
		}
	}
	return false
}

func post(ctx context.Context, tx pgx.Tx, q request, leader string, head int64) (reply, error) {
	if q.RequestID == "" || len(q.RequestID) > 256 || strings.TrimSpace(q.Body) == "" || len([]rune(q.Body)) > 16000 {
		return nil, invalid
	}
	switch q.Kind {
	case "decision", "failure", "review", "stuck", "quota", "error", "fyi":
	default:
		return nil, invalid
	}
	var previous int64
	err := tx.QueryRow(ctx, "SELECT seq FROM messages WHERE swarm_id=$1 AND author=$2 AND request_id=$3", q.Swarm, q.Actor, q.RequestID).Scan(&previous)
	if err == nil {
		return reply{"seq": previous}, nil
	}
	if err != pgx.ErrNoRows {
		return nil, err
	}
	var count int
	if err = tx.QueryRow(ctx, "SELECT count(*) FROM messages WHERE swarm_id=$1 AND at>clock_timestamp()-interval '1 minute'", q.Swarm).Scan(&count); err != nil {
		return nil, err
	}
	// A saved turn is already paid for and bounded by the token budget. Only extra posts are limited.
	if count >= 60 && q.Op != "save" {
		return nil, conflict
	}
	seq := head + 1
	if _, err = tx.Exec(ctx, "INSERT INTO messages(swarm_id,seq,author,kind,channel,body,request_id) VALUES($1,$2,$3,$4,$5,$6,$7)", q.Swarm, seq, q.Actor, q.Kind, q.Channel, q.Body, q.RequestID); err != nil {
		return nil, err
	}
	if _, err = tx.Exec(ctx, "UPDATE swarms SET head=$2 WHERE id=$1", q.Swarm, seq); err != nil {
		return nil, err
	}
	tokens := []string{}
	if q.Kind != "decision" && q.Kind != "fyi" {
		tokens = append(tokens, leader)
	}
	for _, match := range mentions.FindAllStringSubmatch(q.Body, -1) {
		tokens = append(tokens, match[2])
	}
	for _, token := range tokens {
		_, err = tx.Exec(ctx, `UPDATE members SET last_nudged=$3,phase=CASE WHEN phase='idle' OR (phase IN ('stuck','error') AND $5) THEN 'queued' ELSE phase END
   WHERE swarm_id=$1 AND name!=$2 AND desired_state='active' AND
   ($4='all' OR name=$4 OR (left($4,1)='#' AND channels ? substr($4,2)) OR
    (starts_with(name,$4) AND NOT EXISTS(SELECT 1 FROM members WHERE swarm_id=$1 AND name=$4)))`, q.Swarm, q.Actor, seq, token, q.Actor == leader)
		if err != nil {
			return nil, err
		}
	}
	phase := map[string]string{"stuck": "stuck", "quota": "quota", "failure": "error", "error": "error"}[q.Kind]
	if phase != "" {
		_, err = tx.Exec(ctx, "UPDATE members SET phase=$3 WHERE swarm_id=$1 AND name=$2", q.Swarm, q.Actor, phase)
	}
	return reply{"seq": seq}, err
}
