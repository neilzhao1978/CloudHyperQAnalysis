package agent

import (
	"context"
	"embed"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"mime"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

//go:embed web
var webFiles embed.FS

// Web serves the configuration and status UI.
type Web struct {
	Agent   *Agent
	Version string
	// LoopbackOnly rejects requests whose Host is not localhost, so other sites cannot reach
	// the UI through DNS rebinding. It is set when the UI listens on a loopback address.
	LoopbackOnly bool
}

type settingsView struct {
	ServerURL         string `json:"serverUrl"`
	OrgID             string `json:"orgId"`
	OrgName           string `json:"orgName"`
	Folder1           string `json:"folder1"`
	Folder2           string `json:"folder2"`
	IncludeSubfolders bool   `json:"includeSubfolders"`
	TokenSet          bool   `json:"tokenSet"`
	TokenHint         string `json:"tokenHint"`
}

type statusView struct {
	Version  string         `json:"version"`
	Ready    bool           `json:"ready"`
	Settings settingsView   `json:"settings"`
	Counts   map[string]int `json:"counts"`
	Scan     ScanState      `json:"scan"`
}

type checkView struct {
	OK         bool   `json:"ok"`
	HTTPStatus int    `json:"httpStatus,omitempty"`
	Message    string `json:"message"`
}

// Handler returns the UI and its JSON API.
func (w *Web) Handler() http.Handler {
	mux := http.NewServeMux()
	static, _ := fs.Sub(webFiles, "web")
	mux.Handle("GET /", http.FileServerFS(static))
	mux.HandleFunc("GET /api/status", w.status)
	mux.HandleFunc("PUT /api/settings", w.saveSettings)
	mux.HandleFunc("POST /api/check", w.check)
	mux.HandleFunc("GET /api/uploads", w.uploads)
	mux.HandleFunc("POST /api/uploads/{id}/retry", w.retry)
	return w.protect(mux)
}

func (w *Web) protect(next http.Handler) http.Handler {
	return http.HandlerFunc(func(response http.ResponseWriter, request *http.Request) {
		header := response.Header()
		header.Set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
		header.Set("X-Content-Type-Options", "nosniff")
		header.Set("Referrer-Policy", "no-referrer")
		if w.LoopbackOnly && !loopbackHost(request.Host) {
			writeJSON(response, http.StatusForbidden, map[string]string{"message": "Open the agent at http://localhost:9001."})
			return
		}
		if request.Method != http.MethodGet && request.Method != http.MethodHead {
			// Other web pages cannot send JSON here without a CORS preflight, which the agent never approves.
			mediaType, _, _ := mime.ParseMediaType(request.Header.Get("Content-Type"))
			origin := request.Header.Get("Origin")
			if mediaType != "application/json" || (origin != "" && !sameOrigin(origin, request.Host)) {
				writeJSON(response, http.StatusForbidden, map[string]string{"message": "Request refused."})
				return
			}
		}
		if strings.HasPrefix(request.URL.Path, "/api/") {
			header.Set("Cache-Control", "no-store")
		}
		next.ServeHTTP(response, request)
	})
}

func loopbackHost(hostPort string) bool {
	host := hostPort
	if h, _, err := net.SplitHostPort(hostPort); err == nil {
		host = h
	}
	host = strings.Trim(host, "[]")
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func sameOrigin(origin, host string) bool {
	parsed, err := url.Parse(origin)
	return err == nil && strings.EqualFold(parsed.Host, host)
}

func (w *Web) status(response http.ResponseWriter, request *http.Request) {
	ctx := request.Context()
	settings, err := w.Agent.Store.Settings(ctx)
	if err != nil {
		writeError(response, err)
		return
	}
	counts, err := w.Agent.Store.Counts(ctx)
	if err != nil {
		writeError(response, err)
		return
	}
	writeJSON(response, http.StatusOK, statusView{Version: w.Version, Ready: settings.Ready(), Settings: view(settings),
		Counts: counts, Scan: w.Agent.State()})
}

func view(settings Settings) settingsView {
	result := settingsView{ServerURL: settings.ServerURL, OrgID: settings.OrgID, OrgName: settings.OrgName,
		Folder1: settings.Folder1, Folder2: settings.Folder2, IncludeSubfolders: settings.IncludeSubfolders,
		TokenSet: settings.Token != ""}
	if len(settings.Token) > 8 {
		result.TokenHint = "…" + settings.Token[len(settings.Token)-4:]
	}
	return result
}

// readSettings applies the submitted form to the stored settings; a blank token keeps the saved one.
func (w *Web) readSettings(request *http.Request) (Settings, error) {
	current, err := w.Agent.Store.Settings(request.Context())
	if err != nil {
		return Settings{}, err
	}
	var submitted Settings
	if err := json.NewDecoder(io.LimitReader(request.Body, 64<<10)).Decode(&submitted); err != nil {
		return Settings{}, badRequest("Check the settings and try again.")
	}
	settings, err := submitted.Normalize(current)
	if err != nil {
		return Settings{}, badRequest(err.Error())
	}
	return settings, nil
}

func (w *Web) saveSettings(response http.ResponseWriter, request *http.Request) {
	settings, err := w.readSettings(request)
	if err != nil {
		writeError(response, err)
		return
	}
	if err := w.Agent.Store.SaveSettings(request.Context(), settings, w.Agent.Now()); err != nil {
		writeError(response, err)
		return
	}
	w.Agent.Log.Printf("settings saved: server %s, organization %s (%s), folders %q %q",
		settings.ServerURL, settings.OrgName, settings.OrgID, settings.Folder1, settings.Folder2)
	w.Agent.Wake()
	writeJSON(response, http.StatusOK, view(settings))
}

// check verifies the address and token, then the organization, using the submitted (unsaved) values.
func (w *Web) check(response http.ResponseWriter, request *http.Request) {
	settings, err := w.readSettings(request)
	if err != nil {
		writeError(response, err)
		return
	}
	ctx, cancel := context.WithTimeout(request.Context(), 20*time.Second)
	defer cancel()
	result, err := w.Agent.Client.Check(ctx, settings)
	if err != nil {
		writeJSON(response, http.StatusOK, checkView{Message: errNoResponse.Error()})
		return
	}
	if result.HTTPStatus != http.StatusOK {
		message := result.Message
		if result.HTTPStatus == http.StatusUnauthorized {
			message = "The service rejected the token."
		} else if message == "" {
			message = "The service replied with HTTP " + strconv.Itoa(result.HTTPStatus) + "."
		}
		writeJSON(response, http.StatusOK, checkView{HTTPStatus: result.HTTPStatus, Message: message})
		return
	}
	// An empty PDF is refused only after the service checks that the organization matches the token,
	// so this confirms the organization without storing anything.
	probe, err := w.probeOrganization(ctx, settings)
	if err != nil {
		writeJSON(response, http.StatusOK, checkView{Message: errNoResponse.Error()})
		return
	}
	if probe.HTTPStatus == http.StatusBadRequest && probe.Message == "Select a nonempty PDF file." {
		writeJSON(response, http.StatusOK, checkView{OK: true, HTTPStatus: http.StatusOK,
			Message: "Connected. The token is valid for this organization."})
		return
	}
	message := probe.Message
	if message == "" {
		message = "The service replied with HTTP " + strconv.Itoa(probe.HTTPStatus) + "."
	}
	writeJSON(response, http.StatusOK, checkView{HTTPStatus: probe.HTTPStatus, Message: message})
}

func (w *Web) probeOrganization(ctx context.Context, settings Settings) (Response, error) {
	empty, err := createEmptyFile(w.Agent.TempDir)
	if err != nil {
		return Response{}, err
	}
	defer os.Remove(empty)
	return w.Agent.Client.Upload(ctx, settings, KindPDF, empty, "connection-check.pdf")
}

func createEmptyFile(dir string) (string, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	file, err := os.CreateTemp(dir, "check-*.pdf")
	if err != nil {
		return "", err
	}
	return file.Name(), file.Close()
}

func (w *Web) uploads(response http.ResponseWriter, request *http.Request) {
	uploads, err := w.Agent.Store.Recent(request.Context(), 100)
	if err != nil {
		writeError(response, err)
		return
	}
	if uploads == nil {
		uploads = []Upload{}
	}
	writeJSON(response, http.StatusOK, uploads)
}

func (w *Web) retry(response http.ResponseWriter, request *http.Request) {
	id, err := strconv.ParseInt(request.PathValue("id"), 10, 64)
	if err != nil {
		writeError(response, badRequest("Upload not found."))
		return
	}
	changed, err := w.Agent.Store.Retry(request.Context(), id, w.Agent.Now())
	if err != nil {
		writeError(response, err)
		return
	}
	if !changed {
		writeJSON(response, http.StatusConflict, map[string]string{"message": "Only uploads that have not succeeded can be retried."})
		return
	}
	w.Agent.Wake()
	writeJSON(response, http.StatusOK, map[string]bool{"ok": true})
}

type requestError struct{ message string }

func (e requestError) Error() string { return e.message }

func badRequest(message string) error { return requestError{message} }

func writeError(response http.ResponseWriter, err error) {
	var invalid requestError
	if errors.As(err, &invalid) {
		writeJSON(response, http.StatusBadRequest, map[string]string{"message": invalid.message})
		return
	}
	writeJSON(response, http.StatusInternalServerError, map[string]string{"message": "The agent could not complete the request."})
}

func writeJSON(response http.ResponseWriter, status int, body any) {
	response.Header().Set("Content-Type", "application/json; charset=utf-8")
	response.WriteHeader(status)
	json.NewEncoder(response).Encode(body)
}
