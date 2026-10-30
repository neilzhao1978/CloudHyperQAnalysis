package agent

import (
	"errors"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// Mirrors ExamMetadataParser in the service, accepting age/gender in either order.
var fileNamePattern = regexp.MustCompile(
	`^([\p{L}][\p{L}\p{M} '·]{0,200})-([0-9]{8})-([0-9]{6})-((0|[1-9][0-9]{0,2})岁-(男|女)|(男|女)-(0|[1-9][0-9]{0,2})岁)\.((?i)xml|pdf)$`)

// ErrFileName is returned for names the service would reject.
var ErrFileName = errors.New("name must be patientName-yyyyMMdd-HHmmss-age岁-gender or patientName-yyyyMMdd-HHmmss-gender-age岁, ending in .xml or .pdf and using 男 or 女")

const (
	KindXML = "XML"
	KindPDF = "PDF"
)

// Recording describes the exam encoded in an upload's file name.
type Recording struct {
	Kind        string
	PatientName string
	ExamTime    time.Time
	Age         int
	Sex         string // M or F, as stored by the service
}

// ParseFileName validates a recording XML or source PDF name exactly as the service does.
func ParseFileName(name string) (Recording, error) {
	match := fileNamePattern.FindStringSubmatch(name)
	if match == nil || strings.HasSuffix(match[1], " ") {
		return Recording{}, ErrFileName
	}
	ageText, gender := match[5], match[6]
	if ageText == "" {
		ageText, gender = match[8], match[7]
	}
	age, err := strconv.Atoi(ageText)
	if err != nil || age > 130 {
		return Recording{}, ErrFileName
	}
	// time.Parse rejects impossible dates and times such as 20260230 or 246000.
	examTime, err := time.Parse("20060102150405", match[2]+match[3])
	if err != nil {
		return Recording{}, ErrFileName
	}
	recording := Recording{PatientName: match[1], ExamTime: examTime, Age: age, Sex: "F", Kind: KindPDF}
	if gender == "男" {
		recording.Sex = "M"
	}
	if strings.EqualFold(match[9], "xml") {
		recording.Kind = KindXML
	}
	return recording, nil
}
