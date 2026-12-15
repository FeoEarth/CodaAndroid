// SPDX-License-Identifier: AGPL-3.0-or-later
package main

import "C"
import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"sync"
	"time"
)

type request struct {
	Op, User, Password, Code, Path, Etag string
	China, Fresh                         bool
	Session                              *savedSession
	Data                                 []byte
}

// Only persist credentials needed for validation and renewal. Service URLs and
// in-progress verification state must never be restored from disk.
type savedSession struct {
	China   bool           `json:"china"`
	Token   string         `json:"token"`
	Trust   string         `json:"trust"`
	Country string         `json:"country"`
	Cookies []*http.Cookie `json:"cookies"`
}

func (s *Session) snapshot() json.RawMessage {
	b, _ := json.Marshal(savedSession{s.China, s.SessionToken, s.TrustToken, s.AccountCountry, s.Cookies})
	return b
}

func (s *Session) login(ctx context.Context, r request) error {
	user := strings.ToLower(strings.TrimSpace(r.User))
	if user == "" || r.Password == "" {
		return failure("auth")
	}
	if err := s.SignIn(ctx, user, r.Password); err != nil {
		return err
	}
	if !s.Requires2FA() {
		if err := s.AuthWithToken(ctx); err != nil {
			return err
		}
		if !s.Requires2FA() {
			return s.authorizeDrive(ctx)
		}
	}
	state, err := s.GetAuthState(ctx)
	if err == nil && state.NoTrustedDevices && len(state.TrustedPhoneNumbers) > 0 {
		s.sms = &state.TrustedPhoneNumbers[0]
		if s.sms.PushMode == "" {
			s.sms.PushMode = "sms"
		}
		if err := s.RequestSMSCode(ctx, s.sms.ID, s.sms.PushMode); err != nil {
			return err
		}
	} else {
		// Apple's sign-in itself often already triggered a trusted-device prompt.
		_ = s.RequestPushNotification(ctx)
	}
	return failure("two_factor")
}

func (s *Session) verify(ctx context.Context, code string) error {
	if !s.Requires2FA() {
		return failure("expired")
	}
	if len(code) != 6 || strings.Trim(code, "0123456789") != "" {
		return failure("auth")
	}
	var err error
	if s.sms != nil {
		err = s.ValidateSMSCode(ctx, code, s.sms.ID, s.sms.PushMode)
	} else {
		err = s.Validate2FACode(ctx, code)
	}
	if err != nil {
		return err
	}
	s.needs2FA = false
	s.sms = nil
	return s.authorizeDrive(ctx)
}

func (s *Session) restore(ctx context.Context, v *savedSession) error {
	if v == nil || v.Token == "" {
		return failure("expired")
	}
	for _, cookie := range v.Cookies {
		if cookie == nil || cookie.Valid() != nil {
			return failure("expired")
		}
	}
	s.China, s.SessionToken, s.TrustToken, s.AccountCountry, s.Cookies = v.China, v.Token, v.Trust, v.Country, v.Cookies
	if err := s.ValidateSession(ctx); err != nil {
		if errorCode(err, false) == "expired" {
			return s.renew(ctx)
		}
		return err
	}
	if s.Requires2FA() {
		return s.renew(ctx)
	}
	return s.authorizeDrive(ctx)
}

type response map[string]any

var guard sync.Mutex
var active *Session
var pending *Session

func dispatch(ctx context.Context, r request) (response, error) {
	reply := response{"ok": true}
	var before json.RawMessage
	switch r.Op {
	case "logout":
		active, pending = nil, nil
		return reply, nil
	case "login", "restore":
		active, pending = nil, nil
		s := newSession(r.China)
		var err error
		if r.Op == "login" {
			err = s.login(ctx, r)
		} else {
			err = s.restore(ctx, r.Session)
		}
		if err != nil {
			if err == failure("two_factor") {
				pending = s
			}
			return nil, err
		}
		active = s
	case "verify":
		if pending == nil {
			return nil, failure("expired")
		}
		if err := pending.verify(ctx, r.Code); err != nil {
			return nil, err
		}
		active, pending = pending, nil
	default:
		if active == nil {
			return nil, failure("expired")
		}
		before = active.snapshot()
		d, _ := NewDriveService(active)
		if err := d.execute(ctx, r, reply); err != nil {
			if errorCode(err, false) == "expired" || active.AccountInfo.Webservices == nil {
				active = nil
			}
			return nil, err
		}
	}
	if session := active.snapshot(); !bytes.Equal(before, session) {
		reply["session"] = session
	}
	return reply, nil
}

func run(input string) (result string) {
	guard.Lock()
	defer guard.Unlock()
	defer func() {
		if recover() != nil {
			active, pending = nil, nil
			result = `{"ok":false,"error":"server"}`
		}
	}()
	var r request
	if len(input) > 34<<20 {
		return `{"ok":false,"error":"limits"}`
	}
	if json.Unmarshal([]byte(input), &r) != nil {
		return `{"ok":false,"error":"unsupported"}`
	}
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Minute)
	defer cancel()
	reply, err := dispatch(ctx, r)
	if err != nil {
		reply = response{"ok": false, "error": errorCode(err, r.Op == "login" || r.Op == "verify")}
	}
	b, e := json.Marshal(reply)
	if e != nil {
		return `{"ok":false,"error":"server"}`
	}
	return string(b)
}

//export CodaICloud
func CodaICloud(data *C.char) *C.char { return C.CString(run(C.GoString(data))) }

func main() {}
