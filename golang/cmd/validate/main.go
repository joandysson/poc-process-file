package main

import (
	"bufio"
	"bytes"
	"fmt"
	"io"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	xmlFile                = "/data/dump.xml"
	defaultInputBufferSize = 16 * 1024 * 1024
	progressInterval       = 100000
)

var (
	pageStartTag       = []byte("<page>")
	pageEndTag         = []byte("</page>")
	revisionStartTag   = []byte("<revision>")
	revisionEndTag     = []byte("</revision>")
	titleStartTag      = []byte("<title>")
	titleEndTag        = []byte("</title>")
	nsStartTag         = []byte("<ns>")
	nsEndTag           = []byte("</ns>")
	idStartTag         = []byte("<id>")
	idEndTag           = []byte("</id>")
	timestampStartTag = []byte("<timestamp>")
	timestampEndTag   = []byte("</timestamp>")
	modelStartTag     = []byte("<model>")
	modelEndTag       = []byte("</model>")
	formatStartTag    = []byte("<format>")
	formatEndTag      = []byte("</format>")
	sha1StartTag      = []byte("<sha1>")
	sha1EndTag        = []byte("</sha1>")
	textStartTag      = []byte("<text")
	textEndTag        = []byte("</text>")
	contributorStartTag = []byte("<contributor>")
	parentIDStartTag    = []byte("<parentid>")
)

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

func firstTagContent(data, startTag, endTag []byte) ([]byte, bool) {
	return sliceBetween(data, startTag, endTag)
}

func firstPageID(page []byte, revisionPos int) ([]byte, bool) {
	searchArea := page
	if revisionPos != -1 {
		searchArea = page[:revisionPos]
	}
	return firstTagContent(searchArea, idStartTag, idEndTag)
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
	return firstTagContent(revision[:searchLimit], idStartTag, idEndTag)
}

func hasTextTag(revision []byte) (bool, bool) {
	start := bytes.Index(revision, textStartTag)
	if start == -1 {
		return false, false
	}
	tagEndRel := bytes.IndexByte(revision[start:], '>')
	if tagEndRel == -1 {
		return false, false
	}
	tag := revision[start : start+tagEndRel+1]
	attrPos := bytes.Index(tag, []byte(`bytes="`))
	selfClosing := len(tag) >= 2 && tag[len(tag)-2] == '/'
	if attrPos == -1 {
		if selfClosing {
			return true, true
		}
		textClose := bytes.Index(revision[start+tagEndRel+1:], textEndTag)
		return true, textClose != -1
	}
	attrStart := attrPos + len(`bytes="`)
	attrEndRel := bytes.IndexByte(tag[attrStart:], '"')
	if attrEndRel == -1 {
		return true, false
	}
	if !selfClosing {
		textClose := bytes.Index(revision[start+tagEndRel+1:], textEndTag)
		if textClose == -1 {
			return true, false
		}
	}
	return true, isDigits(tag[attrStart:attrStart+attrEndRel])
}

func countTag(data, tag []byte) int {
	count := 0
	offset := 0
	for {
		pos := bytes.Index(data[offset:], tag)
		if pos == -1 {
			return count
		}
		count++
		offset += pos + len(tag)
	}
}

