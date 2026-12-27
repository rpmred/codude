package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"github.com/coder/websocket"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

func database(t *testing.T) *pgxpool.Pool {
	t.Helper()
	url := os.Getenv("SWARM_TEST_DATABASE")
	if url == "" {
		t.Skip("set SWARM_TEST_DATABASE to run PostgreSQL integration tests")
	}
	ctx := context.Background()
	cfg, err := pgxpool.ParseConfig(url)
	if err != nil {
		t.Fatal(err)
	}
	admin, err := pgxpool.NewWithConfig(ctx, cfg.Copy())
	if err != nil {
		t.Fatal(err)
	}
	name := "swarm_" + secret()[:12]
	quoted := pgx.Identifier{name}.Sanitize()
	if _, err = admin.Exec(ctx, "CREATE SCHEMA "+quoted); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { admin.Exec(ctx, "DROP SCHEMA "+quoted+" CASCADE"); admin.Close() })
	cfg.ConnConfig.RuntimeParams["search_path"] = quoted
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(db.Close)
	if _, err = db.Exec(ctx, schema); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec(ctx, "INSERT INTO nodes(id,label,kind,key_hash) VALUES('home','owner','phone',$1)", digest("owner-key")); err != nil {
		t.Fatal(err)
	}
	return db
}

func call(t *testing.T, s *httptest.Server, key string, q request, want int) reply {
	t.Helper()
	q.Swarm = "team"
	data, err := json.Marshal(q)
	if err != nil {
		t.Error(err)
		return nil
	}
	client := s.Client()
	r, _ := http.NewRequest("POST", s.URL+"/v1/swarm", bytes.NewReader(data))
	r.Header.Set("X-Device-Key", key)
	res, err := client.Do(r)
	if err != nil {
		t.Error(err)
		return nil
	}
	defer res.Body.Close()
	if res.StatusCode != want {
		t.Errorf("%s returned %d, want %d", q.Op, res.StatusCode, want)
		return nil
	}
	if want != 200 {
		return nil
	}
	var result reply
	if err = json.NewDecoder(res.Body).Decode(&result); err != nil {
		t.Error(err)
	}
	return result
}

func createTest(t *testing.T, server *httptest.Server) {
	call(t, server, "owner-key", request{Op: "create", Actor: "lead", Title: "Test", Limits: limits{4, 101, 5000000}}, 200)
}

func TestConcurrentPostsAcrossServices(t *testing.T) {
	db := database(t)
	servers := []*httptest.Server{httptest.NewTLSServer(service{db}), httptest.NewTLSServer(service{db})}
	for _, s := range servers {
		t.Cleanup(s.Close)
	}
	createTest(t, servers[0])
	var workers []spec
	for i := 0; i < 50; i++ {
		workers = append(workers, spec{Name: fmt.Sprintf("reader%d", i), Brief: "read", Node: "home", Role: "worker"})
	}
	call(t, servers[0], "owner-key", request{Op: "add", Actor: "lead", Members: workers}, 200)
	var wg sync.WaitGroup
	for i, w := range workers {
		wg.Add(1)
		go func() {
			defer wg.Done()
			q := request{Op: "post", Actor: w.Name, RequestID: "retry", Body: "@lead result", Kind: "review"}
			first := call(t, servers[i%2], "owner-key", q, 200)
			second := call(t, servers[(i+1)%2], "owner-key", q, 200)
			if first["seq"] != second["seq"] {
				t.Errorf("retry changed sequence for %s", w.Name)
			}
		}()
	}
	wg.Wait()
	servers[0].Close()
	servers[1].Close()
	restarted := httptest.NewTLSServer(service{db})
	defer restarted.Close()
	data := call(t, restarted, "owner-key", request{Op: "read", Count: 100}, 200)
	messages := data["messages"].([]any)
	if len(messages) != 50 {
		t.Fatalf("got %d posts", len(messages))
	}
	for i, msg := range messages {
		if msg.(map[string]any)["seq"] != float64(i+1) {
			t.Fatal("gap at", i+1)
		}
	}
}

func TestPairingLeaseFencingAndAccounting(t *testing.T) {
	db := database(t)
	s := httptest.NewTLSServer(service{db})
	defer s.Close()
	createTest(t, s)
	code := call(t, s, "owner-key", request{Op: "invite", Actor: "lead"}, 200)["code"].(string)
	pair := request{Op: "pair", Code: code, Label: "owner", Kind: "computer"}
	device := call(t, s, "", pair, 200)
	call(t, s, "", pair, 403)
	node, key := device["node"].(string), device["key"].(string)
	call(t, s, "owner-key", request{Op: "add", Actor: "lead", Members: []spec{{Name: "reader", Node: node, Role: "worker", Brief: "read"}}}, 200)
	call(t, s, key, request{Op: "post", Actor: "lead", RequestID: "impersonate", Body: "false", Kind: "fyi"}, 403)
	call(t, s, key, request{Op: "limits", Actor: "lead", Limits: limits{100, 100, 10000000}}, 403)
	take := request{Op: "acquire", Actor: "reader"}
	first := call(t, s, key, take, 200)
	if first["epoch"] != float64(1) {
		t.Fatal("initial lease", first)
	}
	call(t, s, key, take, 409)
	save := request{Op: "save", Actor: "reader", Epoch: 1, Turn: 1, Body: "saved", Input: 7, Output: 3}
	call(t, s, key, save, 200)
	call(t, s, key, save, 200)
	ctx := context.Background()
	if _, err := db.Exec(ctx, "UPDATE executions SET lease_until=clock_timestamp()-interval '1 second'"); err != nil {
		t.Fatal(err)
	}
	call(t, s, key, request{Op: "renew", Actor: "reader", Epoch: 1}, 409)
	save.Turn = 2
	call(t, s, key, save, 409)
	take.Node = "home"
	next := call(t, s, "owner-key", take, 200)
	if next["epoch"] != float64(2) {
		t.Fatal("takeover", next)
	}
	call(t, s, key, save, 403)
	call(t, s, "owner-key", save, 409)
	save.Epoch = 2
	call(t, s, "owner-key", save, 200)
	var total int
	if err := db.QueryRow(ctx, "SELECT sum(input_tokens+output_tokens) FROM usage").Scan(&total); err != nil || total != 20 {
		t.Fatal("token total", total, err)
	}
	call(t, s, "owner-key", request{Op: "revoke", Actor: "lead", Node: node}, 200)
	call(t, s, key, request{Op: "read", Count: 100}, 403)
}

