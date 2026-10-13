package agent

import (
	"archive/zip"
	"bytes"
	"context"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

const (
	testOrgID = "5d0f6c1e-8f4b-4a57-b1c3-0e2b9f4d7a21"
	testToken = "token-0123456789"
	xmlName   = "周海宁-20260930-103307-45岁-男.XML"
	pdfName   = "周海宁-20260930-103307-45岁-男.pdf"
)

// fakeService checks the token and organization like the service, then answers with reply.
type fakeService struct {
	mu       sync.Mutex
	requests []received
	reply    func(received) (int, string)
}

type received struct {
	path, authorization, orgID, recordingType, fileName, contentType string
	hasType                                                          bool
	file                                                             []byte
}

func acceptAll(request received) (int, string) {
	if request.path == "/api/jobs" {
		return 202, `{"job":{"id":"job-1","examId":"exam-1","status":"QUEUED"},"inputs":[],"outputs":[]}`
	}
	return 202, `{"id":"pdf-1","examId":"exam-1","status":"WAITING_XML"}`
}

func newFakeService(t *testing.T) (*fakeService, *httptest.Server) {
	service := &fakeService{reply: acceptAll}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.Header.Get("Authorization") != "Bearer "+testToken {
			w.WriteHeader(401)
			io.WriteString(w, `{"message":"A valid bearer token is required."}`)
			return
		}
		if r.Method == http.MethodGet && r.URL.Path == "/api/jobs" {
			io.WriteString(w, "[]")
			return
		}
		if err := r.ParseMultipartForm(32 << 20); err != nil {
			t.Errorf("multipart: %v", err)
			w.WriteHeader(400)
			return
		}
		if r.FormValue("orgId") != testOrgID {
			w.WriteHeader(403)
			io.WriteString(w, `{"message":"The selected organization is not available to this token."}`)
			return
		}
		file, header, err := r.FormFile("file")
		if err != nil {
			t.Errorf("file part: %v", err)
			w.WriteHeader(400)
			return
		}
		data, _ := io.ReadAll(file)
		if len(data) == 0 {
			w.WriteHeader(400)
			io.WriteString(w, `{"message":"Select a nonempty PDF file."}`)
			return
		}
		_, hasType := r.MultipartForm.Value["type"]
		request := received{path: r.URL.Path, authorization: r.Header.Get("Authorization"), orgID: r.FormValue("orgId"),
			recordingType: r.FormValue("type"), hasType: hasType, fileName: header.Filename,
			contentType: header.Header.Get("Content-Type"), file: data}
		service.mu.Lock()
		service.requests = append(service.requests, request)
		reply := service.reply
		service.mu.Unlock()
		status, body := reply(request)
		w.WriteHeader(status)
		io.WriteString(w, body)
	}))
	t.Cleanup(server.Close)
	return service, server
}

func (s *fakeService) received() []received {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]received{}, s.requests...)
}

func (s *fakeService) setReply(reply func(received) (int, string)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.reply = reply
}

type harness struct {
	t                *testing.T
	agent            *Agent
	service          *fakeService
	server           *httptest.Server
	clock            time.Time
	folder1, folder2 string
}