func validatePage(page []byte) bool {
	if !bytes.HasPrefix(page, pageStartTag) || !bytes.HasSuffix(page, pageEndTag) {
		return false
	}
	if countTag(page, pageStartTag) != 1 || countTag(page, pageEndTag) != 1 {
		return false
	}
	revisionPos := bytes.Index(page, revisionStartTag)
	if revisionPos == -1 {
		return false
	}
	revisionEndPos := bytes.Index(page[revisionPos:], revisionEndTag)
	if revisionEndPos == -1 {
		return false
	}
	if countTag(page, revisionStartTag) != 1 || countTag(page, revisionEndTag) != 1 {
		return false
	}
	revision := page[revisionPos : revisionPos+revisionEndPos+len(revisionEndTag)]
	pageHeader := page[:revisionPos]

	title, ok := firstTagContent(pageHeader, titleStartTag, titleEndTag)
	if !ok || len(title) == 0 {
		return false
	}
	ns, ok := firstTagContent(pageHeader, nsStartTag, nsEndTag)
	if !ok || !isDigits(ns) {
		return false
	}
	pageID, ok := firstPageID(page, revisionPos)
	if !ok || !isDigits(pageID) {
		return false
	}
	revisionID, ok := firstRevisionID(revision)
	if !ok || !isDigits(revisionID) {
		return false
	}
	if timestamp, ok := firstTagContent(revision, timestampStartTag, timestampEndTag); !ok || len(timestamp) == 0 {
		return false
	}
	if model, ok := firstTagContent(revision, modelStartTag, modelEndTag); !ok || len(model) == 0 {
		return false
	}
	if format, ok := firstTagContent(revision, formatStartTag, formatEndTag); !ok || len(format) == 0 {
		return false
	}
	if sha1, ok := firstTagContent(revision, sha1StartTag, sha1EndTag); !ok || len(sha1) == 0 {
		return false
	}
	textSeen, textBytesValid := hasTextTag(revision)
	return textSeen && textBytesValid
}

func processChunk(carry []byte, chunkData []byte, totalPages, validPages, errorCount *int64, start time.Time) []byte {
	carry = append(carry, chunkData...)
	consumed := 0

	for {
		orphanEnd := bytes.Index(carry[consumed:], pageEndTag)
		orphanStart := bytes.Index(carry[consumed:], pageStartTag)
		if orphanEnd != -1 && (orphanStart == -1 || orphanEnd < orphanStart) {
			*errorCount += 1
			consumed += orphanEnd + len(pageEndTag)
			continue
		}
		pageStart := bytes.Index(carry[consumed:], pageStartTag)
		if pageStart == -1 {
			if len(carry)-consumed > len(pageStartTag) {
				tailStart := len(carry) - len(pageStartTag)
				if tailStart < consumed {
					tailStart = consumed
				}
				return append(carry[:0], carry[tailStart:]...)
			}
			return append(carry[:0], carry[consumed:]...)
		}
		pageStart += consumed
		pageEnd := bytes.Index(carry[pageStart:], pageEndTag)
		if pageEnd == -1 {
			return append(carry[:0], carry[pageStart:]...)
		}
		pageEnd += pageStart + len(pageEndTag)

		page := carry[pageStart:pageEnd]
		*totalPages += 1
		if validatePage(page) {
			*validPages += 1
		} else {
			*errorCount += 1
		}
		if *totalPages%progressInterval == 0 {
			elapsed := time.Since(start).Seconds()
			fmt.Printf("[Progress] %d pages processed in %.1fs (valid=%d, errors=%d)\n",
				*totalPages, elapsed, *validPages, *errorCount)
			os.Stdout.Sync()
		}
		consumed = pageEnd
	}
}

func main() {
	bufferSize := getInputBufferSize()
	start := time.Now()

	reader, err := newPrefetchReader(xmlFile, bufferSize)
	if err != nil {
		panic(err)
	}
	defer reader.close()

	var totalPages int64
	var validPages int64
	var errorCount int64
	carry := make([]byte, 0, bufferSize*2)

	for {
		chunk, ok := reader.next()
		if !ok {
			break
		}
		if chunk.err != nil {
			panic(chunk.err)
		}
		if chunk.n > 0 {
			carry = processChunk(carry, chunk.data[:chunk.n], &totalPages, &validPages, &errorCount, start)
		}
		reader.release(chunk.data)
		if chunk.eof {
			break
		}
	}
	if bytes.Index(carry, pageStartTag) != -1 {
		errorCount++
	}

	elapsed := time.Since(start).Seconds()
	fmt.Printf("\n%s\n", strings.Repeat("=", 50))
	fmt.Println("Validation Complete")
	fmt.Printf("%s\n", strings.Repeat("=", 50))
	fmt.Printf("Total pages:  %d\n", totalPages)
	fmt.Printf("Valid pages:  %d\n", validPages)
	fmt.Printf("Errors:       %d\n", errorCount)
	fmt.Printf("Time:         %.2fs\n", elapsed)
	fmt.Printf("\nVALIDATION_RESULT: %.2f %d %d %d\n", elapsed, totalPages, validPages, errorCount)
}
