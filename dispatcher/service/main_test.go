//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// The page may load map pictures from the tile server given, and from nowhere else.
func TestMapTiles(t *testing.T) {
	for _, c := range []struct {
		tiles, origin string
		refused       bool
	}{
		{"", "", false},
		{"https://tiles.example.org/{z}/{x}/{y}.png", "https://tiles.example.org", false},
		{"http://10.0.0.5:8081/{z}/{x}/{y}.png?style=dark", "http://10.0.0.5:8081", false},
		{"https://tiles.example.org/map.png", "", true},
		{"ftp://tiles.example.org/{z}/{x}/{y}", "", true},
		{"/{z}/{x}/{y}.png", "", true},
		{"https://{s}.example.org; script-src *//{z}/{x}/{y}", "", true},
	} {
		origin, err := tileOrigin(c.tiles)
		if origin != c.origin || (err != nil) != c.refused {
			t.Errorf("%q: %q, %v", c.tiles, origin, err)
		}
		if c.refused {
			continue
		}
		answer := httptest.NewRecorder()
		pageHeaders(http.NotFoundHandler(), origin).ServeHTTP(answer, httptest.NewRequest("GET", "/", nil))
		policy := answer.Header().Get("Content-Security-Policy")
		if !strings.Contains(policy, "img-src 'self' data: "+c.origin+";") {
			t.Errorf("%q: policy %q", c.tiles, policy)
		}
	}
}
