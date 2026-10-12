//go:build windows

package agent

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

// A file copied today keeps its old modification time but is still saved today.
func TestSavedTimeUsesCreationTimeOfCopies(t *testing.T) {
	path := filepath.Join(t.TempDir(), "copy.pdf")
	if err := os.WriteFile(path, []byte("%PDF-1.7"), 0o644); err != nil {
		t.Fatal(err)
	}
	old := time.Now().AddDate(0, 0, -30)
	if err := os.Chtimes(path, old, old); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if saved := savedTime(info); time.Since(saved) > time.Minute {
		t.Fatalf("saved %v, want the creation time", saved)
	}
}
