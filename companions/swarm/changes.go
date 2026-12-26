package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strconv"
	"time"

	"github.com/coder/websocket"
)

// Only transmit the head. Clients fill any gaps with read, including after reconnects.
func (s service) changes(w http.ResponseWriter, r *http.Request) {
	id := r.URL.Query().Get("swarm")
	after, err := strconv.ParseInt(r.URL.Query().Get("after"), 10, 64)
	if err != nil || after < 0 || id == "" {
		http.Error(w, "invalid", 400)
		return
	}
	hash := digest(r.Header.Get("X-Device-Key"))
	head := func(ctx context.Context) (int64, error) {
		var seq int64
		err := s.db.QueryRow(ctx, `SELECT head FROM swarms s JOIN devices d ON d.swarm_id=s.id JOIN nodes n ON n.id=d.node_id
   WHERE s.id=$1 AND n.key_hash=$2 AND n.revoked_at IS NULL AND s.closed_at IS NULL`, id, hash).Scan(&seq)
		return seq, err
	}
	ctx := r.Context()
	next, err := head(ctx)
	if err != nil {
		http.Error(w, "denied", 403)
		return
	}
	var socket *websocket.Conn
	if r.URL.Path == "/v1/socket" {
		socket, err = websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer socket.CloseNow()
		ctx = socket.CloseRead(ctx)
	} else {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, 20*time.Second)
		defer cancel()
	}
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		if next > after {
			data, _ := json.Marshal(reply{"head": next})
			if socket == nil {
				w.Header().Set("Content-Type", "application/json")
				w.Write(data)
				return
			}
			send, cancel := context.WithTimeout(ctx, 5*time.Second)
			err = socket.Write(send, websocket.MessageText, data)
			cancel()
			if err != nil {
				return
			}
			after = next
		}
		select {
		case <-ctx.Done():
			if socket == nil {
				w.WriteHeader(http.StatusNoContent)
			}
			return
		case <-ticker.C:
			next, err = head(ctx)
			if err != nil {
				if socket == nil {
					http.Error(w, "denied", 403)
				}
				return
			}
		}
	}
}