func TestChangesAcrossInstancesAndReconnect(t *testing.T) {
	db := database(t)
	writer := httptest.NewTLSServer(service{db})
	defer writer.Close()
	listener := httptest.NewTLSServer(service{db})
	defer listener.Close()
	createTest(t, writer)
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	headers := http.Header{"X-Device-Key": {"owner-key"}}
	socket, _, err := websocket.Dial(ctx, "wss"+strings.TrimPrefix(listener.URL, "https")+"/v1/socket?swarm=team&after=0", &websocket.DialOptions{HTTPClient: listener.Client(), HTTPHeader: headers})
	if err != nil {
		t.Fatal(err)
	}
	defer socket.CloseNow()
	post := request{Op: "post", Actor: "lead", Kind: "decision", RequestID: "first", Body: "private"}
	call(t, writer, "owner-key", post, 200)
	_, data, err := socket.Read(ctx)
	if err != nil || string(data) != `{"head":1}` {
		t.Fatal(string(data), err)
	}
	socket.CloseNow()
	post.RequestID = "second"
	call(t, writer, "owner-key", post, 200)
	req, _ := http.NewRequestWithContext(ctx, "GET", listener.URL+"/v1/changes?swarm=team&after=1", nil)
	req.Header = headers
	result, err := listener.Client().Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer result.Body.Close()
	var update reply
	if err = json.NewDecoder(result.Body).Decode(&update); err != nil || len(update) != 1 || update["head"] != float64(2) {
		t.Fatal(update, err)
	}
}

func TestAtomicCommitRetryAndStop(t *testing.T) {
	db := database(t)
	s := httptest.NewTLSServer(service{db})
	defer s.Close()
	createTest(t, s)
	call(t, s, "owner-key", request{Op: "add", Actor: "lead", Members: []spec{{Name: "worker", Node: "home", Brief: "read", Role: "worker"}}}, 200)
	take := request{Op: "acquire", Actor: "worker"}
	call(t, s, "owner-key", take, 200)
	save := request{Op: "save", Actor: "worker", Epoch: 1, Turn: 1, Kind: "review", Body: "result", RequestID: "r", Input: 2, Output: 4}
	// Advance beyond the head. All parts of the rejected save must roll back.
	save.Through = 1
	call(t, s, "owner-key", save, 400)
	if call(t, s, "owner-key", request{Op: "latest", Actor: "worker"}, 200)["turn"] != float64(0) {
		t.Fatal("turn leaked")
	}
	save.Through = 0
	call(t, s, "owner-key", save, 200)
	call(t, s, "owner-key", save, 200)
	altered := save
	altered.Kind = "error"
	call(t, s, "owner-key", altered, 409)
	call(t, s, "owner-key", take, 409)
	call(t, s, "owner-key", request{Op: "post", Actor: "worker", Body: "stale", Kind: "fyi", RequestID: "stale", Epoch: 1}, 409)
	log := call(t, s, "owner-key", request{Op: "read", Count: 10}, 200)
	if log["head"] != float64(1) {
		t.Fatal(log)
	}
	call(t, s, "owner-key", request{Op: "post", Actor: "lead", Kind: "decision", Body: "@worker check", RequestID: "r"}, 200)
	call(t, s, "owner-key", take, 200)
	call(t, s, "owner-key", request{Op: "control", Actor: "lead", Member: "worker", Stop: true}, 200)
	save.Epoch = 2
	save.Turn = 2
	call(t, s, "owner-key", save, 409)
	call(t, s, "owner-key", request{Op: "release", Actor: "worker", Epoch: 2}, 200)
	if call(t, s, "owner-key", request{Op: "latest", Actor: "worker"}, 200)["turn"] != float64(1) {
		t.Fatal("cancelled worker saved a new turn")
	}
}

func TestFinishedTurnIsSavedWhenTheBoardIsBusy(t *testing.T) {
	db := database(t)
	s := httptest.NewTLSServer(service{db})
	defer s.Close()
	createTest(t, s)
	call(t, s, "owner-key", request{Op: "add", Actor: "lead", Members: []spec{{Name: "worker", Node: "home", Brief: "read", Role: "worker"}}}, 200)
	call(t, s, "owner-key", request{Op: "acquire", Actor: "worker"}, 200)
	for i := range 60 {
		call(t, s, "owner-key", request{Op: "post", Actor: "lead", Kind: "fyi", Body: "note", RequestID: fmt.Sprint(i)}, 200)
	}
	call(t, s, "owner-key", request{Op: "post", Actor: "lead", Kind: "fyi", Body: "note", RequestID: "over"}, 409)
	call(t, s, "owner-key", request{Op: "save", Actor: "worker", Epoch: 1, Turn: 1, Kind: "fyi", Body: "answer", RequestID: "r", Input: 2, Output: 4}, 200)
	if latest := call(t, s, "owner-key", request{Op: "latest", Actor: "worker"}, 200); latest["body"] != "answer" {
		t.Fatal(latest)
	}
}
