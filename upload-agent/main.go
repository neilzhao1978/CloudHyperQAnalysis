// Command upload-agent watches folders on a clinic computer and uploads HyperQ recordings to the analysis service.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"

	"github.com/lizhenhan111/CloudHyperQAnalysis/upload-agent/internal/agent"
)

const (
	version     = "1.0.0"
	serviceName = "HyperQUploadAgent"
	displayName = "HyperQ Upload Agent"
	description = "Uploads HyperQ recording XML and source PDF files from watched folders to the analysis service."
)

type options struct {
	dataDir string
	listen  string
}

func main() {
	var opts options
	flag.StringVar(&opts.dataDir, "data", defaultDataDir(), "folder for the database, log, and temporary files")
	flag.StringVar(&opts.listen, "listen", "127.0.0.1:9001", "address of the web UI; use 0.0.0.0:9001 to allow other computers")
	flag.Usage = usage
	flag.Parse()
	if flag.NArg() > 1 {
		usage()
		os.Exit(2)
	}
	command := flag.Arg(0)
	if command == "" {
		command = "run"
		if runningAsService() {
			command = "service"
		}
	}
	if err := execute(command, opts); err != nil {
		fmt.Fprintln(os.Stderr, "upload-agent:", err)
		os.Exit(1)
	}
}

func usage() {
	fmt.Fprintf(flag.CommandLine.Output(), `HyperQ Upload Agent %s

Usage: upload-agent.exe [flags] [command]

Commands:
  run        run in this console until Ctrl+C (default)
  install    install the Windows service, starting automatically with Windows (run as administrator)
  uninstall  stop and remove the Windows service
  start      start the installed service
  stop       stop the installed service
  version    print the version

Flags (given to install, they are saved in the service configuration):
`, version)
	flag.PrintDefaults()
}

func execute(command string, opts options) error {
	switch command {
	case "run":
		ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer stop()
		return run(ctx, opts, true)
	case "service":
		return runService(opts)
	case "install":
		return installService(opts)
	case "uninstall":
		return uninstallService()
	case "start":
		return startService()
	case "stop":
		return stopService()
	case "version":
		fmt.Println(version)
		return nil
	default:
		usage()
		return fmt.Errorf("unknown command %q", command)
	}
}

// run starts the folder watcher and the web UI, and blocks until ctx is canceled.
func run(ctx context.Context, opts options, console bool) error {
	dataDir, err := filepath.Abs(opts.dataDir)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return fmt.Errorf("create data folder: %w", err)
	}
	logFile, err := openLogFile(filepath.Join(dataDir, "agent.log"), 10<<20)
	if err != nil {
		return err
	}
	defer logFile.Close()
	var output io.Writer = logFile
	if console {
		output = io.MultiWriter(os.Stderr, logFile)
	}
	logger := log.New(output, "", log.LstdFlags)
	err = serve(ctx, opts, dataDir, logger)
	if err != nil {
		logger.Printf("stopped with error: %v", err)
	} else {
		logger.Printf("stopped")
	}
	return err
}

func serve(ctx context.Context, opts options, dataDir string, logger *log.Logger) error {
	store, err := agent.OpenStore(filepath.Join(dataDir, "agent.db"))
	if err != nil {
		return err
	}
	defer store.Close()
	tempDir := filepath.Join(dataDir, "tmp")
	// Only the agent writes here; files left by an interrupted upload are no longer needed.
	os.RemoveAll(tempDir)
	worker := agent.New(store, agent.NewClient(version), logger, tempDir)

	listener, err := net.Listen("tcp", opts.listen)
	if err != nil {
		return fmt.Errorf("web UI cannot listen on %s (is the agent already running?): %w", opts.listen, err)
	}
	address := listener.Addr().(*net.TCPAddr)
	web := &agent.Web{Agent: worker, Version: version, LoopbackOnly: address.IP.IsLoopback()}
	server := &http.Server{Handler: web.Handler(), ReadHeaderTimeout: 10 * time.Second}
	served := make(chan error, 1)
	go func() { served <- server.Serve(listener) }()
	browse := fmt.Sprintf("http://localhost:%d/", address.Port)
	logger.Printf("HyperQ Upload Agent %s started: web UI %s (listening on %s), data in %s", version, browse, address, dataDir)

	runCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	go func() {
		// A failed web server stops the agent, so the service manager can restart it.
		if err := <-served; err != nil && !errors.Is(err, http.ErrServerClosed) {
			logger.Printf("web UI stopped: %v", err)
			cancel()
		}
	}()
	err = worker.Run(runCtx)
	shutdown, done := context.WithTimeout(context.Background(), 5*time.Second)
	defer done()
	server.Shutdown(shutdown)
	if err == nil && ctx.Err() == nil {
		err = errors.New("web UI stopped unexpectedly")
	}
	return err
}

func port(listen string) string {
	if _, value, err := net.SplitHostPort(listen); err == nil {
		return value
	}
	return "9001"
}
