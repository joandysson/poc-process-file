FROM golang:1.26.12-alpine AS builder

WORKDIR /build

COPY go.mod go.sum ./
COPY cmd/ ./cmd/

RUN go mod download
RUN CGO_ENABLED=0 go build -o /validate ./cmd/validate/
RUN CGO_ENABLED=0 go build -o /importer ./cmd/importer/
RUN CGO_ENABLED=0 go build -o /pagecount ./cmd/pagecount/

FROM alpine:3.19

COPY --from=builder /validate /app/validate
COPY --from=builder /importer /app/importer
COPY --from=builder /pagecount /app/pagecount

WORKDIR /app
