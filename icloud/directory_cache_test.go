// SPDX-License-Identifier: AGPL-3.0-or-later
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestReadRoundReusesOnlyCurrentDirectoryTree(t *testing.T) {
	s := newSession(false)
	if err := json.Unmarshal([]byte(account), &s.AccountInfo); err != nil {
		t.Fatal(err)
	}
	const root = "FOLDER::com.apple.CloudDocs::root"
	const parent = "FOLDER::com.apple.CloudDocs::parent"
	const child = "FOLDER::com.apple.CloudDocs::child"
	listings, downloads := 0, 0
	currentTag := "initial"
	moved, failRead := false, false
	s.http.Transport = roundTrip(func(r *http.Request) *http.Response {
		switch r.URL.Path {
		case "/retrieveItemDetailsInFolders":
			b, _ := io.ReadAll(r.Body)
			listings++
			switch {
			case strings.Contains(string(b), root):
				children := `[{"name":"library","type":"FOLDER","drivewsid":"` + parent + `"}]`
				if moved {
					children = "[]"
				}
				return fake(200, `[{"drivewsid":"`+root+`","items":`+children+`}]`)
			case strings.Contains(string(b), parent):
				return fake(200, `[{"drivewsid":"`+parent+`","items":[{"name":"sync","type":"FOLDER","drivewsid":"`+child+`"}]}]`)
			case strings.Contains(string(b), child):
				return fake(200, `[{"drivewsid":"`+child+`","items":[{"name":"data","extension":"json","drivewsid":"FILE::com.apple.CloudDocs::1","etag":"`+currentTag+`"}]}]`)
			}
		case "/ws/com.apple.CloudDocs/download/by_id":
			if failRead {
				return fake(404, "")
			}
			return fake(200, `{"data_token":{"url":"https://content.icloud-content.com/data"}}`)
		case "/data":
			downloads++
			return fake(200, "{}")
		}
		t.Fatalf("unexpected request %s", r.URL.Path)
		return nil
	})
	run := func(r request, expected error, expectedListings int) {
		t.Helper()
		// The bridge creates a fresh DriveService per operation.
		d, _ := NewDriveService(s)
		err := d.execute(context.Background(), r, response{})
		if (expected == nil && err != nil) || (expected != nil && (err == nil || errorCode(err, false) != expected.Error())) || listings != expectedListings {
			t.Fatalf("%s %s: got %v (%d listings), expected %v (%d listings)", r.Op, r.Path, err, listings, expected, expectedListings)
		}
	}
	list := request{Op: "list", Path: "/library/sync"}
	read := request{Op: "read", Path: "/library/sync/data.json", Etag: "initial"}
	run(list, nil, 3)
	run(list, nil, 3)
	for range 5 {
		run(read, nil, 3)
	}
	if downloads != 5 {
		t.Fatal("file contents were cached")
	}
	list.Fresh = true
	run(list, nil, 6)
	run(request{Op: "list", Path: "/"}, nil, 7)
	run(read, nil, 9)
	failRead = true
	run(read, failure("missing"), 9)
	failRead = false
	run(read, nil, 12)
	currentTag = "changed"
	write := read
	write.Op = "write"
	write.Data = []byte("{}")
	run(write, failure("conflict"), 15)
	read.Etag = currentTag
	run(read, nil, 18)
	moved = true
	s.directories.expires = time.Now().Add(-time.Second)
	run(read, failure("missing"), 19)
	if downloads != 8 {
		t.Fatal("unexpected file read through expired path", downloads)
	}
}

func TestDirectoryBudgetAndDetachedListing(t *testing.T) {
	var cache directoryCache
	f := &DriveItem{Drivewsid: "folder", Items: []*DriveItem{{Name: "original"}}}
	for i := range directoryLimit + 1 {
		cache.remember(fmt.Sprintf("/%d", i), f)
	}
	f.Items[0].Name = "changed"
	if len(cache.byPath) != directoryLimit || cache.byPath["/0"].Items[0].Name != "original" {
		t.Fatal("cache was not bounded or detached")
	}
	cache = directoryCache{}
	cache.remember("/large", &DriveItem{Items: make([]*DriveItem, childLimit+1)})
	if len(cache.byPath) != 0 {
		t.Fatal("oversized folder was retained")
	}
}
