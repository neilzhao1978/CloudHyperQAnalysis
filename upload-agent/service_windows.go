//go:build windows

package main

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"time"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/svc"
	"golang.org/x/sys/windows/svc/eventlog"
	"golang.org/x/sys/windows/svc/mgr"
)

func defaultDataDir() string {
	programData := os.Getenv("ProgramData")
	if programData == "" {
		programData = `C:\ProgramData`
	}
	return filepath.Join(programData, serviceName)
}

func runningAsService() bool {
	service, err := svc.IsWindowsService()
	return err == nil && service
}

func runService(opts options) error {
	return svc.Run(serviceName, &handler{opts: opts})
}

type handler struct{ opts options }

func (h *handler) Execute(_ []string, requests <-chan svc.ChangeRequest, status chan<- svc.Status) (bool, uint32) {
	status <- svc.Status{State: svc.StartPending}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- run(ctx, h.opts, false) }()
	status <- svc.Status{State: svc.Running, Accepts: svc.AcceptStop | svc.AcceptShutdown}
	for {
		select {
		case err := <-done:
			// Startup failures (port in use, unwritable data folder) also go to the Windows event log.
			if err != nil {
				if events, openErr := eventlog.Open(serviceName); openErr == nil {
					events.Error(1, err.Error())
					events.Close()
				}
				return true, 1 // A service-specific exit code lets the recovery actions restart it.
			}
			return false, 0
		case request := <-requests:
			switch request.Cmd {
			case svc.Interrogate:
				status <- request.CurrentStatus
			case svc.Stop, svc.Shutdown:
				status <- svc.Status{State: svc.StopPending}
				cancel()
				select {
				case <-done:
				case <-time.After(20 * time.Second):
				}
				return false, 0
			}
		}
	}
}

func connect() (*mgr.Mgr, error) {
	manager, err := mgr.Connect()
	if errors.Is(err, windows.ERROR_ACCESS_DENIED) {
		return nil, errors.New("access denied: run this command from an administrator Command Prompt or PowerShell")
	}
	return manager, err
}

func installService(opts options) error {
	executable, err := os.Executable()
	if err != nil {
		return err
	}
	if executable, err = filepath.Abs(executable); err != nil {
		return err
	}
	dataDir, err := filepath.Abs(opts.dataDir)
	if err != nil {
		return err
	}
	manager, err := connect()
	if err != nil {
		return err
	}
	defer manager.Disconnect()
	if existing, err := manager.OpenService(serviceName); err == nil {
		existing.Close()
		return fmt.Errorf("%s is already installed; run uninstall first to change its settings", serviceName)
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return fmt.Errorf("create data folder: %w", err)
	}
	if err := restrictFolder(dataDir); err != nil {
		fmt.Fprintf(os.Stderr, "warning: could not restrict %s to SYSTEM and Administrators: %v\n", dataDir, err)
	}
	service, err := manager.CreateService(serviceName, executable, mgr.Config{
		DisplayName: displayName, Description: description,
		StartType: mgr.StartAutomatic, DelayedAutoStart: true,
	}, "-data", dataDir, "-listen", opts.listen)
	if err != nil {
		return fmt.Errorf("create service: %w", err)
	}
	defer service.Close()
	restart := []mgr.RecoveryAction{
		{Type: mgr.ServiceRestart, Delay: 10 * time.Second},
		{Type: mgr.ServiceRestart, Delay: 10 * time.Second},
		{Type: mgr.ServiceRestart, Delay: time.Minute},
	}
	if err := service.SetRecoveryActions(restart, uint32((24 * time.Hour).Seconds())); err != nil {
		fmt.Fprintf(os.Stderr, "warning: could not set automatic restart: %v\n", err)
	}
	if err := eventlog.InstallAsEventCreate(serviceName, eventlog.Error|eventlog.Warning|eventlog.Info); err != nil {
		fmt.Fprintf(os.Stderr, "warning: could not register the event log source: %v\n", err)
	}
	fmt.Printf("Installed %s.\n  Program: %s\n  Data:    %s\n  Web UI:  http://localhost:%s/\nStart it with: %s start\n",
		displayName, executable, dataDir, port(opts.listen), filepath.Base(executable))
	return nil
}

// restrictFolder limits the data folder, which holds the API token, to SYSTEM and Administrators.
func restrictFolder(dir string) error {
	descriptor, err := windows.SecurityDescriptorFromString("D:P(A;OICI;FA;;;SY)(A;OICI;FA;;;BA)")
	if err != nil {
		return err
	}
	dacl, _, err := descriptor.DACL()
	if err != nil {
		return err
	}
	return windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT,
		windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, dacl, nil)
}

func uninstallService() error {
	manager, err := connect()
	if err != nil {
		return err
	}
	defer manager.Disconnect()
	service, err := manager.OpenService(serviceName)
	if err != nil {
		return fmt.Errorf("%s is not installed", serviceName)
	}
	defer service.Close()
	if status, err := service.Query(); err == nil && status.State != svc.Stopped {
		if err := waitForStop(service); err != nil {
			fmt.Fprintf(os.Stderr, "warning: %v\n", err)
		}
	}
	if err := service.Delete(); err != nil {
		return fmt.Errorf("remove service: %w", err)
	}
	eventlog.Remove(serviceName)
	fmt.Printf("Removed %s. Its data folder is kept.\n", displayName)
	return nil
}

func startService() error {
	manager, err := connect()
	if err != nil {
		return err
	}
	defer manager.Disconnect()
	service, err := manager.OpenService(serviceName)
	if err != nil {
		return fmt.Errorf("%s is not installed; run install first", serviceName)
	}
	defer service.Close()
	if err := service.Start(); err != nil {
		return fmt.Errorf("start service: %w", err)
	}
	fmt.Printf("Started %s.\n", displayName)
	return nil
}

func stopService() error {
	manager, err := connect()
	if err != nil {
		return err
	}
	defer manager.Disconnect()
	service, err := manager.OpenService(serviceName)
	if err != nil {
		return fmt.Errorf("%s is not installed", serviceName)
	}
	defer service.Close()
	if err := waitForStop(service); err != nil {
		return err
	}
	fmt.Printf("Stopped %s.\n", displayName)
	return nil
}

func waitForStop(service *mgr.Service) error {
	status, err := service.Control(svc.Stop)
	if err != nil {
		return fmt.Errorf("stop service: %w", err)
	}
	deadline := time.Now().Add(30 * time.Second)
	for status.State != svc.Stopped {
		if time.Now().After(deadline) {
			return errors.New("the service did not stop within 30 seconds")
		}
		time.Sleep(300 * time.Millisecond)
		if status, err = service.Query(); err != nil {
			return err
		}
	}
	return nil
}
