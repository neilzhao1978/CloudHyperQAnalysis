package agent

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strconv"
	"time"

	_ "modernc.org/sqlite" // Pure Go driver: the agent builds for Windows without cgo.
)

// Upload statuses. PENDING, RETRY, and WAITING rows are picked up by the uploader when due.
const (
	StatusPending   = "PENDING"   // Ready to upload.
	StatusUploading = "UPLOADING" // An attempt is in progress.
	StatusUploaded  = "UPLOADED"  // The service accepted the file (HTTP 202).
	StatusRetry     = "RETRY"     // Network, server, or token failure; retried with backoff.
	StatusWaiting   = "WAITING"   // The XML references a waveform file that is not ready yet.
	StatusRejected  = "REJECTED"  // The service or a local check refused the file; retried only on request.
	StatusMissing   = "MISSING"   // The file was moved, deleted, or changed before it was uploaded.
)

const schema = `
CREATE TABLE IF NOT EXISTS setting (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS upload (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    kind TEXT NOT NULL CHECK (kind IN ('XML', 'PDF')),
    file_name TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    path TEXT NOT NULL,
    size INTEGER NOT NULL,
    status TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    http_status INTEGER,
    message TEXT,
    org_id TEXT,
    org_name TEXT,
    job_id TEXT,
    exam_id TEXT,
    pdf_id TEXT,
    server_status TEXT,
    waveforms TEXT,
    created_at INTEGER NOT NULL,
    next_attempt_at INTEGER NOT NULL,
    last_attempt_at INTEGER,
    uploaded_at INTEGER,
    UNIQUE (file_name, sha256)
);
CREATE INDEX IF NOT EXISTS idx_upload_due ON upload(status, next_attempt_at);
-- Maps each observed file version to its upload, so rescans skip hashing unchanged files.
CREATE TABLE IF NOT EXISTS seen_file (
    path TEXT PRIMARY KEY,
    size INTEGER NOT NULL,
    mod_time INTEGER NOT NULL,
    upload_id INTEGER NOT NULL REFERENCES upload(id)
);
PRAGMA user_version = 1;
`

// Store persists settings and upload history in SQLite.
type Store struct {
	db *sql.DB
}

// Upload is one distinct file (name and content) and the outcome of sending it.
type Upload struct {
	ID            int64      `json:"id"`
	Kind          string     `json:"kind"`
	FileName      string     `json:"fileName"`
	SHA256        string     `json:"sha256"`
	Path          string     `json:"path"`
	Size          int64      `json:"size"`
	Status        string     `json:"status"`
	Attempts      int        `json:"attempts"`
	HTTPStatus    *int       `json:"httpStatus"`
	Message       string     `json:"message"`
	OrgID         string     `json:"orgId"`
	OrgName       string     `json:"orgName"`
	JobID         string     `json:"jobId"`
	ExamID        string     `json:"examId"`
	PdfID         string     `json:"pdfId"`
	ServerStatus  string     `json:"serverStatus"`
	Waveforms     string     `json:"waveforms"`
	CreatedAt     time.Time  `json:"createdAt"`
	NextAttemptAt time.Time  `json:"nextAttemptAt"`
	LastAttemptAt *time.Time `json:"lastAttemptAt"`
	UploadedAt    *time.Time `json:"uploadedAt"`
}

// OpenStore opens (and creates if needed) the agent database.
func OpenStore(path string) (*Store, error) {
	// A plain path (not a file: URI), so Windows backslashes and drive letters need no escaping.
	dsn := path + "?_pragma=busy_timeout(10000)&_pragma=journal_mode(WAL)&_pragma=foreign_keys(1)"
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, err
	}
	// One connection serializes writers; the agent's write rate is tiny.
	db.SetMaxOpenConns(1)
	if _, err := db.Exec(schema); err != nil {
		db.Close()
		return nil, fmt.Errorf("initialize database %s: %w", path, err)
	}
	return &Store{db: db}, nil
}

func (s *Store) Close() error { return s.db.Close() }

// Settings loads the configuration entered in the web UI.
func (s *Store) Settings(ctx context.Context) (Settings, error) {
	rows, err := s.db.QueryContext(ctx, "SELECT key, value FROM setting")
	if err != nil {
		return Settings{}, err
	}
	defer rows.Close()
	values := map[string]string{}
	for rows.Next() {
		var key, value string
		if err := rows.Scan(&key, &value); err != nil {
			return Settings{}, err
		}
		values[key] = value
	}
	if err := rows.Err(); err != nil {
		return Settings{}, err
	}
	settings := Settings{
		ServerURL: values["server_url"], OrgID: values["org_id"], OrgName: values["org_name"], Token: values["token"],
		Folder1: values["folder1"], Folder2: values["folder2"], IncludeSubfolders: values["include_subfolders"] != "false",
	}
	return settings, nil
}

