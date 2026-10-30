package agent

import (
	"bytes"
	"context"
	"errors"
	"io/fs"
	"log"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

// Agent watches the configured folders and uploads stable, correctly named recordings.
type Agent struct {
	Store     *Store
	Client    *Client
	Log       *log.Logger
	TempDir   string           // Where ZIPs and staged PDFs are written before upload.
	StableFor time.Duration    // How long a file's size and modification time must stay unchanged.
	Interval  time.Duration    // Time between scans.
	Now       func() time.Time // Replaceable in tests.

	mu           sync.Mutex
	observed     map[string]observation
	skipped      []Skipped
	skippedTotal int
	lastScan     time.Time
	problems     map[string]string // Folder -> error from the latest scan.
	wake         chan struct{}
}

type observation struct {
	size     int64
	modTime  time.Time
	since    time.Time
	today    bool // Saved on the day the agent first saw this version.
	checked  bool // For older files: whether the database was consulted.
	recorded bool
}

// Skipped is a recording-like file the agent will not upload, with the reason.
type Skipped struct {
	Path     string `json:"path"`
	FileName string `json:"fileName"`
	Reason   string `json:"reason"`
}

// ScanState summarizes the latest scan for the web UI.
type ScanState struct {
	LastScan     *time.Time        `json:"lastScan"`
	Problems     map[string]string `json:"problems"`
	Skipped      []Skipped         `json:"skipped"`
	SkippedTotal int               `json:"skippedTotal"`
}

// Messages for files that are skipped or cannot be sent. They are fixed so the UI can translate them.
const (
	reasonName      = "The name must be patientName-yyyyMMdd-HHmmss-age岁-gender or patientName-yyyyMMdd-HHmmss-gender-age岁, ending in .xml or .pdf and using 男 or 女."
	reasonEmpty     = "The file is empty."
	reasonPDFSize   = "PDF exceeds 200 MB."
	reasonXMLSize   = "Expanded ZIP exceeds the size limit."
	reasonNotPDF    = "The file is not a PDF."
	reasonOld       = "The file was saved before today; only files saved today are uploaded."
	messageMissing  = "The file was moved or deleted before it was uploaded."
	folderMissing   = "The folder does not exist or cannot be read by the agent's account."
	maxSkippedShown = 200
)

func New(store *Store, client *Client, logger *log.Logger, tempDir string) *Agent {
	return &Agent{Store: store, Client: client, Log: logger, TempDir: tempDir, StableFor: 10 * time.Second,
		Interval: 5 * time.Second, Now: time.Now, observed: map[string]observation{}, wake: make(chan struct{}, 1)}
}

// Wake runs a scan and upload pass soon, for example after settings change.
func (a *Agent) Wake() {
	select {
	case a.wake <- struct{}{}:
	default:
	}
}

// Run scans and uploads until ctx is canceled.
func (a *Agent) Run(ctx context.Context) error {
	if err := os.MkdirAll(a.TempDir, 0o700); err != nil {
		return err
	}
	if err := a.Store.RecoverInterrupted(ctx, a.Now()); err != nil {
		return err
	}
	ticker := time.NewTicker(a.Interval)
	defer ticker.Stop()
	for {
		a.Pass(ctx)
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
		case <-a.wake:
		}
	}
}

// Pass runs one scan followed by the uploads that are due.
func (a *Agent) Pass(ctx context.Context) {
	settings, err := a.Store.Settings(ctx)
	if err != nil {
		a.Log.Printf("read settings: %v", err)
		return
	}
	a.Scan(ctx, settings)
	if settings.Ready() {
		a.UploadDue(ctx, settings)
	}
}

