//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package main

import (
	"bufio"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/websocket"
)

// The floor is given back for a page that closes, or falls silent, while it has the floor; a page that has released it
// sends nothing more to the engine.
func TestFloorGivenBack(t *testing.T) {
	for _, c := range []struct {
		name, floor string
		closes      bool
		released    bool
	}{
		{"page closed while talking", "HasPermission", true, true},
		{"page closed while queued", "Queued", true, true},
		{"page silent while talking", "HasPermission", false, true},
		{"page closed after its release", "NoPermission", true, false},
	} {
		t.Run(c.name, func(t *testing.T) {
			t.Parallel()
			dir := t.TempDir()
			e := &engine{fifo: filepath.Join(dir, "control"), status: filepath.Join(dir, "status.json")}
			if err := syscall.Mkfifo(e.fifo, 0o600); err != nil {
				t.Fatal(err)
			}
			fifo, err := os.OpenFile(e.fifo, os.O_RDWR, 0) // read and write: opening it does not wait
			if err != nil {
				t.Fatal(err)
			}
			defer fifo.Close()
			if err := os.WriteFile(e.status, []byte(`{"floor_state":"`+c.floor+`"}`), 0o600); err != nil {
				t.Fatal(err)
			}
			lines := make(chan string, 4)
			go func() {
				for in := bufio.NewScanner(fifo); in.Scan(); {
					lines <- in.Text()
				}
			}()
			audio, err := newAudioBridge("127.0.0.1:9", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer audio.conn.Close()
			mux := http.NewServeMux()
			(&api{engine: e, audio: audio, outbox: dir}).routes(mux)
			server := httptest.NewServer(mux)
			defer server.Close()
			ws, err := websocket.Dial("ws"+strings.TrimPrefix(server.URL, "http")+"/api/audio", "", server.URL)
			if err != nil {
				t.Fatal(err)
			}
			defer ws.Close()
			if err := websocket.Message.Send(ws, make([]byte, 640)); err != nil {
				t.Fatal(err)
			}
			time.Sleep(100 * time.Millisecond)
			if c.closes {
				ws.Close()
			}
			select {
			case line := <-lines:
				if !c.released || line != "release" {
					t.Fatalf("the engine got %q", line)
				}
			case <-time.After(5 * time.Second):
				if c.released {
					t.Fatal("the floor was not given back")
				}
			}
		})
	}
}