// SaveSettings stores validated settings and makes failed uploads due again, since they may now succeed.
func (s *Store) SaveSettings(ctx context.Context, settings Settings, now time.Time) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	values := map[string]string{
		"server_url": settings.ServerURL, "org_id": settings.OrgID, "org_name": settings.OrgName,
		"token": settings.Token, "folder1": settings.Folder1, "folder2": settings.Folder2,
		"include_subfolders": strconv.FormatBool(settings.IncludeSubfolders),
	}
	for key, value := range values {
		if _, err := tx.ExecContext(ctx, "INSERT INTO setting(key, value) VALUES (?, ?) "+
			"ON CONFLICT(key) DO UPDATE SET value = excluded.value", key, value); err != nil {
			return err
		}
	}
	if _, err := tx.ExecContext(ctx, "UPDATE upload SET next_attempt_at = ? WHERE status = ?",
		millis(now), StatusRetry); err != nil {
		return err
	}
	return tx.Commit()
}

// Seen reports whether this exact file version (path, size, modification time) was already recorded.
func (s *Store) Seen(ctx context.Context, path string, size int64, modTime time.Time, now time.Time) (bool, error) {
	var uploadID int64
	err := s.db.QueryRowContext(ctx, "SELECT upload_id FROM seen_file WHERE path = ? AND size = ? AND mod_time = ?",
		path, size, modTime.UnixNano()).Scan(&uploadID)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	// A file that vanished before upload and has reappeared unchanged becomes due again.
	_, err = s.db.ExecContext(ctx, "UPDATE upload SET status = ?, path = ?, next_attempt_at = ?, message = NULL "+
		"WHERE id = ? AND status = ?", StatusPending, path, millis(now), uploadID, StatusMissing)
	return true, err
}

// Record registers a stable file version. Content already recorded under the same name is not uploaded twice.
func (s *Store) Record(ctx context.Context, kind, fileName, sha string, path string, size int64, modTime, now time.Time) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var id int64
	var status string
	err = tx.QueryRowContext(ctx, "SELECT id, status FROM upload WHERE file_name = ? AND sha256 = ?", fileName, sha).Scan(&id, &status)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		result, err := tx.ExecContext(ctx, "INSERT INTO upload(kind, file_name, sha256, path, size, status, created_at, next_attempt_at) "+
			"VALUES (?, ?, ?, ?, ?, ?, ?, ?)", kind, fileName, sha, path, size, StatusPending, millis(now), millis(now))
		if err != nil {
			return err
		}
		if id, err = result.LastInsertId(); err != nil {
			return err
		}
	case err != nil:
		return err
	case status == StatusMissing:
		if _, err := tx.ExecContext(ctx, "UPDATE upload SET status = ?, path = ?, next_attempt_at = ?, message = NULL WHERE id = ?",
			StatusPending, path, millis(now), id); err != nil {
			return err
		}
	}
	if _, err := tx.ExecContext(ctx, "INSERT INTO seen_file(path, size, mod_time, upload_id) VALUES (?, ?, ?, ?) "+
		"ON CONFLICT(path) DO UPDATE SET size = excluded.size, mod_time = excluded.mod_time, upload_id = excluded.upload_id",
		path, size, modTime.UnixNano(), id); err != nil {
		return err
	}
	return tx.Commit()
}

// RecoverInterrupted makes uploads that were in progress when the agent stopped due again.
func (s *Store) RecoverInterrupted(ctx context.Context, now time.Time) error {
	_, err := s.db.ExecContext(ctx, "UPDATE upload SET status = ?, next_attempt_at = ? WHERE status = ?",
		StatusPending, millis(now), StatusUploading)
	return err
}

// Due returns uploads whose next attempt time has passed, oldest first.
func (s *Store) Due(ctx context.Context, now time.Time, limit int) ([]Upload, error) {
	return s.query(ctx, "WHERE status IN (?, ?, ?) AND next_attempt_at <= ? ORDER BY next_attempt_at, id LIMIT ?",
		StatusPending, StatusRetry, StatusWaiting, millis(now), limit)
}

// Recent returns the latest uploads for the web UI.
func (s *Store) Recent(ctx context.Context, limit int) ([]Upload, error) {
	return s.query(ctx, "ORDER BY id DESC LIMIT ?", limit)
}

func (s *Store) Get(ctx context.Context, id int64) (Upload, error) {
	uploads, err := s.query(ctx, "WHERE id = ?", id)
	if err != nil {
		return Upload{}, err
	}
	if len(uploads) == 0 {
		return Upload{}, sql.ErrNoRows
	}
	return uploads[0], nil
}

