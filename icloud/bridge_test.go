// SPDX-License-Identifier: AGPL-3.0-or-later
package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strings"
	"testing"
)

type roundTrip func(*http.Request) *http.Response

func (f roundTrip) RoundTrip(r *http.Request) (*http.Response, error) { return f(r), nil }

func fake(status int, body string) *http.Response {
	return &http.Response{StatusCode: status, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(body))}
}

const account = `{"webservices":{"drivews":{"url":"https://drive.icloud.com"},"docws":{"url":"https://doc.icloud.com"}}}`

func TestLoginVerificationRetryAndRestore(t *testing.T) {
	ctx := context.Background()
	s := newSession(true)
	attempts := 0
	s.http.Transport = roundTrip(func(r *http.Request) *http.Response {
		if !strings.HasSuffix(r.URL.Hostname(), ".cn") {
			t.Fatal("wrong region")
		}
		if r.Body != nil {
			b, _ := io.ReadAll(r.Body)
			if strings.Contains(string(b), "test-secret") {
				t.Fatal("password transmitted")
			}
		}
		switch r.URL.Path {
		case "/appleauth/auth/signin/init":
			return fake(200, `{"iteration":2,"salt":"AQI=","protocol":"s2k","b":"Ag==","c":"challenge"}`)
		case "/appleauth/auth/signin/complete":
			return fake(409, "")
		case "/appleauth/auth/verify/trusteddevice/securitycode":
			if r.Method == "POST" {
				attempts++
				out := fake(409, "")
				if attempts > 1 {
					out.Header.Set("X-Apple-Session-Token", "token1")
				}
				return out
			}
		case "/setup/ws/1/accountLogin":
			out := fake(200, account)
			out.Header.Set("Set-Cookie", "auth=test; Secure; HttpOnly")
			return out
		case "/setup/ws/1/validate":
			if r.Header.Get("Cookie") != "auth=test" {
				t.Fatal("missing cookie")
			}
			out := fake(200, account)
			out.Header.Set("X-Apple-Session-Token", "token2")
			return out
		}
		return fake(200, "{}")
	})
	if err := s.login(ctx, request{User: "test@example.org", Password: "test-secret"}); err != failure("two_factor") {
		t.Fatal(err)
	}
	if err := s.verify(ctx, "123456"); err == nil || errorCode(err, true) != "auth" {
		t.Fatal("invalid code accepted")
	}
	if err := s.verify(ctx, "654321"); err != nil {
		t.Fatal(err)
	}
	snapshot := s.snapshot()
	if strings.Contains(string(snapshot), "test-secret") || strings.Contains(string(snapshot), "https://") {
		t.Fatal("excess data saved")
	}
	var state savedSession
	if err := json.Unmarshal(snapshot, &state); err != nil {
		t.Fatal(err)
	}
	fresh := newSession(false)
	fresh.http.Transport = s.http.Transport
	if err := fresh.restore(ctx, &state); err != nil || fresh.SessionToken != "token2" {
		t.Fatal("restore failed", err)
	}
}

