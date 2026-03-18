package main

import (
	"bufio"
	"bytes"
	"database/sql"
	"fmt"
	"io"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	_ "github.com/go-sql-driver/mysql"
)

const (
	xmlFile                = "/data/dump.xml"
	defaultInputBufferSize = 8 * 1024 * 1024
	defaultBatchSize       = 2000
	progressInterval       = 100000
)

var (
	pageStartTag        = []byte("<page>")
	pageEndTag          = []byte("</page>")
	revisionStartTag    = []byte("<revision>")
	revisionEndTag      = []byte("</revision>")
	titleStartTag       = []byte("<title>")
	titleEndTag         = []byte("</title>")
	nsStartTag          = []byte("<ns>")
	nsEndTag            = []byte("</ns>")
	idStartTag          = []byte("<id>")
	idEndTag            = []byte("</id>")
	timestampStartTag   = []byte("<timestamp>")
	timestampEndTag     = []byte("</timestamp>")
	modelStartTag       = []byte("<model>")
	modelEndTag         = []byte("</model>")
	formatStartTag      = []byte("<format>")
	formatEndTag        = []byte("</format>")
	sha1StartTag        = []byte("<sha1>")
	sha1EndTag          = []byte("</sha1>")
	textStartTag        = []byte("<text")
	textEndTag          = []byte("</text>")
	contributorStartTag = []byte("<contributor>")
	parentIDStartTag    = []byte("<parentid>")
	bytesAttrTag        = []byte(`bytes="`)
)

type Row struct {
	pageID     int64
	title      string
	ns         int
	revisionID int64
	timestamp  string
	model      string
	format     string
	text       string
	textBytes  int64
	sha1       string
}

type chunk struct {
	data []byte
	n    int
	err  error
	eof  bool
}

type prefetchReader struct {
	ready   chan chunk
	recycle chan []byte
	wg      sync.WaitGroup
}

func getEnv(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}

func getInputBufferSize() int {
	raw := os.Getenv("VALIDATOR_BUFFER_MB")
	if raw == "" {
		return defaultInputBufferSize
	}
	value, err := strconv.Atoi(raw)
	if err != nil || value < 1 {
		return defaultInputBufferSize
	}
	return value * 1024 * 1024
}

func getBatchSize() int {
	raw := os.Getenv("IMPORT_BATCH_SIZE")
	if raw == "" {
		return defaultBatchSize
	}
	value, err := strconv.Atoi(raw)
	if err != nil || value < 1 {
		return defaultBatchSize
	}
	return value
}

func newPrefetchReader(path string, bufferSize int) (*prefetchReader, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}

	reader := &prefetchReader{
		ready:   make(chan chunk, 2),
		recycle: make(chan []byte, 2),
	}
	reader.recycle <- make([]byte, bufferSize)
	reader.recycle <- make([]byte, bufferSize)

	reader.wg.Add(1)
	go func() {
		defer reader.wg.Done()
		defer close(reader.ready)
		defer file.Close()

		buffered := bufio.NewReaderSize(file, bufferSize)
		for {
			buf := <-reader.recycle
			n, readErr := io.ReadAtLeast(buffered, buf, 1)
			if readErr == io.EOF {
				reader.ready <- chunk{data: buf, eof: true}
				return
			}
			if readErr == io.ErrUnexpectedEOF {
				reader.ready <- chunk{data: buf, n: n, eof: true}
				return
			}
			if readErr != nil {
				reader.ready <- chunk{data: buf, err: readErr}
				return
			}
			reader.ready <- chunk{data: buf, n: n}
		}
	}()

	return reader, nil
}

func (r *prefetchReader) next() (chunk, bool) {
	c, ok := <-r.ready
	return c, ok
}

func (r *prefetchReader) release(buf []byte) {
	if buf == nil {
		return
	}
	r.recycle <- buf
}

func (r *prefetchReader) close() {
	r.wg.Wait()
	close(r.recycle)
}

func isDigits(data []byte) bool {
	if len(data) == 0 {
		return false
	}
	for _, b := range data {
		if b < '0' || b > '9' {
			return false
		}
	}
	return true
}

func sliceBetween(data, startTag, endTag []byte) ([]byte, bool) {
	start := bytes.Index(data, startTag)
	if start == -1 {
		return nil, false
	}
	start += len(startTag)
	end := bytes.Index(data[start:], endTag)
	if end == -1 {
		return nil, false
	}
	return data[start : start+end], true
}

func firstPageID(page []byte, revisionPos int) ([]byte, bool) {
	searchArea := page
	if revisionPos != -1 {
		searchArea = page[:revisionPos]
	}
	return sliceBetween(searchArea, idStartTag, idEndTag)
}

func firstRevisionID(revision []byte) ([]byte, bool) {
	contributorPos := bytes.Index(revision, contributorStartTag)
	parentIDPos := bytes.Index(revision, parentIDStartTag)
	searchLimit := len(revision)
	if contributorPos != -1 && contributorPos < searchLimit {
		searchLimit = contributorPos
	}
	if parentIDPos != -1 && parentIDPos < searchLimit {
		searchLimit = parentIDPos
	}
	return sliceBetween(revision[:searchLimit], idStartTag, idEndTag)
}