func newHarness(t *testing.T) *harness {
	t.Helper()
	store, err := OpenStore(filepath.Join(t.TempDir(), "agent.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { store.Close() })
	service, server := newFakeService(t)
	// Midday, so tests that advance the clock by minutes or an hour stay on the same calendar day.
	now := time.Now()
	noon := time.Date(now.Year(), now.Month(), now.Day(), 12, 0, 0, 0, time.Local)
	h := &harness{t: t, service: service, server: server, clock: noon, folder1: t.TempDir(), folder2: t.TempDir()}
	h.agent = New(store, NewClient("test"), log.New(io.Discard, "", 0), filepath.Join(t.TempDir(), "tmp"))
	h.agent.Now = func() time.Time { return h.clock }
	os.MkdirAll(h.agent.TempDir, 0o700)
	h.save(Settings{ServerURL: server.URL, OrgID: testOrgID, OrgName: "Test Clinic", Token: testToken,
		Folder1: h.folder1, Folder2: h.folder2, IncludeSubfolders: true})
	return h
}

func (h *harness) save(settings Settings) {
	if err := h.agent.Store.SaveSettings(context.Background(), settings, h.clock); err != nil {
		h.t.Fatal(err)
	}
}

// write saves a file as of the harness clock, so "saved today" follows the test's clock.
func (h *harness) write(dir, name, content string) string {
	h.t.Helper()
	path := write(h.t, dir, name, content)
	if err := os.Chtimes(path, h.clock, h.clock); err != nil {
		h.t.Fatal(err)
	}
	return path
}

func (h *harness) pass(advance time.Duration) {
	h.clock = h.clock.Add(advance)
	h.agent.Pass(context.Background())
}

// settle runs a scan, then another once files have been unchanged for longer than StableFor.
func (h *harness) settle() {
	h.pass(0)
	h.pass(11 * time.Second)
}

func (h *harness) uploads() map[string]Upload {
	recent, err := h.agent.Store.Recent(context.Background(), 100)
	if err != nil {
		h.t.Fatal(err)
	}
	byPath := map[string]Upload{}
	for _, upload := range recent {
		byPath[upload.Path] = upload
	}
	return byPath
}

func (h *harness) upload(path string) Upload {
	upload, ok := h.uploads()[path]
	if !ok {
		h.t.Fatalf("no upload recorded for %s", path)
	}
	return upload
}

func TestUploadsStableFilesOnceWithTokenAndOrganization(t *testing.T) {
	h := newHarness(t)
	xmlPath := h.write(h.folder1, xmlName, "<r><effectiveTime/></r>")
	pdfPath := h.write(h.folder2, "2026-09/"+pdfName, "%PDF-1.7 source")
	h.write(h.folder1, "report.xml", "<r/>")
	h.write(h.folder1, "张三-20260930-103307-45岁-男.pdf", "")
	h.write(h.folder1, "李四-20260930-103307-45岁-女.pdf", "not a pdf")
	h.write(h.folder1, "notes.txt", "ignored")

	h.pass(0)
	if got := h.service.received(); len(got) != 0 {
		t.Fatalf("uploaded before the files were stable: %v", got)
	}
	h.pass(11 * time.Second)
	requests := h.service.received()
	if len(requests) != 2 {
		t.Fatalf("got %d requests, want 2", len(requests))
	}
	jobs, pdfs := requests[0], requests[1]
	if jobs.path != "/api/jobs" {
		jobs, pdfs = pdfs, jobs
	}
	if jobs.path != "/api/jobs" || jobs.authorization != "Bearer "+testToken || jobs.orgID != testOrgID ||
		jobs.recordingType != "AUTO" || jobs.fileName != "周海宁-20260930-103307-45岁-男.zip" || jobs.contentType != "application/zip" {
		t.Errorf("XML request %+v", jobs)
	}
	if entries := zipEntries(t, jobs.file); len(entries) != 1 || entries[xmlName] != "<r><effectiveTime/></r>" {
		t.Errorf("ZIP entries %v", entries)
	}
	if pdfs.path != "/api/pdfs" || pdfs.orgID != testOrgID || pdfs.hasType || pdfs.fileName != pdfName ||
		pdfs.contentType != "application/pdf" || string(pdfs.file) != "%PDF-1.7 source" {
		t.Errorf("PDF request %+v", pdfs)
	}
	xmlUpload, pdfUpload := h.upload(xmlPath), h.upload(pdfPath)
	if xmlUpload.Status != StatusUploaded || xmlUpload.JobID != "job-1" || xmlUpload.ExamID != "exam-1" ||
		xmlUpload.ServerStatus != "QUEUED" || xmlUpload.OrgName != "Test Clinic" || xmlUpload.Attempts != 1 || xmlUpload.UploadedAt == nil {
		t.Errorf("XML upload %+v", xmlUpload)
	}
	if pdfUpload.Status != StatusUploaded || pdfUpload.PdfID != "pdf-1" || pdfUpload.ServerStatus != "WAITING_XML" {
		t.Errorf("PDF upload %+v", pdfUpload)
	}
	reasons := map[string]string{}
	for _, skipped := range h.agent.State().Skipped {
		reasons[skipped.FileName] = skipped.Reason
	}
	want := map[string]string{"report.xml": reasonName, "张三-20260930-103307-45岁-男.pdf": reasonEmpty,
		"李四-20260930-103307-45岁-女.pdf": reasonNotPDF}
	if len(reasons) != len(want) {
		t.Errorf("skipped %v", reasons)
	}
	for name, reason := range want {
		if reasons[name] != reason {
			t.Errorf("%s skipped with %q, want %q", name, reasons[name], reason)
		}
	}

	// Rescanning and an identical copy in another folder do not upload again.
	h.pass(time.Minute)
	h.write(h.folder1, pdfName, "%PDF-1.7 source")
	h.settle()
	if got := len(h.service.received()); got != 2 {
		t.Fatalf("got %d requests after rescanning, want 2", got)
	}
	// A changed recording with the same name is a new version.
	h.write(h.folder1, xmlName, "<r><effectiveTime/><changed/></r>")
	h.settle()
	requests = h.service.received()
	if len(requests) != 3 || zipEntries(t, requests[2].file)[xmlName] != "<r><effectiveTime/><changed/></r>" {
		t.Fatalf("changed XML was not uploaded as a new version: %d requests", len(requests))
	}
	if recent, _ := h.agent.Store.Recent(context.Background(), 100); len(recent) != 3 {
		t.Fatalf("got %d upload records, want 3", len(recent))
	}
}

func TestServiceRepliesDecideBetweenRetryAndReject(t *testing.T) {
	h := newHarness(t)
	h.service.setReply(func(request received) (int, string) {
		if request.path == "/api/jobs" {
			return 400, `{"message":"The recording XML is malformed or contains external entities."}`
		}
		return 500, `{"message":"The request could not be completed."}`
	})
	xmlPath := h.write(h.folder1, xmlName, "<r>")
	pdfPath := h.write(h.folder2, pdfName, "%PDF-1.7")
	h.settle()
	rejected, retrying := h.upload(xmlPath), h.upload(pdfPath)
	if rejected.Status != StatusRejected || *rejected.HTTPStatus != 400 ||
		rejected.Message != "The recording XML is malformed or contains external entities." {
		t.Fatalf("XML %+v", rejected)
	}
	if retrying.Status != StatusRetry || *retrying.HTTPStatus != 500 || !retrying.NextAttemptAt.Equal(h.clock.Add(30*time.Second).Truncate(time.Millisecond)) {
		t.Fatalf("PDF %+v", retrying)
	}

	h.pass(20 * time.Second)
	if got := len(h.service.received()); got != 2 {
		t.Fatalf("retried before the backoff elapsed: %d requests", got)
	}
	h.pass(11 * time.Second)
	if got := len(h.service.received()); got != 3 {
		t.Fatalf("did not retry after 30 s: %d requests", got)
	}
	if retrying = h.upload(pdfPath); retrying.Attempts != 2 || !retrying.NextAttemptAt.Equal(h.clock.Add(time.Minute).Truncate(time.Millisecond)) {
		t.Fatalf("second backoff %+v", retrying)
	}

	// A wrong token is retried, and saving new settings makes it due at once.
	h.service.setReply(acceptAll)
	settings, _ := h.agent.Store.Settings(context.Background())
	settings.Token = "wrong"
	h.save(settings)
	h.pass(0)
	if retrying = h.upload(pdfPath); retrying.Status != StatusRetry || *retrying.HTTPStatus != 401 ||
		retrying.Message != "A valid bearer token is required." {
		t.Fatalf("wrong token %+v", retrying)
	}
	settings.Token = testToken
	h.save(settings)
	h.pass(0)
	if retrying = h.upload(pdfPath); retrying.Status != StatusUploaded || retrying.Message != "" {
		t.Fatalf("after fixing the token %+v", retrying)
	}

	// A rejected file waits for a person to retry it.
	h.pass(time.Hour)
	if h.upload(xmlPath).Status != StatusRejected {
		t.Fatal("rejected XML was retried automatically")
	}
	if changed, err := h.agent.Store.Retry(context.Background(), rejected.ID, h.clock); err != nil || !changed {
		t.Fatalf("retry: %v %v", changed, err)
	}
	h.pass(0)
	if uploaded := h.upload(xmlPath); uploaded.Status != StatusUploaded || uploaded.Attempts != 2 {
		t.Fatalf("after manual retry %+v", uploaded)
	}
}

func TestUnreachableServiceIsRetried(t *testing.T) {
	h := newHarness(t)
	h.server.Close()
	pdfPath := h.write(h.folder1, pdfName, "%PDF-1.7")
	h.settle()
	if upload := h.upload(pdfPath); upload.Status != StatusRetry || upload.HTTPStatus != nil ||
		upload.Message != "The service could not be reached." || upload.Attempts != 1 {
		t.Fatalf("%+v", upload)
	}
}

func TestFilesStillBeingWrittenAreNotUploaded(t *testing.T) {
	h := newHarness(t)
	xmlPath := h.write(h.folder1, xmlName, "<r>")
	h.pass(0)
	h.write(h.folder1, xmlName, "<r><more/>")
	h.pass(11 * time.Second)
	if got := len(h.service.received()); got != 0 {
		t.Fatalf("uploaded a growing file: %d requests", got)
	}
	h.pass(11 * time.Second)
	requests := h.service.received()
	if len(requests) != 1 || zipEntries(t, requests[0].file)[xmlName] != "<r><more/>" {
		t.Fatalf("expected the completed file once, got %d requests", len(requests))
	}
	if h.upload(xmlPath).Status != StatusUploaded {
		t.Fatal("not uploaded")
	}
}

func TestXMLWaitsForItsReferencedWaveform(t *testing.T) {
	h := newHarness(t)
	xmlPath := h.write(h.folder1, xmlName, `<r><value>waves\周海宁.ful</value></r>`)
	h.settle()
	if upload := h.upload(xmlPath); upload.Status != StatusWaiting || upload.Attempts != 0 ||
		upload.Message != "Waiting for the referenced waveform file waves/周海宁.ful." {
		t.Fatalf("%+v", upload)
	}
	waveform := h.write(h.folder1, "waves/周海宁.ful", "waveform")
	old := h.clock.Add(-time.Minute)
	os.Chtimes(waveform, old, old)
	h.pass(31 * time.Second)
	requests := h.service.received()
	if len(requests) != 1 {
		t.Fatalf("got %d requests", len(requests))
	}
	if entries := zipEntries(t, requests[0].file); entries["waves/周海宁.ful"] != "waveform" || len(entries) != 2 {
		t.Fatalf("ZIP entries %v", entries)
	}
	if upload := h.upload(xmlPath); upload.Status != StatusUploaded || upload.Waveforms != "waves/周海宁.ful" {
		t.Fatalf("%+v", upload)
	}
}

func TestMissingFileIsReportedAndUploadedWhenItReturns(t *testing.T) {
	h := newHarness(t)
	settings, _ := h.agent.Store.Settings(context.Background())
	withoutToken := settings
	withoutToken.Token = ""
	h.save(withoutToken)
	pdfPath := h.write(h.folder1, pdfName, "%PDF-1.7")
	h.settle()
	if upload := h.upload(pdfPath); upload.Status != StatusPending {
		t.Fatalf("recorded without uploading: %+v", upload)
	}
	os.Remove(pdfPath)
	h.save(settings)
	h.pass(0)
	if upload := h.upload(pdfPath); upload.Status != StatusMissing || upload.Message != messageMissing {
		t.Fatalf("%+v", upload)
	}
	h.write(h.folder1, pdfName, "%PDF-1.7")
	h.settle()
	if upload := h.upload(pdfPath); upload.Status != StatusUploaded {
		t.Fatalf("returned file %+v", upload)
	}
	if got := len(h.service.received()); got != 1 {
		t.Fatalf("got %d requests", got)
	}
}

func TestFoldersAreReportedWhenMissingAndSubfoldersCanBeExcluded(t *testing.T) {
	h := newHarness(t)
	settings, _ := h.agent.Store.Settings(context.Background())
	settings.Folder2 = filepath.Join(h.folder2, "absent")
	settings.IncludeSubfolders = false
	h.save(settings)
	h.write(h.folder1, "nested/"+pdfName, "%PDF-1.7")
	h.settle()
	if got := len(h.service.received()); got != 0 {
		t.Fatalf("uploaded from a subfolder: %d requests", got)
	}
	if problem := h.agent.State().Problems[settings.Folder2]; problem != folderMissing {
		t.Fatalf("problems %v", h.agent.State().Problems)
	}
}

func TestOnlyFilesSavedTodayAreUploaded(t *testing.T) {
	h := newHarness(t)
	// Windows keeps a new file's real creation time when Chtimes backdates its modification.
	// Use tomorrow as the test day so the backdated fixture is also old by creation time.
	h.clock = h.clock.AddDate(0, 0, 1)
	today := h.write(h.folder1, xmlName, "<r/>")
	yesterday := h.write(h.folder2, pdfName, "%PDF-1.7")
	old := h.clock.AddDate(0, 0, -1)
	os.Chtimes(yesterday, old, old)
	h.settle()
	requests := h.service.received()
	if len(requests) != 1 || requests[0].path != "/api/jobs" {
		t.Fatalf("got %d requests, want only today's XML", len(requests))
	}
	if h.upload(today).Status != StatusUploaded {
		t.Fatal("today's file was not uploaded")
	}
	if _, recorded := h.uploads()[yesterday]; recorded {
		t.Fatal("yesterday's file was recorded")
	}
	state := h.agent.State()
	if len(state.Skipped) != 1 || state.Skipped[0].Path != yesterday || state.Skipped[0].Reason != reasonOld || state.SkippedTotal != 1 {
		t.Fatalf("skipped %+v (total %d)", state.Skipped, state.SkippedTotal)
	}
	// Saving the file again today makes it today's file.
	h.write(h.folder2, pdfName, "%PDF-1.7 corrected")
	h.settle()
	if h.upload(yesterday).Status != StatusUploaded || len(h.agent.State().Skipped) != 0 {
		t.Fatalf("re-saved file: %+v", h.upload(yesterday))
	}
}

func TestFileSavedJustBeforeMidnightIsStillUploaded(t *testing.T) {
	h := newHarness(t)
	h.clock = time.Date(h.clock.Year(), h.clock.Month(), h.clock.Day(), 23, 59, 57, 0, time.Local)
	path := h.write(h.folder1, pdfName, "%PDF-1.7")
	h.pass(0)
	h.pass(11 * time.Second) // Now after midnight.
	if upload := h.upload(path); upload.Status != StatusUploaded {
		t.Fatalf("%+v", upload)
	}
}

func TestFilesRecordedOnTheirDayAreNotReportedOrDroppedLater(t *testing.T) {
	h := newHarness(t)
	settings, _ := h.agent.Store.Settings(context.Background())
	uploaded := h.write(h.folder1, xmlName, "<r/>")
	h.settle()
	withoutToken := settings
	withoutToken.Token = ""
	h.save(withoutToken)
	pending := h.write(h.folder2, pdfName, "%PDF-1.7")
	h.settle()
	if h.upload(pending).Status != StatusPending {
		t.Fatal("the PDF should wait for a token")
	}

	// The next day, after a restart, neither file is reported as old; the pending one is still sent.
	h.clock = h.clock.AddDate(0, 0, 1)
	h.agent = New(h.agent.Store, h.agent.Client, h.agent.Log, h.agent.TempDir)
	h.agent.Now = func() time.Time { return h.clock }
	h.save(settings)
	for _, advance := range []time.Duration{0, 11 * time.Second} {
		h.pass(advance)
		if skipped := h.agent.State().Skipped; len(skipped) != 0 {
			t.Fatalf("recorded files reported as skipped: %+v", skipped)
		}
	}
	if h.upload(pending).Status != StatusUploaded || h.upload(uploaded).Attempts != 1 {
		t.Fatalf("pending %+v, uploaded %+v", h.upload(pending), h.upload(uploaded))
	}
	if got := len(h.service.received()); got != 2 {
		t.Fatalf("got %d requests, want 2", got)
	}
}

func zipEntries(t *testing.T, data []byte) map[string]string {
	t.Helper()
	reader, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		t.Fatal(err)
	}
	entries := map[string]string{}
	for _, file := range reader.File {
		source, err := file.Open()
		if err != nil {
			t.Fatal(err)
		}
		content, _ := io.ReadAll(source)
		source.Close()
		entries[file.Name] = string(content)
	}
	return entries
}