func TestDriveConditionalReplaceAndRollback(t *testing.T) {
	for _, reject := range []bool{true, false} {
		s := newSession(false)
		if err := json.Unmarshal([]byte(account), &s.AccountInfo); err != nil {
			t.Fatal(err)
		}
		d, _ := NewDriveService(s)
		var actions []string
		s.http.Transport = roundTrip(func(r *http.Request) *http.Response {
			switch r.URL.Path {
			case "/retrieveItemDetailsInFolders":
				return fake(200, `[{"drivewsid":"FOLDER::com.apple.CloudDocs::root","items":[{"name":"coda","extension":"json","drivewsid":"FILE::com.apple.CloudDocs::1","etag":"first"}]}]`)
			case "/ws/com.apple.CloudDocs/upload/web":
				actions = append(actions, "ticket")
				return fake(200, `[{"url":"https://upload.icloud-content.com/bytes","document_id":"2"}]`)
			case "/bytes":
				actions = append(actions, "bytes")
				return fake(200, `{"singleFile":{"size":2,"receipt":"ok"}}`)
			case "/renameItems":
				b, _ := io.ReadAll(r.Body)
				if strings.Contains(string(b), `"etag":"first"`) {
					actions = append(actions, "backup")
				} else if strings.Contains(string(b), `"etag":"backup"`) && strings.Contains(string(b), `"name":"coda.json"`) {
					actions = append(actions, "rollback")
				} else {
					t.Fatal("unsafe rename")
				}
				return fake(200, `{"items":[{"status":"OK","etag":"backup"}]}`)
			case "/ws/com.apple.CloudDocs/update/documents":
				actions = append(actions, "commit")
				if reject {
					return fake(409, "")
				}
				return fake(200, `{"results":[{"document":{"document_id":"2","etag":"second","name":"coda.json"}}]}`)
			case "/moveItemsToTrash":
				actions = append(actions, "trash")
				return fake(200, `{"items":[{"status":"OK"}]}`)
			}
			t.Fatal("unexpected request", r.URL.Path)
			return nil
		})
		req := request{Op: "write", Path: "/coda.json", Data: []byte("{}")}
		for _, etag := range []string{"", "stale"} {
			req.Etag = etag
			if err := d.execute(context.Background(), req, response{}); err != failure("conflict") || len(actions) > 0 {
				t.Fatal("stale write allowed")
			}
		}
		req.Etag = "first"
		out := response{}
		err := d.execute(context.Background(), req, out)
		got := strings.Join(actions, " ")
		if reject {
			if err == nil || got != "ticket bytes backup commit rollback" {
				t.Fatal(err, got)
			}
		} else if err != nil || out["etag"] != "second" || got != "ticket bytes backup commit trash" {
			t.Fatal(err, got)
		}
	}
}

func TestTrustAndLogout(t *testing.T) {
	for _, raw := range []string{"https://icloud.com.example.org", "http://drive.icloud.com", "https://user@drive.icloud.com", "https://example.org"} {
		u, _ := url.Parse(raw)
		if trusted(u) {
			t.Fatal("invalid service URL accepted")
		}
	}
	active = newSession(false)
	if run(`{"op":"logout"}`) != `{"ok":true}` || active != nil || pending != nil {
		t.Fatal("logout retained session")
	}
	if !strings.Contains(run(`{"op":"list","path":"/"}`), "expired") {
		t.Fatal("logout failed")
	}
}

func TestExpiredSessionRefreshesEndpointAndADPCookies(t *testing.T) {
	s := newSession(false)
	if err := json.Unmarshal([]byte(account), &s.AccountInfo); err != nil {
		t.Fatal(err)
	}
	s.SessionToken = "existing"
	var calls []string
	s.http.Transport = roundTrip(func(r *http.Request) *http.Response {
		calls = append(calls, r.URL.Host+r.URL.Path)
		switch r.URL.Host + r.URL.Path {
		case "drive.icloud.com/retrieveItemDetailsInFolders":
			return fake(421, "")
		case "setup.icloud.com/setup/ws/1/accountLogin":
			return fake(200, `{"webservices":{"drivews":{"url":"https://new.icloud.com","pcsRequired":true},"docws":{"url":"https://doc.icloud.com"}}}`)
		case "setup.icloud.com/setup/ws/1/requestPCS":
			reply := fake(200, `{"status":"success"}`)
			reply.Header.Set("Set-Cookie", "X-APPLE-WEBAUTH-PCS-Documents=approved; Secure")
			return reply
		case "new.icloud.com/retrieveItemDetailsInFolders":
			b, _ := io.ReadAll(r.Body)
			if !strings.Contains(string(b), "FOLDER::com.apple.CloudDocs::root") || r.Header.Get("Cookie") != "X-APPLE-WEBAUTH-PCS-Documents=approved" {
				t.Fatal("retry omitted request body or cookies")
			}
			return fake(200, `[{"drivewsid":"FOLDER::com.apple.CloudDocs::root","items":[]}]`)
		}
		t.Fatal("unexpected request", r.URL.Path)
		return nil
	})
	active = s
	defer func() { active = nil }()
	out, err := dispatch(context.Background(), request{Op: "list", Path: "/"})
	if err != nil || out["session"] == nil || len(calls) != 4 {
		t.Fatal(err, calls)
	}
}
