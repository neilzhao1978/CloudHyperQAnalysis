package agent

import (
	"archive/zip"
	"errors"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"golang.org/x/text/encoding/simplifiedchinese"
)

func TestWaveformReferencesMirrorTheService(t *testing.T) {
	xml := `<r><component><value>waves\lead1.FUL</value></component><external_reference>other.ful</external_reference>
	  <note>text <b/> lead2.ful</note><text>not a waveform</text><EXTERNAL_REFERENCE></EXTERNAL_REFERENCE></r>`
	references, err := waveformReferences(strings.NewReader(xml))
	if err != nil {
		t.Fatal(err)
	}
	want := []string{`waves\lead1.FUL`, "other.ful", "lead2.ful", ""}
	if !reflect.DeepEqual(references, want) {
		t.Fatalf("references %q, want %q", references, want)
	}
}

func TestWaveformReferencesReadChineseEncodings(t *testing.T) {
	encoded, err := simplifiedchinese.GBK.NewEncoder().String(
		`<?xml version="1.0" encoding="GB2312"?><记录><患者>周海宁</患者><波形>周海宁.ful</波形></记录>`)
	if err != nil {
		t.Fatal(err)
	}
	references, err := waveformReferences(strings.NewReader(encoded))
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(references, []string{"周海宁.ful"}) {
		t.Fatalf("references %q", references)
	}
}

func TestPackageXMLAddsReferencedWaveformsAtTheirRelativePaths(t *testing.T) {
	dir := t.TempDir()
	xmlPath := write(t, dir, "周海宁-20260930-103307-45岁-男.XML", `<r><value>waves\lead.ful</value><value>waves/lead.FUL</value></r>`)
	write(t, dir, "waves/lead.ful", "waveform")
	old := time.Now().Add(-time.Minute)
	os.Chtimes(filepath.Join(dir, "waves/lead.ful"), old, old)
	sha, _, _ := hashFile(xmlPath)

	archive, waveforms, err := packageXML(xmlPath, sha, t.TempDir(), 10*time.Second, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(waveforms, []string{"waves/lead.ful"}) {
		t.Fatalf("waveforms %q", waveforms)
	}
	entries := readZip(t, archive)
	want := map[string]string{"周海宁-20260930-103307-45岁-男.XML": `<r><value>waves\lead.ful</value><value>waves/lead.FUL</value></r>`,
		"waves/lead.ful": "waveform"}
	if !reflect.DeepEqual(entries, want) {
		t.Fatalf("entries %v", entries)
	}
	reader, _ := zip.OpenReader(archive)
	defer reader.Close()
	if reader.File[0].Flags&0x800 == 0 {
		t.Fatal("the Chinese entry name is not marked as UTF-8")
	}
}

func TestPackageXMLWaitsRejectsOrDetectsChanges(t *testing.T) {
	dir := t.TempDir()
	now := time.Now()
	cases := []struct {
		xml   string
		check func(error) bool
	}{
		{`<r><value>missing.ful</value></r>`, isWait},
		{`<r><value>C:\waves\lead.ful</value></r>`, isReject},
		{`<r><value>/waves/lead.ful</value></r>`, isReject},
		{`<r><value>../lead.ful</value></r>`, isReject},
		{`<r><external_reference>report.pdf</external_reference></r>`, isReject},
		{`<r><external_reference></external_reference></r>`, isReject},
	}
	for _, c := range cases {
		xmlPath := write(t, dir, "周海宁-20260930-103307-45岁-男.xml", c.xml)
		sha, _, _ := hashFile(xmlPath)
		if _, _, err := packageXML(xmlPath, sha, t.TempDir(), 10*time.Second, now); !c.check(err) {
			t.Errorf("%s: unexpected error %v", c.xml, err)
		}
	}
	// A waveform still being written is not packaged yet.
	xmlPath := write(t, dir, "周海宁-20260930-103307-45岁-男.xml", `<r><value>fresh.ful</value></r>`)
	write(t, dir, "fresh.ful", "waveform")
	sha, _, _ := hashFile(xmlPath)
	if _, _, err := packageXML(xmlPath, sha, t.TempDir(), 10*time.Second, now); !isWait(err) {
		t.Errorf("fresh waveform: %v", err)
	}
	if _, _, err := packageXML(xmlPath, strings.Repeat("0", 64), t.TempDir(), 0, time.Now().Add(time.Minute)); !errors.Is(err, errChanged) {
		t.Errorf("changed XML: %v", err)
	}
	temp := t.TempDir()
	if _, err := stagePDF(write(t, dir, "a.pdf", "%PDF-1.7"), strings.Repeat("0", 64), temp); !errors.Is(err, errChanged) {
		t.Errorf("changed PDF: %v", err)
	}
	if left, _ := os.ReadDir(temp); len(left) != 0 {
		t.Errorf("temporary files left: %v", left)
	}
}

func isWait(err error) bool   { var wait waitError; return errors.As(err, &wait) }
func isReject(err error) bool { var reject rejectError; return errors.As(err, &reject) }

func write(t *testing.T, dir, name, content string) string {
	t.Helper()
	path := filepath.Join(dir, filepath.FromSlash(name))
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(content), 0o644); err != nil {
		t.Fatal(err)
	}
	return path
}

func readZip(t *testing.T, name string) map[string]string {
	t.Helper()
	reader, err := zip.OpenReader(name)
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	entries := map[string]string{}
	for _, file := range reader.File {
		source, err := file.Open()
		if err != nil {
			t.Fatal(err)
		}
		data, _ := io.ReadAll(source)
		source.Close()
		entries[file.Name] = string(data)
	}
	return entries
}
