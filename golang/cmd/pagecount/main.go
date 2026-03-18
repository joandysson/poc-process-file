package main

import (
	"bufio"
	"bytes"
	"fmt"
	"io"
	"os"
	"strconv"
	"time"
)

const (
	xmlFile                = "/data/dump.xml"
	defaultInputBufferSize = 16 * 1024 * 1024
	progressInterval       = 1000000
)

var pageTag = []byte("<page>")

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

func main() {
	file, err := os.Open(xmlFile)
	if err != nil {
		fmt.Fprintf(os.Stderr, "open dump: %v\n", err)
		os.Exit(1)
	}
	defer file.Close()

	bufferSize := getInputBufferSize()
	reader := bufio.NewReaderSize(file, bufferSize)
	buf := make([]byte, bufferSize)
	carry := make([]byte, 0, len(pageTag)-1)

	var count int64
	start := time.Now()

	for {
		n, readErr := reader.Read(buf)
		if n > 0 {
			data := append(carry[:0], carry...)
			data = append(data, buf[:n]...)

			chunkCount := int64(bytes.Count(data, pageTag))
			count += chunkCount

			if count > 0 && count/progressInterval != (count-chunkCount)/progressInterval {
				elapsed := time.Since(start).Seconds()
				fmt.Printf("[Progress] %d page tags counted in %.1fs\n", count, elapsed)
			}

			if len(data) >= len(pageTag)-1 {
				carry = append(carry[:0], data[len(data)-(len(pageTag)-1):]...)
			} else {
				carry = append(carry[:0], data...)
			}
		}

		if readErr == io.EOF {
			break
		}
		if readErr != nil {
			fmt.Fprintf(os.Stderr, "read dump: %v\n", readErr)
			os.Exit(1)
		}
	}

	elapsed := time.Since(start).Seconds()
	fmt.Println()
	fmt.Println("==================================================")
	fmt.Println("Page Count Complete")
	fmt.Println("==================================================")
	fmt.Printf("Total <page> tags: %d\n", count)
	fmt.Printf("Time:              %.2fs\n", elapsed)
	fmt.Printf("\nPAGECOUNT_RESULT: %.2f %d\n", elapsed, count)
}