// Counts returns the number of uploads in each status.
func (s *Store) Counts(ctx context.Context) (map[string]int, error) {
	rows, err := s.db.QueryContext(ctx, "SELECT status, COUNT(*) FROM upload GROUP BY status")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	counts := map[string]int{}
	for rows.Next() {
		var status string
		var count int
		if err := rows.Scan(&status, &count); err != nil {
			return nil, err
		}
		counts[status] = count
	}
	return counts, rows.Err()
}

// StartAttempt marks an upload as in progress and records which organization it is sent for.
func (s *Store) StartAttempt(ctx context.Context, id int64, settings Settings, now time.Time) error {
	_, err := s.db.ExecContext(ctx, "UPDATE upload SET status = ?, org_id = ?, org_name = ?, last_attempt_at = ? WHERE id = ?",
		StatusUploading, settings.OrgID, settings.OrgName, millis(now), id)
	return err
}

// Outcome is the result of one upload attempt.
type Outcome struct {
	Status        string
	HTTPStatus    *int
	Message       string
	CountsAttempt bool // False when the file was never sent (waiting, missing, local rejection).
	NextAttemptAt time.Time
	JobID         string
	ExamID        string
	PdfID         string
	ServerStatus  string
	Waveforms     string
}

func (s *Store) Finish(ctx context.Context, id int64, outcome Outcome, now time.Time) error {
	attempt := 0
	if outcome.CountsAttempt {
		attempt = 1
	}
	var uploadedAt any
	if outcome.Status == StatusUploaded {
		uploadedAt = millis(now)
	}
	next := outcome.NextAttemptAt
	if next.IsZero() {
		next = now
	}
	_, err := s.db.ExecContext(ctx, "UPDATE upload SET status = ?, attempts = attempts + ?, http_status = ?, message = ?, "+
		"next_attempt_at = ?, job_id = COALESCE(?, job_id), exam_id = COALESCE(?, exam_id), pdf_id = COALESCE(?, pdf_id), "+
		"server_status = COALESCE(?, server_status), waveforms = COALESCE(?, waveforms), uploaded_at = COALESCE(?, uploaded_at) "+
		"WHERE id = ?", outcome.Status, attempt, outcome.HTTPStatus, nullable(outcome.Message), millis(next),
		nullable(outcome.JobID), nullable(outcome.ExamID), nullable(outcome.PdfID), nullable(outcome.ServerStatus),
		nullable(outcome.Waveforms), uploadedAt, id)
	return err
}

// Retry makes a failed, rejected, waiting, or missing upload due now. It reports false for other statuses.
func (s *Store) Retry(ctx context.Context, id int64, now time.Time) (bool, error) {
	result, err := s.db.ExecContext(ctx, "UPDATE upload SET status = ?, next_attempt_at = ? WHERE id = ? AND status IN (?, ?, ?, ?)",
		StatusPending, millis(now), id, StatusRetry, StatusRejected, StatusWaiting, StatusMissing)
	if err != nil {
		return false, err
	}
	changed, err := result.RowsAffected()
	return changed == 1, err
}

func (s *Store) query(ctx context.Context, where string, args ...any) ([]Upload, error) {
	rows, err := s.db.QueryContext(ctx, "SELECT id, kind, file_name, sha256, path, size, status, attempts, http_status, "+
		"COALESCE(message, ''), COALESCE(org_id, ''), COALESCE(org_name, ''), COALESCE(job_id, ''), COALESCE(exam_id, ''), "+
		"COALESCE(pdf_id, ''), COALESCE(server_status, ''), COALESCE(waveforms, ''), created_at, next_attempt_at, "+
		"last_attempt_at, uploaded_at FROM upload "+where, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var uploads []Upload
	for rows.Next() {
		var upload Upload
		var httpStatus sql.NullInt64
		var created, next int64
		var last, uploaded sql.NullInt64
		if err := rows.Scan(&upload.ID, &upload.Kind, &upload.FileName, &upload.SHA256, &upload.Path, &upload.Size,
			&upload.Status, &upload.Attempts, &httpStatus, &upload.Message, &upload.OrgID, &upload.OrgName, &upload.JobID,
			&upload.ExamID, &upload.PdfID, &upload.ServerStatus, &upload.Waveforms, &created, &next, &last, &uploaded); err != nil {
			return nil, err
		}
		if httpStatus.Valid {
			status := int(httpStatus.Int64)
			upload.HTTPStatus = &status
		}
		upload.CreatedAt, upload.NextAttemptAt = time.UnixMilli(created), time.UnixMilli(next)
		upload.LastAttemptAt, upload.UploadedAt = optionalTime(last), optionalTime(uploaded)
		uploads = append(uploads, upload)
	}
	return uploads, rows.Err()
}

func millis(t time.Time) int64 { return t.UnixMilli() }

func optionalTime(value sql.NullInt64) *time.Time {
	if !value.Valid {
		return nil
	}
	t := time.UnixMilli(value.Int64)
	return &t
}

func nullable(value string) any {
	if value == "" {
		return nil
	}
	return value
}
