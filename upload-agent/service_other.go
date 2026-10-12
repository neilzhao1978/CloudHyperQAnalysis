//go:build !windows

package main

import "errors"

// The agent targets Windows; other systems can use "run" for development and tests.
var errWindowsOnly = errors.New("service commands are available only on Windows; use run")

func defaultDataDir() string { return "data" }

func runningAsService() bool { return false }

func runService(options) error { return errWindowsOnly }

func installService(options) error { return errWindowsOnly }

func uninstallService() error { return errWindowsOnly }

func startService() error { return errWindowsOnly }

func stopService() error { return errWindowsOnly }
