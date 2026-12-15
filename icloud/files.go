// SPDX-License-Identifier: AGPL-3.0-or-later
package main

import (
	"bytes"
	"context"
	"path"
	"strings"
	"time"
)

func (d *DriveService) folder(ctx context.Context, p string, readOnly bool) (*DriveItem, error) {
	id := d.RootID
	prefix := "/"
	segments := strings.Split(strings.TrimPrefix(p, "/"), "/")
	for {
		f := d.icloud.directories.byPath[prefix]
		if !readOnly || f == nil || f.Drivewsid != id {
			var err error
			f, _, err = d.GetItemByDriveID(ctx, id, true)
			if err != nil {
				return nil, err
			}
			if f.Status != "" && f.Status != statusOk {
				return nil, driveError(f.Status)
			}
			if f.Drivewsid != id || id == "" {
				return nil, failure("server")
			}
			if readOnly {
				d.icloud.directories.remember(prefix, f)
			}
		}
		if len(segments) == 0 || segments[0] == "" {
			return f, nil
		}
		child := f.child(segments[0])
		if child == nil || !child.IsFolder() {
			return nil, failure("missing")
		}
		prefix = path.Join(prefix, segments[0])
		id = child.Drivewsid
		segments = segments[1:]
	}
}

func (f *DriveItem) child(name string) *DriveItem {
	for _, item := range f.Items {
		if item != nil && item.FullName() == name {
			return item
		}
	}
	return nil
}

func (d *DriveService) execute(ctx context.Context, r request, out response) (err error) {
	// A mutation never resolves through cached IDs. Its result can be ambiguous
	// after a timeout, so discard the listing on both success and failure.
	readOnly := r.Op == "list" || r.Op == "read"
	cache := &d.icloud.directories
	if !readOnly || r.Fresh || (r.Op == "list" && r.Path == "/") || !time.Now().Before(cache.expires) {
		*cache = directoryCache{}
	}
	defer func() {
		if !readOnly || err != nil {
			*cache = directoryCache{}
		}
	}()

	if !path.IsAbs(r.Path) || path.Clean(r.Path) != r.Path || strings.ContainsAny(r.Path, "\x00\\") || strings.Count(r.Path, "/") > 32 {
		return failure("unsupported")
	}
	if len(r.Data) > maxFile {
		return failure("limits")
	}
	if r.Op == "list" {
		folder, err := d.folder(ctx, r.Path, true)
		if err != nil {
			return err
		}
		items := make([]response, 0, len(folder.Items))
		for _, item := range folder.Items {
			if item == nil {
				continue
			}
			modified := item.DateModified
			if modified.IsZero() {
				modified = item.DateChanged
			}
			items = append(items, response{"name": item.FullName(), "dir": item.IsFolder(), "etag": item.Etag, "size": item.Size, "modified": max(int64(0), modified.UnixMilli())})
		}
		out["items"] = items
		return nil
	}
	if r.Path == "/" || (r.Op != "mkdir" && r.Op != "read" && r.Op != "delete" && r.Op != "write") {
		return failure("unsupported")
	}
	parent, err := d.folder(ctx, path.Dir(r.Path), readOnly)
	if err != nil {
		return err
	}
	name := path.Base(r.Path)
	item := parent.child(name)
	switch r.Op {
	case "mkdir":
		if item != nil {
			if item.IsFolder() {
				return nil
			}
			return failure("conflict")
		}
		_, _, err = d.CreateNewFolderByDriveID(ctx, parent.Drivewsid, name)
		return err
	case "read":
		if item == nil {
			return failure("missing")
		}
		if item.IsFolder() {
			return failure("unsupported")
		}
		if item.Size > maxFile {
			return failure("limits")
		}
		if r.Etag != "" && item.Etag != r.Etag {
			return failure("conflict")
		}
		out["etag"] = item.Etag
		out["data"], err = d.download(ctx, item.Drivewsid)
		return err
	case "delete":
		if item == nil {
			return failure("missing")
		}
		if item.IsFolder() {
			return failure("unsupported")
		}
		if r.Etag == "" || item.Etag != r.Etag {
			return failure("conflict")
		}
		_, _, err = d.MoveItemToTrashByID(ctx, item.Drivewsid, r.Etag)
		return err
	case "write":
		if len(r.Data) == 0 {
			return failure("unsupported")
		}
		if (item == nil && r.Etag != "") || (item != nil && (item.IsFolder() || r.Etag == "" || item.Etag != r.Etag)) {
			return failure("conflict")
		}
		out["etag"], err = d.write(ctx, parent.Drivewsid, name, item, r.Data)
		return err
	}
	return failure("unsupported")
}

func (d *DriveService) download(ctx context.Context, id string) ([]byte, error) {
	u, _, err := d.GetDownloadURLByDriveID(ctx, id)
	if err != nil {
		return nil, err
	}
	for range 5 {
		resp, err := d.icloud.call(ctx, &options{Method: "GET", RootURL: u, ExtraHeaders: d.icloud.GetHeaders(nil)})
		if err == nil {
			defer resp.Body.Close()
			return boundedRead(resp.Body, maxFile)
		}
		if resp == nil || resp.StatusCode != 330 {
			return nil, err
		}
		location, err := resp.Location()
		if err != nil {
			return nil, err
		}
		u = location.String()
	}
	return nil, failure("server")
}

// Upload bytes before touching the existing document. Apple's add_file does
// not provide atomic replacement. Move only the exact revision requested and
// retain its backup whenever the new version cannot be confirmed.
func (d *DriveService) write(ctx context.Context, parent, name string, old *DriveItem, data []byte) (string, error) {
	zone := ZoneFromDriveID(parent)
	size := int64(len(data))
	ticket, _, err := d.CreateUpload(ctx, size, name, zone)
	if err != nil {
		return "", err
	}
	if ticket.DocumentID == "" || ticket.URL == "" {
		return "", failure("server")
	}
	upload, _, err := d.Upload(ctx, bytes.NewReader(data), size, name, ticket.URL)
	if err != nil {
		return "", err
	}
	if upload == nil || upload.SingleFile == nil || upload.SingleFile.Size != size || upload.SingleFile.Receipt == "" {
		return "", failure("server")
	}
	file := upload.SingleFile
	r := NewUpdateFileInfo()
	r.DocumentID = ticket.DocumentID
	r.Path.Path = name
	r.Path.StartingDocumentID = GetDocIDFromDriveID(parent)
	r.Data.Receipt = file.Receipt
	r.Data.Signature = file.Signature
	r.Data.ReferenceSignature = file.ReferenceSignature
	r.Data.WrappingKey = file.WrappingKey
	r.Data.Size = size
	r.Mtime = time.Now().UnixMilli()
	r.Btime = r.Mtime
	var backup *DriveItem
	if old != nil {
		backup, _, err = d.RenameItemByDriveID(ctx, old.Drivewsid, old.Etag, "coda-backup-"+randomUUID()+".bak")
		if err != nil {
			return "", err
		}
		if backup.Etag == "" {
			return "", failure("server")
		}
	}
	item, _, err := d.UpdateFile(ctx, &r, zone)
	if err == nil && (item.Name != name || item.Docwsid != ticket.DocumentID) {
		err = failure("conflict")
	}
	if backup != nil {
		if err != nil {
			_, _, _ = d.RenameItemByDriveID(ctx, old.Drivewsid, backup.Etag, name)
		} else {
			_, _, _ = d.MoveItemToTrashByID(ctx, old.Drivewsid, backup.Etag)
		}
	}
	if err != nil {
		return "", err
	}
	return item.Etag, nil
}
