package agent

import (
	"testing"
	"time"
)

func TestParseFileNameAcceptsServiceFormat(t *testing.T) {
	cases := []struct {
		name, kind, patient, sex string
		age                      int
	}{
		{"周海宁-20260930-103307-45岁-男.XML", KindXML, "周海宁", "M", 45},
		{"郭四姣-20260930-115403-51岁-女.xml", KindXML, "郭四姣", "F", 51},
		{"郭四姣-20260930-115403-51岁-女.PDF", KindPDF, "郭四姣", "F", 51},
		{"Anna Maria·Li-20260101-000000-0岁-女.pdf", KindPDF, "Anna Maria·Li", "F", 0},
		{"O'Neil-20240229-235959-130岁-男.Xml", KindXML, "O'Neil", "M", 130},
		{"冠脉狭窄合缺血案例一-20211103-155311-男-48岁.xml", KindXML, "冠脉狭窄合缺血案例一", "M", 48},
		{"冠脉狭窄合缺血案例一-20211103-155311-男-48岁.PdF", KindPDF, "冠脉狭窄合缺血案例一", "M", 48},
		{"Anna Maria·Li-20260101-000000-女-0岁.pdf", KindPDF, "Anna Maria·Li", "F", 0},
		{"O'Neil-20240229-235959-男-130岁.XmL", KindXML, "O'Neil", "M", 130},
	}
	for _, c := range cases {
		recording, err := ParseFileName(c.name)
		if err != nil {
			t.Errorf("%s: %v", c.name, err)
			continue
		}
		if recording.Kind != c.kind || recording.PatientName != c.patient || recording.Sex != c.sex || recording.Age != c.age {
			t.Errorf("%s: got %+v", c.name, recording)
		}
	}
	recording, _ := ParseFileName("周海宁-20260930-103307-45岁-男.XML")
	if want := time.Date(2026, 9, 30, 10, 33, 7, 0, time.UTC); !recording.ExamTime.Equal(want) {
		t.Errorf("exam time %v, want %v", recording.ExamTime, want)
	}
}

func TestParseFileNameRejectsWhatTheServiceRejects(t *testing.T) {
	for _, name := range []string{
		"周海宁-20260930-103307-45岁-男.zip",
		"周海宁-20260930-103307-45岁-男.xml.tmp",
		"周海宁-20260230-103307-45岁-男.xml", // February 30
		"周海宁-20260930-246000-45岁-男.xml", // 24:60
		"周海宁-20260930-103307-131岁-男.xml",
		"周海宁-20260930-103307-045岁-男.xml",
		"周海宁-20260930-103307-45岁-M.xml",
		"周海宁-20260930-103307-45-男.xml",
		"周海宁 -20260930-103307-45岁-男.xml",
		"1周海宁-20260930-103307-45岁-男.xml",
		"-20260930-103307-45岁-男.xml",
		"周海宁-2026093-103307-45岁-男.xml",
		"周海宁_20260930_103307_45岁_男.xml",
		"周海宁-20260230-103307-男-45岁.xml",
		"周海宁-20260930-246000-男-45岁.xml",
		"周海宁-20260930-103307-男-131岁.xml",
		"周海宁-20260930-103307-男-045岁.xml",
		"周海宁-20260930-103307-M-45岁.xml",
		"周海宁-20260930-103307-男-45.xml",
		"周海宁 -20260930-103307-男-45岁.xml",
		"周海宁-20260930-103307-男-45岁.pdf.tmp",
	} {
		if _, err := ParseFileName(name); err == nil {
			t.Errorf("%s was accepted", name)
		}
	}
}
