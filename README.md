# Wikipedia Dump Benchmark POC

This repository benchmarks validator and importer implementations for Wikipedia XML dumps across multiple runtimes.

## Data Files

Primary dump used in the benchmark:

- file name: `enwiki-latest-pages-meta-current.xml`
- local size used in this work: `~215 GiB`
- download URL: `https://dumps.wikimedia.org/enwiki/latest/enwiki-latest-pages-meta-current.xml.bz2`
- current workspace status: removed after benchmarking to save disk space

Suggested download flow:

```sh
curl -LO https://dumps.wikimedia.org/enwiki/latest/enwiki-latest-pages-meta-current.xml.bz2
bunzip2 enwiki-latest-pages-meta-current.xml.bz2
```

The benchmark report for this project is in [benchmark.md](/Users/joandyssongama/Documents/poc/benchmark.md).

## What Was Benchmarked

The work ended with four practical result groups:

1. Full XML parser validation
2. Structured scanner validation
3. Discarded fast scanner experiments
4. MySQL import benchmark

Final practical winners:

- Full XML parser validation: `Java`
- Structured scanner validation: `Go`
- Import benchmark: `Go`

## Files And Purpose

- [docker-compose.yml](/Users/joandyssongama/Documents/poc/docker-compose.yml): service definitions and resource limits
- [benchmark.md](/Users/joandyssongama/Documents/poc/benchmark.md): detailed benchmark history and final tables
- [golang/cmd/validate/main.go](/Users/joandyssongama/Documents/poc/golang/cmd/validate/main.go): final Go structured-scanner validator
- [node/validate.js](/Users/joandyssongama/Documents/poc/node/validate.js): final Node structured-scanner validator
- [java/src/Validate.java](/Users/joandyssongama/Documents/poc/java/src/Validate.java): best full-parser Java validator
- [golang/cmd/importer/main.go](/Users/joandyssongama/Documents/poc/golang/cmd/importer/main.go): final Go importer
- [node/import.js](/Users/joandyssongama/Documents/poc/node/import.js): final Node importer
- [java/src/Import.java](/Users/joandyssongama/Documents/poc/java/src/Import.java): final Java importer
- [mysql/init.sql](/Users/joandyssongama/Documents/poc/mysql/init.sql): MySQL schema

## How To Run

Start MySQL:

```sh
docker compose up -d mysql
```

Run a validator:

```sh
DUMP_FILE=enwiki-latest-pages-meta-current.xml docker compose --profile validate up --abort-on-container-exit --no-deps java-validator
```

Run the structured scanner validators:

```sh
DUMP_FILE=enwiki-latest-pages-meta-current.xml VALIDATOR_BUFFER_MB=8 docker compose --profile validate up --abort-on-container-exit --no-deps golang-validator
DUMP_FILE=enwiki-latest-pages-meta-current.xml VALIDATOR_BUFFER_MB=8 docker compose --profile validate up --abort-on-container-exit --no-deps node-validator
```

Run an importer:

```sh
DUMP_FILE=enwiki-latest-pages-meta-current.xml VALIDATOR_BUFFER_MB=8 IMPORT_BATCH_SIZE=2000 docker compose --profile import up --abort-on-container-exit --no-deps golang-importer
```

Run the Java importer:

```sh
DUMP_FILE=enwiki-latest-pages-meta-current.xml VALIDATOR_BUFFER_MB=4 IMPORT_BATCH_SIZE=200 docker compose --profile import up --abort-on-container-exit --no-deps java-importer
```

Count total pages quickly with Go:

```sh
DUMP_FILE=enwiki-latest-pages-meta-current.xml VALIDATOR_BUFFER_MB=64 docker compose --profile validate up --abort-on-container-exit --no-deps golang-pagecount
```

## Final Notes

- The `test_dump.xml` fixture is intentionally kept in the workspace for cheap flow validation.
- The large local dump file was removed after the benchmark to save disk space. Download it again from the URL above when needed.
- Import benchmark ranking was measured by rows actually committed in MySQL after `60s`.
- Validator benchmark ranking depends on category:
  - full XML parser ranking
  - structured scanner ranking
  - discarded fast-scanner experiments
- The structured scanner modes for `Go` and `Node` are not full XML parsers. They enforce page structure and required fields, but they do not replace full XML well-formedness validation.
