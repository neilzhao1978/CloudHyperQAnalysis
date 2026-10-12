package agent

import (
	"errors"
	"net/url"
	"path/filepath"
	"regexp"
	"strings"
	"unicode/utf8"
)

// Settings are entered in the web UI and stored in SQLite.
type Settings struct {
	ServerURL         string `json:"serverUrl"`
	OrgID             string `json:"orgId"`
	OrgName           string `json:"orgName"`
	Token             string `json:"token"`
	Folder1           string `json:"folder1"`
	Folder2           string `json:"folder2"`
	IncludeSubfolders bool   `json:"includeSubfolders"`
}

var orgIDPattern = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

// Validation messages are fixed English sentences so the UI can translate them.
var (
	errServerURL = errors.New("Enter the service address as an http or https URL, such as http://analysis-server:8080.")
	errOrgID     = errors.New("Enter the organization ID shown by the service, such as 5d0f6c1e-8f4b-4a57-b1c3-0e2b9f4d7a21.")
	errOrgName   = errors.New("Enter an organization name of at most 150 characters.")
	errToken     = errors.New("Enter the API token issued for this organization.")
	errFolder    = errors.New("Enter each watch folder as a full path, such as D:\\Exports\\XML.")
	errNoFolder  = errors.New("Enter at least one watch folder.")
)

// Normalize trims input, keeps the stored token when none is entered, and validates every field.
func (s Settings) Normalize(current Settings) (Settings, error) {
	s.ServerURL = strings.TrimRight(strings.TrimSpace(s.ServerURL), "/")
	s.OrgID = strings.ToLower(strings.TrimSpace(s.OrgID))
	s.OrgName = strings.TrimSpace(s.OrgName)
	s.Token = strings.TrimSpace(s.Token)
	if s.Token == "" {
		s.Token = current.Token
	}
	s.Folder1 = cleanFolder(s.Folder1)
	s.Folder2 = cleanFolder(s.Folder2)
	server, err := url.Parse(s.ServerURL)
	if err != nil || (server.Scheme != "http" && server.Scheme != "https") || server.Host == "" ||
		server.RawQuery != "" || server.Fragment != "" || server.User != nil {
		return s, errServerURL
	}
	if !orgIDPattern.MatchString(s.OrgID) {
		return s, errOrgID
	}
	if utf8.RuneCountInString(s.OrgName) > 150 {
		return s, errOrgName
	}
	if s.Token == "" || len(s.Token) > 200 || strings.ContainsAny(s.Token, " \t\r\n") {
		return s, errToken
	}
	for _, folder := range []string{s.Folder1, s.Folder2} {
		if folder != "" && !filepath.IsAbs(folder) {
			return s, errFolder
		}
	}
	if s.Folder1 == "" && s.Folder2 == "" {
		return s, errNoFolder
	}
	return s, nil
}

// Ready reports whether the agent has everything it needs to upload.
func (s Settings) Ready() bool {
	return s.ServerURL != "" && s.OrgID != "" && s.Token != "" && (s.Folder1 != "" || s.Folder2 != "")
}

// Folders returns the distinct configured watch folders.
func (s Settings) Folders() []string {
	var folders []string
	for _, folder := range []string{s.Folder1, s.Folder2} {
		if folder != "" && (len(folders) == 0 || !strings.EqualFold(folders[0], folder)) {
			folders = append(folders, folder)
		}
	}
	return folders
}

func cleanFolder(folder string) string {
	folder = strings.Trim(strings.TrimSpace(folder), `"`)
	if folder == "" {
		return ""
	}
	return filepath.Clean(folder)
}