// Scan records files whose name is valid and whose size has stopped changing.
func (a *Agent) Scan(ctx context.Context, settings Settings) {
	now := a.Now()
	present := map[string]bool{}
	problems := map[string]string{}
	var skipped []Skipped
	for _, root := range settings.Folders() {
		if info, err := os.Stat(root); err != nil || !info.IsDir() {
			problems[root] = folderMissing
			continue
		}
		filepath.WalkDir(root, func(path string, entry fs.DirEntry, err error) error {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			if err != nil {
				return nil // Unreadable subfolders are skipped; the next scan tries again.
			}
			if entry.IsDir() {
				if path != root && !settings.IncludeSubfolders {
					return filepath.SkipDir
				}
				return nil
			}
			extension := strings.ToLower(filepath.Ext(path))
			if !entry.Type().IsRegular() || (extension != ".xml" && extension != ".pdf") {
				return nil
			}
			present[path] = true
			if reason := a.consider(ctx, path, entry, now); reason != "" {
				skipped = append(skipped, Skipped{Path: path, FileName: entry.Name(), Reason: reason})
			}
			return nil
		})
	}
	sort.Slice(skipped, func(i, j int) bool { return skipped[i].Path < skipped[j].Path })
	total := len(skipped)
	if len(skipped) > maxSkippedShown {
		skipped = skipped[:maxSkippedShown]
	}
	a.mu.Lock()
	for path := range a.observed {
		if !present[path] {
			delete(a.observed, path)
		}
	}
	a.skipped, a.skippedTotal, a.problems, a.lastScan = skipped, total, problems, now
	a.mu.Unlock()
}

// consider handles one candidate file and returns a reason when it will never be uploaded as it is.
func (a *Agent) consider(ctx context.Context, path string, entry fs.DirEntry, now time.Time) string {
	recording, err := ParseFileName(entry.Name())
	if err != nil {
		return reasonName
	}
	info, err := entry.Info()
	if err != nil {
		return ""
	}
	switch {
	case info.Size() == 0:
		return reasonEmpty
	case recording.Kind == KindPDF && info.Size() > maxUploadBytes:
		return reasonPDFSize
	case recording.Kind == KindXML && info.Size() > maxExpandedBytes:
		return reasonXMLSize
	}
	a.mu.Lock()
	current, known := a.observed[path]
	changed := !known || current.size != info.Size() || !current.modTime.Equal(info.ModTime())
	if changed {
		// New or still changing: wait until it stays the same for StableFor. Whether it was saved today
		// is decided now, so a file saved just before midnight still qualifies once it settles.
		current = observation{size: info.Size(), modTime: info.ModTime(), since: now, today: sameDay(savedTime(info), now)}
		a.observed[path] = current
	}
	a.mu.Unlock()
	if current.recorded {
		return ""
	}
	if !current.today {
		return a.older(ctx, path, info, current, now)
	}
	if changed || now.Sub(current.since) < a.StableFor {
		return ""
	}
	seen, err := a.Store.Seen(ctx, path, info.Size(), info.ModTime(), now)
	if err != nil {
		a.Log.Printf("check %s: %v", path, err)
		return ""
	}
	if !seen {
		sha, head, err := hashFile(path)
		if err != nil {
			return "" // Usually still locked by the program writing it.
		}
		if recording.Kind == KindPDF && !bytes.HasPrefix(head, []byte("%PDF-")) {
			return reasonNotPDF
		}
		if err := a.Store.Record(ctx, recording.Kind, entry.Name(), sha, path, info.Size(), info.ModTime(), now); err != nil {
			a.Log.Printf("record %s: %v", path, err)
			return ""
		}
		a.Log.Printf("found %s (%d bytes)", path, info.Size())
	}
	a.mu.Lock()
	current.recorded = true
	a.observed[path] = current
	a.mu.Unlock()
	return ""
}

// older handles a file saved before today. It is skipped, unless this version was recorded on the day it
// was saved: then it is not reported, and it is still uploaded if that has not happened yet.
func (a *Agent) older(ctx context.Context, path string, info fs.FileInfo, current observation, now time.Time) string {
	if !current.checked {
		seen, err := a.Store.Seen(ctx, path, info.Size(), info.ModTime(), now)
		if err != nil {
			a.Log.Printf("check %s: %v", path, err)
			return ""
		}
		current.checked, current.recorded = true, seen
		a.mu.Lock()
		a.observed[path] = current
		a.mu.Unlock()
	}
	if current.recorded {
		return ""
	}
	return reasonOld
}

// sameDay compares calendar dates in the computer's time zone.
func sameDay(first, second time.Time) bool {
	y1, m1, d1 := first.Local().Date()
	y2, m2, d2 := second.Local().Date()
	return y1 == y2 && m1 == m2 && d1 == d2
}

