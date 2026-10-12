//go:build windows

package agent

import (
	"io/fs"
	"syscall"
	"time"
)

// savedTime is when the file was last saved to this disk: the later of its creation and modification
// times. A copied file keeps its original modification time but gets a new creation time.
func savedTime(info fs.FileInfo) time.Time {
	saved := info.ModTime()
	if data, ok := info.Sys().(*syscall.Win32FileAttributeData); ok {
		if created := time.Unix(0, data.CreationTime.Nanoseconds()); created.After(saved) {
			saved = created
		}
	}
	return saved
}
