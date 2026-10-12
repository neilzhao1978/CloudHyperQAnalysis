package agent

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/textproto"
	"os"
	"strings"
	"time"
)

// Client sends files to the service's upload API.
type Client struct {
	HTTP      *http.Client
	UserAgent string
}

func NewClient(version string) *Client {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.ResponseHeaderTimeout = 5 * time.Minute // The service stores the XML in COS before replying.
	return &Client{HTTP: &http.Client{Transport: transport}, UserAgent: "HyperQUploadAgent/" + version}
}

// Response holds the identifiers the service returns for an accepted upload.
type Response struct {
	HTTPStatus   int
	JobID        string
	ExamID       string
	PdfID        string
	ServerStatus string
	Message      string
}

type serviceReply struct {
	Message string `json:"message"`
	ID      string `json:"id"`
	ExamID  string `json:"examId"`
	Status  string `json:"status"`
	Job     *struct {
		ID     string `json:"id"`
		ExamID string `json:"examId"`
		Status string `json:"status"`
	} `json:"job"`
}

// Upload POSTs a recording ZIP to /api/jobs or a source PDF to /api/pdfs with the organization and token.
// A non-nil error means no HTTP response was received.
func (c *Client) Upload(ctx context.Context, settings Settings, kind, file, uploadName string) (Response, error) {
	source, err := os.Open(file)
	if err != nil {
		return Response{}, err
	}
	defer source.Close()
	info, err := source.Stat()
	if err != nil {
		return Response{}, err
	}
	endpoint, contentType := "/api/pdfs", "application/pdf"
	var head bytes.Buffer
	form := multipart.NewWriter(&head)
	if kind == KindXML {
		endpoint, contentType = "/api/jobs", "application/zip"
		form.WriteField("type", "AUTO")
	}
	form.WriteField("orgId", settings.OrgID)
	header := textproto.MIMEHeader{}
	header.Set("Content-Disposition", fmt.Sprintf(`form-data; name="file"; filename="%s"`, escapeQuotes(uploadName)))
	header.Set("Content-Type", contentType)
	if _, err := form.CreatePart(header); err != nil {
		return Response{}, err
	}
	// The closing boundary is what multipart.Writer.Close would write; building it here lets the
	// request declare its Content-Length while streaming the file.
	tail := "\r\n--" + form.Boundary() + "--\r\n"
	body := io.MultiReader(bytes.NewReader(head.Bytes()), source, strings.NewReader(tail))
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, settings.ServerURL+endpoint, body)
	if err != nil {
		return Response{}, err
	}
	request.ContentLength = int64(head.Len()) + info.Size() + int64(len(tail))
	request.Header.Set("Content-Type", form.FormDataContentType())
	return c.send(request, settings.Token)
}

// Check calls an authenticated read-only route to confirm the address and token.
func (c *Client) Check(ctx context.Context, settings Settings) (Response, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, settings.ServerURL+"/api/jobs", nil)
	if err != nil {
		return Response{}, err
	}
	return c.send(request, settings.Token)
}

func (c *Client) send(request *http.Request, token string) (Response, error) {
	request.Header.Set("Authorization", "Bearer "+token)
	request.Header.Set("Accept", "application/json")
	request.Header.Set("User-Agent", c.UserAgent)
	response, err := c.HTTP.Do(request)
	if err != nil {
		return Response{}, err
	}
	defer response.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(response.Body, 1<<20))
	result := Response{HTTPStatus: response.StatusCode}
	var reply serviceReply
	if json.Unmarshal(data, &reply) == nil {
		result.Message = reply.Message
		if reply.Job != nil {
			result.JobID, result.ExamID, result.ServerStatus = reply.Job.ID, reply.Job.ExamID, reply.Job.Status
		} else if request.Method == http.MethodPost {
			result.PdfID, result.ExamID, result.ServerStatus = reply.ID, reply.ExamID, reply.Status
		}
	}
	return result, nil
}

func escapeQuotes(value string) string {
	return strings.NewReplacer(`\`, `\\`, `"`, `\"`, "\r", "", "\n", "").Replace(value)
}

// classify turns an HTTP reply into the stored outcome.
func classify(response Response, attempts int, now time.Time) Outcome {
	status := response.HTTPStatus
	outcome := Outcome{HTTPStatus: &status, Message: response.Message, CountsAttempt: true, JobID: response.JobID,
		ExamID: response.ExamID, PdfID: response.PdfID, ServerStatus: response.ServerStatus}
	switch {
	case status >= 200 && status < 300:
		outcome.Status, outcome.Message = StatusUploaded, ""
	case status == http.StatusUnauthorized || status == http.StatusForbidden:
		// Usually a wrong token or organization; saving new settings makes it due immediately.
		outcome.Status, outcome.NextAttemptAt = StatusRetry, now.Add(retryDelay(attempts))
		if outcome.Message == "" {
			outcome.Message = "The service rejected the token or organization."
		}
	case status == http.StatusBadRequest || status == http.StatusNotFound || status == http.StatusConflict ||
		status == http.StatusRequestEntityTooLarge || status == http.StatusUnsupportedMediaType:
		outcome.Status = StatusRejected
	default: // 429 (queue full), 5xx, and anything unexpected.
		outcome.Status, outcome.NextAttemptAt = StatusRetry, now.Add(retryDelay(attempts))
	}
	if outcome.Message == "" && outcome.Status != StatusUploaded {
		outcome.Message = fmt.Sprintf("The service replied with HTTP %d.", status)
	}
	return outcome
}

// retryDelay is 30 s, doubling per failed attempt, capped at 30 min.
func retryDelay(attempts int) time.Duration {
	delay := 30 * time.Second
	for i := 1; i < attempts && delay < 30*time.Minute; i++ {
		delay *= 2
	}
	return min(delay, 30*time.Minute)
}

var errNoResponse = errors.New("The service could not be reached.")
