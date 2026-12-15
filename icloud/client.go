// SPDX-License-Identifier: MIT
// Android adaptation of rclone v1.76.1 backend/iclouddrive/api/client.go (LICENSE).
// Keep one in-memory session. No filesystem cache, rclone CLI or credential logging.
package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const (
	WsDrive  = "drivews"
	WsDocs   = "docws"
	widgetID = "d39ba9916b7251055b22c7f910e2ea796ee65e98b2ddecea8f5dde8d9d1a815d"
	maxFile  = 24 << 20
)

func (s *Session) suffix() string {
	if s.China {
		return ".cn"
	}
	return ""
}
func (s *Session) baseEndpoint() string { return "https://www.icloud.com" + s.suffix() }
func (s *Session) setupEndpoint() string {
	return "https://setup.icloud.com" + s.suffix() + "/setup/ws/1"
}
func (s *Session) authEndpoint() string {
	return "https://idmsa.apple.com" + s.suffix() + "/appleauth/auth"
}

func randomUUID() string {
	var b [16]byte
	rand.Read(b[:])
	b[6] = b[6]&15 | 64
	b[8] = b[8]&63 | 128
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[:4], b[4:6], b[6:8], b[8:10], b[10:])
}

type failure string

func (e failure) Error() string { return string(e) }

type httpStatus int

func (e httpStatus) Error() string { return http.StatusText(int(e)) }
func driveError(status string) error {
	switch strings.ToUpper(status) {
	case "NOT_FOUND", "ITEM_NOT_FOUND", "UNKNOWN_ITEM", "DELETED":
		return failure("missing")
	case "ETAG_CONFLICT", "NAME_CONFLICT", "ALREADY_EXISTS", "CONFLICT":
		return failure("conflict")
	case "QUOTA_EXCEEDED", "LIMIT_EXCEEDED":
		return failure("limits")
	default:
		return failure("server")
	}
}

func errorCode(err error, auth bool) string {
	var code failure
	if errors.As(err, &code) {
		return string(code)
	}
	var status httpStatus
	if errors.As(err, &status) {
		switch status {
		case 401, 403, 421:
			if auth {
				return "auth"
			}
			return "expired"
		case 400, 409, 412:
			if auth {
				return "auth"
			}
			return "conflict"
		case 404, 410:
			return "missing"
		case 413, 429, 507:
			return "limits"
		case 423:
			return "adp"
		}
	}
	var netErr *url.Error
	if errors.As(err, &netErr) || errors.Is(err, context.DeadlineExceeded) || errors.Is(err, io.ErrUnexpectedEOF) {
		return "network"
	}
	return "server"
}

type options struct {
	Method, Path, RootURL, ContentType string
	ContentLength                      *int64
	Body                               io.Reader
	Parameters                         url.Values
	ExtraHeaders                       map[string]string
	IgnoreStatus, NoResponse           bool
}

func IntoReader(values any) (*bytes.Reader, error) {
	b, e := json.Marshal(values)
	return bytes.NewReader(b), e
}
func boundedRead(r io.Reader, limit int64) ([]byte, error) {
	b, e := io.ReadAll(io.LimitReader(r, limit+1))
	if int64(len(b)) > limit {
		return nil, failure("limits")
	}
	return b, e
}