// UploadDue sends every upload whose next attempt time has passed.
func (a *Agent) UploadDue(ctx context.Context, settings Settings) {
	for ctx.Err() == nil {
		due, err := a.Store.Due(ctx, a.Now(), 20)
		if err != nil {
			a.Log.Printf("list due uploads: %v", err)
			return
		}
		if len(due) == 0 {
			return
		}
		for _, upload := range due {
			if ctx.Err() != nil {
				return
			}
			a.uploadOne(ctx, settings, upload)
		}
	}
}

func (a *Agent) uploadOne(ctx context.Context, settings Settings, upload Upload) {
	now := a.Now()
	if err := a.Store.StartAttempt(ctx, upload.ID, settings, now); err != nil {
		a.Log.Printf("start upload %d: %v", upload.ID, err)
		return
	}
	outcome := a.attempt(ctx, settings, upload, now)
	if ctx.Err() != nil {
		return // Shutting down: RecoverInterrupted makes it due again at the next start.
	}
	if err := a.Store.Finish(ctx, upload.ID, outcome, a.Now()); err != nil {
		a.Log.Printf("record upload %d: %v", upload.ID, err)
		return
	}
	if outcome.Status == StatusUploaded {
		a.Log.Printf("uploaded %s (exam %s)", upload.FileName, outcome.ExamID)
	} else if outcome.Status != StatusWaiting {
		a.Log.Printf("upload of %s: %s: %s", upload.FileName, outcome.Status, outcome.Message)
	}
}

func (a *Agent) attempt(ctx context.Context, settings Settings, upload Upload, now time.Time) Outcome {
	var file string
	var waveforms []string
	var err error
	if upload.Kind == KindXML {
		file, waveforms, err = packageXML(upload.Path, upload.SHA256, a.TempDir, a.StableFor, now)
	} else {
		file, err = stagePDF(upload.Path, upload.SHA256, a.TempDir)
	}
	var wait waitError
	var reject rejectError
	switch {
	case errors.As(err, &wait):
		return Outcome{Status: StatusWaiting, Message: wait.message, NextAttemptAt: now.Add(30 * time.Second)}
	case errors.As(err, &reject):
		return Outcome{Status: StatusRejected, Message: reject.message}
	case errors.Is(err, errChanged):
		return Outcome{Status: StatusMissing, Message: err.Error()}
	case errors.Is(err, fs.ErrNotExist):
		return Outcome{Status: StatusMissing, Message: messageMissing}
	case err != nil:
		a.Log.Printf("prepare %s: %v", upload.Path, err)
		return Outcome{Status: StatusRetry, Message: "The file could not be read; it may still be in use.",
			NextAttemptAt: now.Add(retryDelay(upload.Attempts + 1))}
	}
	defer os.Remove(file)
	uploadName := upload.FileName
	if upload.Kind == KindXML {
		uploadName = strings.TrimSuffix(upload.FileName, filepath.Ext(upload.FileName)) + ".zip"
	}
	response, err := a.Client.Upload(ctx, settings, upload.Kind, file, uploadName)
	if err != nil {
		if ctx.Err() == nil {
			a.Log.Printf("upload %s: %v", upload.FileName, err)
		}
		return Outcome{Status: StatusRetry, Message: errNoResponse.Error(), CountsAttempt: true,
			NextAttemptAt: now.Add(retryDelay(upload.Attempts + 1)), Waveforms: strings.Join(waveforms, ", ")}
	}
	outcome := classify(response, upload.Attempts+1, now)
	outcome.Waveforms = strings.Join(waveforms, ", ")
	return outcome
}

// State returns the latest scan results.
func (a *Agent) State() ScanState {
	a.mu.Lock()
	defer a.mu.Unlock()
	state := ScanState{Problems: map[string]string{}, Skipped: append([]Skipped{}, a.skipped...), SkippedTotal: a.skippedTotal}
	for folder, problem := range a.problems {
		state.Problems[folder] = problem
	}
	if !a.lastScan.IsZero() {
		last := a.lastScan
		state.LastScan = &last
	}
	return state
}
