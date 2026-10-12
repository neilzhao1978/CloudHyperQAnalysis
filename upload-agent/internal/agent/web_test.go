package agent

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func (h *harness) web(method, path, host, contentType, origin, body string) *httptest.ResponseRecorder {
	h.t.Helper()
	web := &Web{Agent: h.agent, Version: "test", LoopbackOnly: true}
	request := httptest.NewRequest(method, path, strings.NewReader(body))
	request.Host = host
	if contentType != "" {
		request.Header.Set("Content-Type", contentType)
	}
	if origin != "" {
		request.Header.Set("Origin", origin)
	}
	response := httptest.NewRecorder()
	web.Handler().ServeHTTP(response, request)
	return response
}

func decode[T any](t *testing.T, response *httptest.ResponseRecorder) T {
	t.Helper()
	var value T
	if err := json.Unmarshal(response.Body.Bytes(), &value); err != nil {
		t.Fatalf("decode %q: %v", response.Body.String(), err)
	}
	return value
}

func TestStatusNeverReturnsTheToken(t *testing.T) {
	h := newHarness(t)
	response := h.web("GET", "/api/status", "localhost:9001", "", "", "")
	if response.Code != 200 || strings.Contains(response.Body.String(), testToken) {
		t.Fatalf("%d %s", response.Code, response.Body)
	}
	status := decode[statusView](t, response)
	if !status.Ready || !status.Settings.TokenSet || status.Settings.TokenHint != "…6789" || status.Settings.OrgName != "Test Clinic" {
		t.Fatalf("%+v", status)
	}
	if page := h.web("GET", "/", "127.0.0.1:9001", "", "", ""); page.Code != 200 || !strings.Contains(page.Body.String(), "/app.js") {
		t.Fatalf("index %d", page.Code)
	}
}

func TestSettingsAreValidatedAndABlankTokenKeepsTheSavedOne(t *testing.T) {
	h := newHarness(t)
	body := `{"serverUrl":" http://analysis:8080/ ","orgId":"5D0F6C1E-8F4B-4A57-B1C3-0E2B9F4D7A21","orgName":" Clinic ",
		"token":"","folder1":"` + jsonPath(h.folder1) + `","folder2":"","includeSubfolders":false}`
	response := h.web("PUT", "/api/settings", "localhost:9001", "application/json", "http://localhost:9001", body)
	if response.Code != 200 {
		t.Fatalf("%d %s", response.Code, response.Body)
	}
	saved, _ := h.agent.Store.Settings(t.Context())
	if saved.ServerURL != "http://analysis:8080" || saved.OrgID != testOrgID || saved.OrgName != "Clinic" ||
		saved.Token != testToken || saved.Folder2 != "" || saved.IncludeSubfolders {
		t.Fatalf("%+v", saved)
	}
	for _, c := range []struct {
		field, value string
		want         error
	}{
		{"serverUrl", "analysis:8080", errServerURL},
		{"orgId", "Clinic", errOrgID},
		{"folder1", `relative\folder`, errFolder},
		{"folder1", "", errNoFolder},
	} {
		values := map[string]any{"serverUrl": "http://analysis:8080", "orgId": testOrgID, "folder1": h.folder1}
		values[c.field] = c.value
		invalid, _ := json.Marshal(values)
		response := h.web("PUT", "/api/settings", "localhost:9001", "application/json", "", string(invalid))
		if response.Code != 400 || decode[map[string]string](t, response)["message"] != c.want.Error() {
			t.Errorf("%s=%q: %d %s", c.field, c.value, response.Code, response.Body)
		}
	}
}

func TestStateChangesRequireJSONFromTheAgentsOwnPage(t *testing.T) {
	h := newHarness(t)
	cases := []struct {
		host, contentType, origin string
		want                      int
	}{
		{"evil.example:9001", "application/json", "", http.StatusForbidden}, // DNS rebinding
		{"localhost:9001", "text/plain", "", http.StatusForbidden},          // Simple cross-site form post
		{"localhost:9001", "application/json", "http://evil.example", http.StatusForbidden},
		{"localhost:9001", "application/json", "http://localhost:9001", http.StatusBadRequest},
		{"[::1]:9001", "application/json; charset=utf-8", "", http.StatusBadRequest},
	}
	for _, c := range cases {
		response := h.web("PUT", "/api/settings", c.host, c.contentType, c.origin, `{}`)
		if response.Code != c.want {
			t.Errorf("%+v: got %d %s", c, response.Code, response.Body)
		}
	}
	if response := h.web("GET", "/api/status", "evil.example", "", "", ""); response.Code != http.StatusForbidden {
		t.Errorf("status from a foreign host: %d", response.Code)
	}
	if response := h.web("POST", "/api/uploads/99/retry", "localhost:9001", "application/json", "", `{}`); response.Code != http.StatusConflict {
		t.Errorf("retry of an unknown upload: %d", response.Code)
	}
}

func TestConnectionCheckConfirmsTokenAndOrganization(t *testing.T) {
	h := newHarness(t)
	check := func(token, orgID string) checkView {
		body := `{"serverUrl":"` + h.server.URL + `","orgId":"` + orgID + `","token":"` + token + `","folder1":"` + jsonPath(h.folder1) + `"}`
		response := h.web("POST", "/api/check", "localhost:9001", "application/json", "", body)
		if response.Code != 200 {
			t.Fatalf("%d %s", response.Code, response.Body)
		}
		return decode[checkView](t, response)
	}
	if result := check("", testOrgID); !result.OK || result.Message != "Connected. The token is valid for this organization." {
		t.Errorf("valid settings: %+v", result)
	}
	if result := check("wrong", testOrgID); result.OK || result.HTTPStatus != 401 || result.Message != "The service rejected the token." {
		t.Errorf("wrong token: %+v", result)
	}
	if result := check("", "00000000-0000-0000-0000-000000000000"); result.OK || result.HTTPStatus != 403 ||
		result.Message != "The selected organization is not available to this token." {
		t.Errorf("wrong organization: %+v", result)
	}
	if len(h.service.received()) != 0 {
		t.Error("the connection check stored a file")
	}
	saved, _ := h.agent.Store.Settings(t.Context())
	if saved.Token != testToken {
		t.Error("the connection check changed the saved settings")
	}
}

func jsonPath(path string) string { return strings.ReplaceAll(path, `\`, `\\`) }