// Service URLs are learned only from Apple's HTTPS response. Check redirects
// as well, before any cookies, token headers or file bytes leave the client.
func trusted(u *url.URL) bool {
	if u == nil || u.Scheme != "https" || u.User != nil || (u.Port() != "" && u.Port() != "443") {
		return false
	}
	h := strings.ToLower(u.Hostname())
	for _, domain := range []string{"icloud.com", "icloud.com.cn", "apple.com", "apple.com.cn", "icloud-content.com", "icloud-content.com.cn"} {
		if h == domain || strings.HasSuffix(h, "."+domain) {
			return true
		}
	}
	return false
}
func newSession(china bool) *Session {
	return &Session{China: china, ClientID: widgetID, FrameID: randomUUID(), http: &http.Client{Timeout: 90 * time.Second, CheckRedirect: func(r *http.Request, via []*http.Request) error {
		if len(via) > 6 || !trusted(r.URL) {
			return failure("unsupported")
		}
		return nil
	}}}
}
func (s *Session) call(ctx context.Context, opts *options) (*http.Response, error) {
	req, e := http.NewRequestWithContext(ctx, opts.Method, opts.RootURL+opts.Path, opts.Body)
	if e != nil || !trusted(req.URL) {
		return nil, failure("unsupported")
	}
	if len(opts.Parameters) > 0 {
		req.URL.RawQuery = opts.Parameters.Encode()
	}
	for k, v := range opts.ExtraHeaders {
		req.Header.Set(k, v)
	}
	req.Header.Set("User-Agent", iCloudUserAgent)
	if opts.ContentType != "" {
		req.Header.Set("Content-Type", opts.ContentType)
	}
	if opts.ContentLength != nil {
		req.ContentLength = *opts.ContentLength
	}
	resp, e := s.http.Do(req)
	if e != nil {
		return resp, e
	}
	if !opts.IgnoreStatus && (resp.StatusCode < 200 || resp.StatusCode >= 300) {
		resp.Body.Close()
		return resp, httpStatus(resp.StatusCode)
	}
	return resp, nil
}
func (s *Session) callJSON(ctx context.Context, opts *options, _ any, out any) (*http.Response, error) {
	resp, e := s.call(ctx, opts)
	if e != nil {
		return resp, e
	}
	defer resp.Body.Close()
	if opts.NoResponse || out == nil {
		return resp, nil
	}
	body, e := boundedRead(resp.Body, maxFile)
	if e != nil {
		return resp, e
	}
	return resp, json.Unmarshal(body, out)
}

func (s *Session) authorizeDrive(ctx context.Context) error {
	if s.AccountInfo.HsaChallengeRequired {
		return failure("expired")
	}
	for _, key := range []string{WsDrive, WsDocs} {
		service := s.AccountInfo.Webservices[key]
		if service == nil || service.URL == "" {
			return failure("unsupported")
		}
		u, e := url.Parse(service.URL)
		if e != nil || !trusted(u) {
			return failure("unsupported")
		}
	}
	if _, e := s.ensurePCSCookies(ctx, WsDrive); e != nil {
		if errorCode(e, false) == "network" && ctx.Err() == nil {
			return e
		}
		return failure("adp")
	}
	return nil
}

func (s *Session) renew(ctx context.Context) error {
	s.directories = directoryCache{}
	if s.SessionToken == "" {
		return failure("expired")
	}
	// Keep the previous endpoint map usable if a transient error interrupts renewal.
	previous := s.AccountInfo
	s.AccountInfo = AccountInfo{}
	err := s.AuthWithToken(ctx)
	if err == nil {
		err = s.authorizeDrive(ctx)
	}
	if err != nil {
		s.AccountInfo = previous
	}
	return err
}

// Retry only a rejected request. Never replay an ambiguous write after a timeout.
func (s *Session) driveRequest(ctx context.Context, opts options, out any) (*http.Response, error) {
	resp, e := s.Request(ctx, opts, nil, out)
	if e == nil || resp == nil {
		return resp, e
	}
	switch resp.StatusCode {
	case 401, 421:
		old := s.AccountInfo.Webservices
		if err := s.renew(ctx); err != nil {
			return nil, err
		}
		for _, key := range []string{WsDrive, WsDocs} {
			if old[key] != nil && opts.RootURL == old[key].URL {
				opts.RootURL = s.AccountInfo.Webservices[key].URL
			}
		}
	case 423:
		s.directories = directoryCache{}
		if err := s.acquirePCSCookiesFor(ctx, "iclouddrive", pcsServices[0].cookies); err != nil {
			return nil, failure("adp")
		}
	default:
		return resp, e
	}
	if opts.Body != nil {
		seeker, ok := opts.Body.(io.Seeker)
		if !ok {
			return resp, e
		}
		if _, e = seeker.Seek(0, 0); e != nil {
			return resp, e
		}
	}
	opts.ExtraHeaders = s.GetHeaders(nil)
	return s.Request(ctx, opts, nil, out)
}