func parseTextField(revision []byte) ([]byte, int64, bool) {
	start := bytes.Index(revision, textStartTag)
	if start == -1 {
		return nil, 0, false
	}
	tagEndRel := bytes.IndexByte(revision[start:], '>')
	if tagEndRel == -1 {
		return nil, 0, false
	}
	tag := revision[start : start+tagEndRel+1]
	selfClosing := len(tag) >= 2 && tag[len(tag)-2] == '/'

	var textBytes int64
	attrPos := bytes.Index(tag, bytesAttrTag)
	if attrPos != -1 {
		attrStart := attrPos + len(bytesAttrTag)
		attrEndRel := bytes.IndexByte(tag[attrStart:], '"')
		if attrEndRel == -1 {
			return nil, 0, false
		}
		value := tag[attrStart : attrStart+attrEndRel]
		if !isDigits(value) {
			return nil, 0, false
		}
		parsed, err := strconv.ParseInt(string(value), 10, 64)
		if err != nil {
			return nil, 0, false
		}
		textBytes = parsed
	}

	if selfClosing {
		return []byte{}, textBytes, true
	}

	contentStart := start + tagEndRel + 1
	contentEndRel := bytes.Index(revision[contentStart:], textEndTag)
	if contentEndRel == -1 {
		return nil, 0, false
	}
	return revision[contentStart : contentStart+contentEndRel], textBytes, true
}

func extractRow(page []byte) (Row, bool) {
	if !bytes.HasPrefix(page, pageStartTag) || !bytes.HasSuffix(page, pageEndTag) {
		return Row{}, false
	}

	revisionPos := bytes.Index(page, revisionStartTag)
	if revisionPos == -1 {
		return Row{}, false
	}
	revisionEndPos := bytes.Index(page[revisionPos:], revisionEndTag)
	if revisionEndPos == -1 {
		return Row{}, false
	}

	pageHeader := page[:revisionPos]
	revision := page[revisionPos : revisionPos+revisionEndPos+len(revisionEndTag)]

	title, ok := sliceBetween(pageHeader, titleStartTag, titleEndTag)
	if !ok || len(title) == 0 {
		return Row{}, false
	}
	nsRaw, ok := sliceBetween(pageHeader, nsStartTag, nsEndTag)
	if !ok || !isDigits(nsRaw) {
		return Row{}, false
	}
	pageIDRaw, ok := firstPageID(page, revisionPos)
	if !ok || !isDigits(pageIDRaw) {
		return Row{}, false
	}
	revisionIDRaw, ok := firstRevisionID(revision)
	if !ok || !isDigits(revisionIDRaw) {
		return Row{}, false
	}
	timestamp, ok := sliceBetween(revision, timestampStartTag, timestampEndTag)
	if !ok || len(timestamp) == 0 {
		return Row{}, false
	}
	model, ok := sliceBetween(revision, modelStartTag, modelEndTag)
	if !ok || len(model) == 0 {
		return Row{}, false
	}
	format, ok := sliceBetween(revision, formatStartTag, formatEndTag)
	if !ok || len(format) == 0 {
		return Row{}, false
	}
	sha1, ok := sliceBetween(revision, sha1StartTag, sha1EndTag)
	if !ok || len(sha1) == 0 {
		return Row{}, false
	}
	textContent, textBytes, ok := parseTextField(revision)
	if !ok {
		return Row{}, false
	}

	pid, err := strconv.ParseInt(string(pageIDRaw), 10, 64)
	if err != nil {
		return Row{}, false
	}
	ns, err := strconv.Atoi(string(nsRaw))
	if err != nil {
		return Row{}, false
	}
	rid, err := strconv.ParseInt(string(revisionIDRaw), 10, 64)
	if err != nil {
		return Row{}, false
	}

	return Row{
		pageID:     pid,
		title:      string(title),
		ns:         ns,
		revisionID: rid,
		timestamp:  strings.Replace(strings.Replace(string(timestamp), "T", " ", 1), "Z", "", 1),
		model:      string(model),
		format:     string(format),
		text:       string(textContent),
		textBytes:  textBytes,
		sha1:       string(sha1),
	}, true
}

func flushBatch(db *sql.DB, batch []Row) (int, error) {
	if len(batch) == 0 {
		return 0, nil
	}

	placeholders := make([]string, len(batch))
	vals := make([]interface{}, 0, len(batch)*10)
	for i, r := range batch {
		placeholders[i] = "(?,?,?,?,?,?,?,?,?,?)"
		vals = append(vals, r.pageID, r.title, r.ns, r.revisionID, r.timestamp, r.model, r.format, r.text, r.textBytes, r.sha1)
	}

	query := "INSERT INTO wiki_pages (page_id, title, ns, revision_id, timestamp, model, format, text_content, text_bytes, sha1) VALUES " + strings.Join(placeholders, ",")
	if _, err := db.Exec(query, vals...); err != nil {
		return 0, err
	}
	if _, err := db.Exec("COMMIT"); err != nil {
		return 0, err
	}
	return len(batch), nil
}

