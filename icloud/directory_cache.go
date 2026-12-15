// SPDX-License-Identifier: AGPL-3.0-or-later
package main

import "time"

// Scoped to one authenticated session and accessed only under the bridge lock.
// All paths expire together. Repeated reads cannot extend the life of an ID.
type directoryCache struct {
	byPath   map[string]*DriveItem
	expires  time.Time
	children int
}

const (
	directoryTTL   = 15 * time.Second
	directoryLimit = 64
	childLimit     = 8192
)

func (c *directoryCache) remember(p string, folder *DriveItem) {
	if len(c.byPath) >= directoryLimit || c.children+len(folder.Items) > childLimit || len(p) > 4096 || len(folder.Drivewsid) > 1024 {
		return
	}
	// Copy only listing fields. Do not retain nested hierarchies, download URLs
	// or arbitrarily large strings returned in service metadata.
	entry := &DriveItem{Drivewsid: folder.Drivewsid, Items: make([]*DriveItem, 0, len(folder.Items))}
	for _, item := range folder.Items {
		if item == nil {
			continue
		}
		if len(item.Name)+len(item.Extension)+len(item.Drivewsid)+len(item.Type)+len(item.Etag) > 2048 {
			return
		}
		entry.Items = append(entry.Items, &DriveItem{
			Name: item.Name, Extension: item.Extension, Drivewsid: item.Drivewsid, Type: item.Type, Etag: item.Etag,
			Size: item.Size, DateModified: item.DateModified, DateChanged: item.DateChanged,
		})
	}
	if c.byPath == nil {
		c.byPath = make(map[string]*DriveItem)
		c.expires = time.Now().Add(directoryTTL)
	}
	c.byPath[p] = entry
	c.children += len(entry.Items)
}
