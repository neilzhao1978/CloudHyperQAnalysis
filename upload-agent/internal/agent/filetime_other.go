//go:build !windows

package agent

import (
	"io/fs"
	"time"
)

// savedTime is the modification time here: creation time is not portable outside Windows, which the
// agent targets. Development builds on other systems use it to exercise the same rules.
func savedTime(info fs.FileInfo) time.Time { return info.ModTime() }
