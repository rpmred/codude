// Command swarm runs a private multi-device coordination service.
package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	_ "embed"
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

//go:embed migrations/001.sql
var schema string

type service struct{ db *pgxpool.Pool }
type request struct {
	Op, Swarm, Title, Actor, Member, Model, Node, Label, Kind, Code, Body, Author, RequestID, Channel string
	Members                                                                                           []spec
	Limits                                                                                            limits
	Stop                                                                                              bool
	After, Through, Epoch, Turn, Input, Output                                                        int64
	Count                                                                                             int
}
type limits struct {
	Working, Members int
	Tokens           int64
}
type spec struct {
	Name, Node, Role, Brief, Model string
	Channels                       []string
}
type reply = map[string]any

var denied = errors.New("denied")
var invalid = errors.New("invalid")
var conflict = errors.New("conflict")

func secret() string {
	var b [32]byte
	if _, err := rand.Read(b[:]); err != nil {
		panic(err)
	}
	return base64.RawURLEncoding.EncodeToString(b[:])
}
func digest(value string) []byte { sum := sha256.Sum256([]byte(value)); return sum[:] }

func (s service) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if r.TLS != nil && r.Method == "GET" && (r.URL.Path == "/v1/socket" || r.URL.Path == "/v1/changes") {
		s.changes(w, r)
		return
	}
	if r.TLS == nil || r.Method != "POST" || r.URL.Path != "/v1/swarm" {
		http.NotFound(w, r)
		return
	}
	var q request
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 128<<10))
	dec.DisallowUnknownFields()
	if dec.Decode(&q) != nil || dec.Decode(&struct{}{}) != io.EOF || q.Swarm == "" || len(q.Swarm) > 128 {
		http.Error(w, "invalid", 400)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()
	var out reply
	err := pgx.BeginFunc(ctx, s.db, func(tx pgx.Tx) error {
		var err error
		if q.Op == "pair" {
			out, err = pair(ctx, tx, q)
			return err
		}
		var node string
		err = tx.QueryRow(ctx, "UPDATE nodes SET last_seen=clock_timestamp() WHERE key_hash=$1 AND revoked_at IS NULL RETURNING id", digest(r.Header.Get("X-Device-Key"))).Scan(&node)
		if err != nil {
			return denied
		}
		out, err = apply(ctx, tx, node, q)
		return err
	})
	if err != nil {
		switch {
		case errors.Is(err, denied), errors.Is(err, pgx.ErrNoRows):
			http.Error(w, "denied", 403)
		case errors.Is(err, invalid):
			http.Error(w, "invalid", 400)
		case errors.Is(err, conflict):
			http.Error(w, "conflict", 409)
		default:
			log.Print("swarm transaction failed")
			http.Error(w, "storage", 503)
		}
		return
	}
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(out)
}

func pair(ctx context.Context, tx pgx.Tx, q request) (reply, error) {
	if q.Code == "" || q.Label == "" || (q.Kind != "phone" && q.Kind != "computer") {
		return nil, invalid
	}
	tag, err := tx.Exec(ctx, "UPDATE invites SET uses_left=uses_left-1 WHERE code_hash=$1 AND swarm_id=$2 AND expires_at>clock_timestamp() AND uses_left>0", digest(q.Code), q.Swarm)
	if err != nil {
		return nil, err
	}
	if tag.RowsAffected() != 1 {
		return nil, denied
	}
	id, key := secret(), secret()
	if _, err = tx.Exec(ctx, "INSERT INTO nodes(id,label,kind,key_hash) VALUES($1,$2,$3,$4)", id, q.Label, q.Kind, digest(key)); err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, "INSERT INTO devices VALUES($1,$2)", q.Swarm, id)
	return reply{"node": id, "key": key}, err
}

func main() {
	bootstrap := flag.Bool("bootstrap", false, "provision an initial owner and exit")
	addr := flag.String("listen", "127.0.0.1:8443", "HTTPS listen address")
	flag.Parse()
	ctx := context.Background()
	db, err := pgxpool.New(ctx, os.Getenv("DATABASE_URL"))
	if err != nil {
		log.Fatal("database configuration failed")
	}
	defer db.Close()
	if _, err = db.Exec(ctx, schema); err != nil {
		log.Fatal("migration failed")
	}
	if *bootstrap {
		id, key := secret(), secret()
		if _, err = db.Exec(ctx, "INSERT INTO nodes(id,label,kind,key_hash) VALUES($1,'owner','phone',$2)", id, digest(key)); err != nil {
			log.Fatal("provision failed")
		}
		fmt.Printf("node=%s\nkey=%s\n", id, key)
		return
	}
	srv := http.Server{Addr: *addr, Handler: service{db}, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 15 * time.Second, WriteTimeout: 35 * time.Second, IdleTimeout: 60 * time.Second}
	log.Fatal(srv.ListenAndServeTLS(os.Getenv("TLS_CERT"), os.Getenv("TLS_KEY")))
}