func processChunk(db *sql.DB, carry []byte, chunkData []byte, batch []Row, totalInserted *int, start time.Time, batchSize int) ([]byte, []Row, error) {
	carry = append(carry, chunkData...)
	consumed := 0

	for {
		pageStart := bytes.Index(carry[consumed:], pageStartTag)
		if pageStart == -1 {
			if len(carry)-consumed > len(pageStartTag) {
				tailStart := len(carry) - len(pageStartTag)
				if tailStart < consumed {
					tailStart = consumed
				}
				return append(carry[:0], carry[tailStart:]...), batch, nil
			}
			return append(carry[:0], carry[consumed:]...), batch, nil
		}
		pageStart += consumed

		pageEnd := bytes.Index(carry[pageStart:], pageEndTag)
		if pageEnd == -1 {
			return append(carry[:0], carry[pageStart:]...), batch, nil
		}
		pageEnd += pageStart + len(pageEndTag)

		if row, ok := extractRow(carry[pageStart:pageEnd]); ok {
			batch = append(batch, row)
			if len(batch) >= batchSize {
				inserted, err := flushBatch(db, batch)
				if err != nil {
					return nil, nil, err
				}
				*totalInserted += inserted
				batch = batch[:0]
				if *totalInserted%progressInterval == 0 {
					elapsed := time.Since(start).Seconds()
					rate := float64(*totalInserted) / elapsed
					fmt.Printf("[Progress] %d rows in %.1fs (%.0f rows/s)\n", *totalInserted, elapsed, rate)
					os.Stdout.Sync()
				}
			}
		}

		consumed = pageEnd
	}
}

func main() {
	host := getEnv("DB_HOST", "mysql")
	user := getEnv("DB_USER", "root")
	pass := getEnv("DB_PASS", "root")
	name := getEnv("DB_NAME", "wikidb")
	bufferSize := getInputBufferSize()
	batchSize := getBatchSize()

	dsn := fmt.Sprintf("%s:%s@tcp(%s:3306)/%s?charset=utf8mb4&parseTime=true&maxAllowedPacket=268435456&multiStatements=true", user, pass, host, name)

	db, err := sql.Open("mysql", dsn)
	if err != nil {
		fmt.Fprintf(os.Stderr, "DB connect error: %v\n", err)
		os.Exit(1)
	}
	defer db.Close()

	db.SetMaxOpenConns(4)
	db.SetMaxIdleConns(4)

	if _, err := db.Exec("SET autocommit=0"); err != nil {
		fmt.Fprintf(os.Stderr, "DB setup error: %v\n", err)
		os.Exit(1)
	}
	db.Exec("SET unique_checks=0")
	db.Exec("SET foreign_key_checks=0")

	reader, err := newPrefetchReader(xmlFile, bufferSize)
	if err != nil {
		fmt.Fprintf(os.Stderr, "Error opening file: %v\n", err)
		os.Exit(1)
	}
	defer reader.close()

	start := time.Now()
	carry := make([]byte, 0, bufferSize*2)
	batch := make([]Row, 0, batchSize)
	totalInserted := 0

	for {
		chunk, ok := reader.next()
		if !ok {
			break
		}
		if chunk.err != nil {
			fmt.Fprintf(os.Stderr, "Read error: %v\n", chunk.err)
			os.Exit(1)
		}
		if chunk.n > 0 {
			var procErr error
			carry, batch, procErr = processChunk(db, carry, chunk.data[:chunk.n], batch, &totalInserted, start, batchSize)
			if procErr != nil {
				fmt.Fprintf(os.Stderr, "Insert error: %v\n", procErr)
				os.Exit(1)
			}
		}
		reader.release(chunk.data)
		if chunk.eof {
			break
		}
	}

	if len(batch) > 0 {
		inserted, err := flushBatch(db, batch)
		if err != nil {
			fmt.Fprintf(os.Stderr, "Insert error: %v\n", err)
			os.Exit(1)
		}
		totalInserted += inserted
	}

	db.Exec("SET unique_checks=1")
	db.Exec("SET foreign_key_checks=1")
	db.Exec("SET autocommit=1")

	elapsed := time.Since(start).Seconds()
	rate := float64(totalInserted) / elapsed

	fmt.Printf("\n==================================================\n")
	fmt.Printf("Import Complete\n")
	fmt.Printf("==================================================\n")
	fmt.Printf("Total inserted: %d\n", totalInserted)
	fmt.Printf("Time:           %.2fs\n", elapsed)
	fmt.Printf("Rate:           %.0f rows/s\n", rate)
	fmt.Printf("\nINSERT_RESULT: %.2f %d\n", elapsed, totalInserted)
}
