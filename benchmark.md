# Validator Benchmark

## Artifacts And Inputs

Primary benchmark artifact:

- dump file: [`enwiki-latest-pages-meta-current.xml`](/Users/joandyssongama/Documents/poc/enwiki-latest-pages-meta-current.xml)
- local file size used in these runs: `231256578542 bytes` (`~215 GiB`)
- source download URL: `https://dumps.wikimedia.org/enwiki/latest/enwiki-latest-pages-meta-current.xml.bz2`
- full-dump page count measured locally: `65202130` `<page>` tags
- current workspace status: local dump removed after the benchmark to save disk

Flow-validation artifact used during development:

- fixture file name: `test_dump.xml`
- status: kept in the workspace as the lightweight flow-validation fixture
- fixture shape:
  - `3` pages
  - page ids: `100`, `101`, `102`
  - one normal page
  - one redirect page
  - one longer page with multiline wikitext
  - includes contributor blocks, timestamps, model, format, text, sha1, and parentid examples

Container limits used by the benchmark services:

- `cpus: 2`
- `mem_limit: 1g`

Benchmark harness rules used in the final runs:

- validator and importer runs were executed with `docker compose`
- each benchmarked service ran alone when database state mattered
- the benchmark window was `60s`
- the container was force-killed at the end of the window
- logs were collected after the kill
- importer ranking used actual MySQL persisted row count after the stop
- validator ranking used the last progress line with internal time `<= 60s` when available

## Final Summary

Final validation result categories produced in this work:

1. full XML parser validation
2. structured scanner validation
3. discarded fast scanner experiments
4. importer benchmark on MySQL

Final practical rankings:

- Full XML parser validation:
  - `Java`
  - `PHP`
  - `PHP Hyperf`
- Structured scanner validation:
  - `Go`
  - `Node`
  - `Java` does not belong in this ranking because its scanner experiments were slower and remained experimental
- Import benchmark:
  - `Go`
  - `Node`
  - `Java`

High-level path to the final result:

1. establish a baseline with the original validators
2. standardize benchmarking around 60s single-service runs
3. test buffer sizes (`4 MiB`, `8 MiB`, `16 MiB`)
4. test prefetch / producer-consumer overlap
5. reduce hot-path allocations and diagnostics
6. evaluate PHP runtime variants (`Swoole`, `Hyperf`)
7. measure total dump size and page count
8. experiment with very fast byte scanners
9. discard the scanners that were too weak on XML correctness
10. harden Go and Node scanners into a structured validation mode
11. apply the winning read-path ideas to the importers
12. benchmark import by rows actually committed to MySQL

## Work Log

| Step | Change | Scope | Outcome |
|---|---|---|---|
| 1 | Padronizacao inicial do benchmark e coleta manual por 60s | all | baseline established |
| 2 | Buffer configuravel por ambiente | Python, Node, Go, Java | enabled 8 MiB and 16 MiB rounds |
| 3 | Benchmark mode no hot path | PHP | improved throughput |
| 4 | Round `8 MiB` | all | improved PHP, Python, Node, Go |
| 5 | Round `16 MiB` | all | improved Go, neutral/slightly worse for others |
| 6 | Prefetch / producer-consumer | Python, Node, Go, Java | clear gain only on Java |
| 7 | Prefetch + buffer reuse | Java, Go | major gain on Java, moderate gain on Go |
| 8 | Go zero-copy style attempt | Go | regression in correctness, discarded as final |
| 9 | Go specialized byte scanner replacing `encoding/xml` | Go | discarded from benchmark because it does not validate malformed XML structurally |
| 10 | Go carry compaction fix to avoid per-page memmove | Go | discarded together with the specialized scanner round |
| 11 | Node specialized byte scanner replacing `node-expat` | Node | discarded from benchmark because it does not validate malformed XML structurally |
| 12 | Python specialized byte scanner replacing `lxml` validator path | Python | discarded from benchmark because it does not validate malformed XML structurally |
| 13 | PHP Swoole runtime round on top of the same `XMLReader` validator core | PHP Swoole | slower than plain PHP |
| 14 | PHP Hyperf runtime round on top of the same `XMLReader` validator core | PHP Hyperf | close to plain PHP, still slightly worse |
| 15 | Experimental Java hybrid validator (`scan <page>` + StAX per page) | Java Hybrid | flow-valid on test dump, but slower and not yet correct on the full dump |
| 16 | Experimental Java byte scanner validator mirroring the specialized Go path | Java Scanner | flow-valid but far slower than the Go specialized scanner |
| 17 | Structured scanner hardening for orphan page tags, single revision/page, and `<text>` closure rules | Go, Node | coherent 60s round with zero errors on the sampled run |
| 18 | Importer rewrite using the best-performing read paths for Go, Node, and Java | Go, Node, Java | final 60s insert round completed with MySQL row-count measurement |

## Optimization Notes

| Language | Optimization | Impact |
|---|---|---|
| Java | Woodstox parser | improved |
| Java | larger buffer (`8/16 MiB`) | worse or neutral |
| Java | prefetch | improved |
| Java | prefetch + buffer reuse | improved strongly |
| Java Hybrid | scan `<page>` slices and parse each page with Woodstox | experimental, currently worse and not yet reliable |
| Java Scanner | specialized byte scan with direct tag checks | experimental, correct on sampled run but much slower than Go |
| Java Importer | Woodstox + buffered input + lower JDBC batch pressure | improved stability, but still behind Go/Node importers |
| PHP | benchmark mode / reduced diagnostics | improved |
| PHP | larger buffer rounds | neutral from buffer, gain came from hot path |
| PHP Swoole | same validator core under coroutine runtime | worse |
| PHP Hyperf | same validator core under Hyperf engine coroutine runtime | slightly worse / near neutral |
| Python | `lxml` and explicit buffering | improved |
| Python | `8 MiB` buffer | improved |
| Python | prefetch | worse than best buffered run |
| Python | specialized byte scanner over `<page>...</page>` slices | discarded from final benchmark |
| Go | explicit buffering | improved a little |
| Go | `16 MiB` buffer | improved |
| Go | prefetch | small gain, memory cost higher |
| Go | prefetch + buffer reuse | improved throughput, but needs correctness validation |
| Go | specialized byte scanner over `<page>...</page>` slices | discarded from final benchmark |
| Go | delayed carry compaction instead of copying on every page | discarded together with specialized scanner |
| Go | structured scanner checks for orphan `</page>`, single `<page>/<revision>`, and valid `<text>` closure | improved confidence with moderate throughput cost |
| Node | `node-expat` parser | improved strongly |
| Node | `8 MiB` buffer | improved |
| Node | prefetch | worse than best buffered run |
| Node | specialized byte scanner over `<page>...</page>` slices | discarded from final benchmark |
| Node | structured scanner checks for orphan `</page>`, single `<page>/<revision>`, and valid `<text>` closure | improved confidence with moderate throughput cost |

## Context

- Benchmark target: `validator`
- Execution mode: Docker Compose using [`docker-compose.yml`](/Users/joandyssongama/Documents/poc/docker-compose.yml)
- Resource limits per validator container:
  - `cpus: 2`
  - `mem_limit: 1g`
- Flow validation file: [test_dump.xml](/Users/joandyssongama/Documents/poc/test_dump.xml)
- Benchmark file used in the recorded runs: `enwiki-latest-pages-meta-current.xml` (removed from the workspace after the benchmark to save disk; download URL kept in this report and in the README)

## Flow Validation

Validated successfully with the temporary `test_dump.xml` fixture:

| Language | Result |
|---|---|
| Python | `VALIDATION_RESULT: 0.00 3 3 0` |
| Node | `VALIDATION_RESULT: 0.00 3 3 0` |
| Go | `VALIDATION_RESULT: 0.00 3 3 0` |
| PHP | `VALIDATION_RESULT: 0.00 3 3 0` |
| PHP Swoole | `VALIDATION_RESULT: 0.00 3 3 0` |
| PHP Hyperf | `VALIDATION_RESULT: 0.00 3 3 0` |
| Java | `VALIDATION_RESULT: 0.01 3 3 0` |

Fixture contents summary:

- `TestPage1`
  - page id `100`
  - revision id `900001`
  - regular page content
- `TestRedirect`
  - page id `101`
  - revision id `900002`
  - redirect page example
- `TestArticle`
  - page id `102`
  - revision id `900003`
  - multiline article text example

## 60s Sequential Benchmark PHP Runtime Variants

These two runs keep the same optimized `XMLReader` validator core used by the plain PHP benchmark mode and only change the runtime layer.

| Language | Runtime | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem | Notes |
|---|---|---:|---:|---:|---:|---:|---|
| PHP | plain CLI | 1300000 | 58.0s | 22414 | 99.70% | 9.78 MiB | current best valid PHP result |
| PHP Swoole | Swoole coroutine runtime | 400000 | 52.6s | 7605 | 90.80% | 15.75 MiB | clearly slower than plain PHP |
| PHP Hyperf | Hyperf engine on top of Swoole | 1200000 | 58.6s | 20478 | 103.96% | 38.73 MiB | close to plain PHP, but still behind |

## Full Dump Count And Estimated Validation Time

Fast count run using the dedicated Go page counter over the full dump:

| Metric | Value |
|---|---:|
| File size | `215 GiB` |
| Total `<page>` tags | `65202130` |
| Count time | `187.17s` |
| Count rate | `348358 pages/s` |
| Peak CPU | `110.95%` |
| Peak Mem | `475.80 MiB` |

Estimated full-file validation time using the best valid benchmark rate for each language/runtime:

| Language | Benchmark Rate (pages/s) | Estimated Full Validation Time |
|---|---:|---:|
| Java | 45075 | `24m06s` |
| PHP | 22414 | `48m29s` |
| PHP Hyperf | 20478 | `53m04s` |
| Python | 17094 | `1h03m35s` |
| PHP Swoole | 7605 | `2h22m53s` |
| Go | 4367 | `4h08m52s` |
| Node | 3745 | `4h50m14s` |

## Experimental Java Hybrid Validator

Separate experimental validator that keeps the current Java validator intact and tries a hybrid model:

- byte scan to locate `<page> ... </page>`
- Woodstox/StAX parse of each extracted page
- same container limits and buffering knobs as the regular Java validator

Current status:

| Variant | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem | Valid | Errors | Status |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| Java Hybrid | 200000 | 51.6s | 3876 | 126.27% | 66.36 MiB | 199766 | 234 | experimental, not benchmark-valid yet |

## Experimental Java Scanner Validator

Separate experimental validator that mirrors the specialized Go path more closely:

- byte scan to locate `<page> ... </page>`
- direct byte checks for required fields
- no XML parser on each page

Current status:

| Variant | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem | Valid | Errors | Status |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| Java Scanner | 30000 | 56.8s | 528 | 115.79% | 140.90 MiB | 30000 | 0 | experimental, much slower than Go specialized path |

## Structured Scanner Validation Round

These two runs keep the byte-scanner approach but tighten the validation enough to make the result more coherent for XML-oriented checking without claiming full parser-equivalent XML validation.

What is checked in this mode:

- `<page>` must be opened and closed correctly in the stream
- orphan `</page>` before the next `<page>` is treated as an error
- a leftover open `<page>` at EOF is treated as an error
- each page slice must start with `<page>` and end with `</page>`
- each page must contain exactly one `<revision>...</revision>`
- required fields are checked: `title`, `ns`, page `id`, revision `id`, `timestamp`, `model`, `format`, `sha1`, `text`
- `<text>` accepts either normal closing `</text>` or self-closing `<text ... />`
- numeric fields still require digits only where applicable

What is still not checked like a full XML parser:

- arbitrary malformed nesting outside the required tag set
- entity decoding and all XML edge cases
- full document-level XML well-formedness outside the enforced page structure

60s results:

| Language | Buffer | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem | Valid | Errors |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Go | 8 MiB | 3700000 | 59.8s | 61873 | 115.96% | 52.93 MiB | 3700000 | 0 |
| Node | 8 MiB | 3000000 | 59.9s | 50083 | 130.90% | 150.50 MiB | 3000000 | 0 |

## 60s Import Benchmark

Final import round using the three mixed winners and the importer-specific optimizations derived from the validator work.

Measurement rule:

- each run starts with `TRUNCATE TABLE wiki_pages`
- each importer runs alone for `60s`
- the container is force-killed at the end of the window
- the primary metric is the number of rows actually persisted in MySQL after the stop

Importer strategy by language:

- Go: structured scanner import path with batched multi-value inserts and `8 MiB` buffered read
- Node: structured scanner import path with double buffering and batched `mysql2` inserts at `8 MiB`
- Java: Woodstox/StAX importer with buffered read, lower JDBC batch pressure, and `4 MiB` input buffer

| Language | Buffer | Batch | Rows Persisted In 60s | Peak CPU | Peak Mem | Notes |
|---|---:|---:|---:|---:|---:|---|
| Go | 8 MiB | 2000 | 234000 | 20.18% | 318.50 MiB | best importer result |
| Node | 8 MiB | 2000 | 136543 | 70.49% | 690.40 MiB | progress log did not flush before kill; DB row count used |
| Java | 4 MiB | 200 | 92000 | 151.59% | 339.90 MiB | `rewriteBatchedStatements` disabled to avoid JDBC heap OOM |

Importer-specific changes that led to the final result:

- Go importer:
  - replaced streaming `encoding/xml` parse with the same structured scanner idea used in the fast validator path
  - buffered read + prefetch-style chunk feed
  - direct byte extraction of the fields needed for insert
  - multi-value SQL insert batches
  - explicit `COMMIT` after each flushed batch
- Node importer:
  - replaced SAX importer with the structured scanner path
  - double buffering on file reads
  - direct byte extraction for required fields
  - batched inserts with `mysql2`
  - final score measured from rows actually present in MySQL because forced stop can occur before progress logging
- Java importer:
  - kept parser-based approach, but upgraded to `Woodstox`
  - added buffered input
  - reduced hot-path string churn with `StringBuilder`
  - lowered JDBC batch pressure
  - disabled `rewriteBatchedStatements` because it caused driver heap OOM with `LONGTEXT`

## 60s Sequential Benchmark Baseline

Results below use the last validator progress line with internal time `<= 60s`.
Configuration:

- buffer config:
  - Python: `4 MiB`
  - Node: `4 MiB`
  - Go: `4 MiB`
  - Java: `4 MiB`
- PHP: original validator path

| Language | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem | Status |
|---|---:|---:|---:|---:|---:|---|
| Java | 1900000 | 58.2s | 32646 | 123.89% | 60.18 MiB | confirmed |
| PHP | 900000 | 55.5s | 16216 | 100.06% | 31.68 MiB | confirmed |
| Python | 500000 | 55.0s | 9091 | 99.64% | 40.4 MiB | confirmed |
| Go | 100000 | 59.0s | 1694 | 98.94% | 27.94 MiB | confirmed |
| Node | 100000 | 49.0s | 2041 | 98.95% | 116.9 MiB | confirmed |

## 60s Sequential Benchmark 8 MiB

Configuration:

- buffer config:
  - Python: `8 MiB`
  - Node: `8 MiB`
  - Go: `8 MiB`
  - Java: `8 MiB`
- PHP: benchmark mode enabled

| Language | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem |
|---|---:|---:|---:|---:|---:|
| Java | 1900000 | 59.2s | 32095 | 125.20% | 66.52 MiB |
| PHP | 1300000 | 58.6s | 22184 | 99.79% | 9.80 MiB |
| Python | 1000000 | 58.5s | 17094 | 98.39% | 48.60 MiB |
| Go | 200000 | 48.1s | 4158 | 99.97% | 47.93 MiB |
| Node | 200000 | 53.4s | 3745 | 99.93% | 68.61 MiB |

## 60s Sequential Benchmark 16 MiB

Configuration:

- buffer config:
  - Python: `16 MiB`
  - Node: `16 MiB`
  - Go: `16 MiB`
  - Java: `16 MiB`
- PHP: benchmark mode enabled

| Language | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem |
|---|---:|---:|---:|---:|---:|
| Java | 1900000 | 58.6s | 32423 | 125.01% | 82.81 MiB |
| PHP | 1300000 | 58.6s | 22184 | 99.82% | 9.83 MiB |
| Python | 1000000 | 58.7s | 17036 | 98.69% | 56.59 MiB |
| Go | 200000 | 45.8s | 4367 | 101.09% | 64.38 MiB |
| Node | 200000 | 54.5s | 3670 | 100.04% | 92.71 MiB |

## 60s Sequential Benchmark Prefetch

Configuration:

- producer/consumer style prefetch enabled where implemented:
  - Python: enabled with `8 MiB`
  - Node: enabled with `8 MiB`
  - Go: enabled with `16 MiB`
  - Java: enabled with `4 MiB`
- PHP: kept as control with benchmark mode enabled

| Language | Buffer | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem |
|---|---:|---:|---:|---:|---:|---:|
| Java | 4 MiB | 2100000 | 59.9s | 35058 | 133.74% | 92.11 MiB |
| PHP | 8 MiB | 1300000 | 58.0s | 22414 | 99.70% | 9.78 MiB |
| Python | 8 MiB | 1000000 | 59.0s | 16949 | 113.87% | 98.50 MiB |
| Go | 16 MiB | 200000 | 49.2s | 4065 | 108.22% | 187.00 MiB |
| Node | 8 MiB | 200000 | 54.9s | 3643 | 104.40% | 68.01 MiB |

## 60s Sequential Benchmark Prefetch + Buffer Reuse

Focused refinement to reduce copies further in `Java` and `Go` by reusing fixed buffers in the producer/consumer path.

| Language | Buffer | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem |
|---|---:|---:|---:|---:|---:|---:|
| Java | 4 MiB | 2700000 | 59.9s | 45075 | 133.80% | 93.80 MiB |
| Go | 16 MiB | 300000 | 55.4s | 5415 | 104.69% | 94.59 MiB |

## Discarded Specialized Scanner Experiments

These rounds were intentionally removed from the final benchmark comparison because they do not perform full XML structural validation. They are faster, but they assume the dump shape and do not fail like a real XML parser on malformed documents such as missing closing tags.

| Language | Buffer | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem | Reason Excluded |
|---|---:|---:|---:|---:|---:|---:|---|
| Go | 8 MiB | 8000000 | 59.9s | 133556 | 155.20% | 50.64 MiB | no full XML structural validation |
| Node | 8 MiB | 8700000 | 59.7s | 145729 | 164.25% | 186.20 MiB | no full XML structural validation |
| Python | 8 MiB | 3100000 | 59.9s | 51753 | 95.73% | 50.24 MiB | no full XML structural validation |

## Consolidated Best Overall

Best result per language across the baseline, `8 MiB`, `16 MiB`, and prefetch rounds, excluding the discarded specialized scanner experiments.

| Language | Chosen Config | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem |
|---|---|---:|---:|---:|---:|---:|
| Java | prefetch + buffer reuse with `4 MiB` | 2700000 | 59.9s | 45075 | 133.80% | 93.80 MiB |
| PHP | prefetch/control round with benchmark mode and `8 MiB` | 1300000 | 58.0s | 22414 | 99.70% | 9.78 MiB |
| Python | `8 MiB` | 1000000 | 58.5s | 17094 | 98.39% | 48.60 MiB |
| Go | `16 MiB` | 200000 | 45.8s | 4367 | 101.09% | 64.38 MiB |
| Node | `8 MiB` | 200000 | 53.4s | 3745 | 99.93% | 68.61 MiB |

## Notes

- `test_dump.xml` is only for flow validation, not throughput benchmarking, and is intentionally kept in the workspace because it is small and useful.
- The benchmark harness needed forced container termination because some runs were not closing cleanly after the 60s window.
- The enforced execution order for each benchmark run is:
  1. run container
  2. collect `docker stats` during the time window
  3. force kill at `60s`
  4. read container logs
  5. remove container
- Java result was closed using the fixed compose service container (`wiki-java-validator`) to preserve logs after forced termination.
- `8 MiB` and `16 MiB` rounds used the PHP benchmark mode to reduce diagnostic overhead in the hot path.
- The extra PHP runtime experiments reused the same validator logic and benchmark-mode hot-path reductions:
  - `PHP Swoole` was much slower than plain PHP, which suggests the coroutine runtime/hooks add overhead for this single-stream `XMLReader` workload.
  - `PHP Hyperf` stayed close to plain PHP but did not beat it, which is consistent with the heavy work remaining inside `XMLReader`/libxml rather than in userland scheduling.
  - The `PHP Hyperf` smoke test emitted a shutdown deprecation warning from Swoole's event loop; it did not break the run, but it is another sign that this runtime layer is not helping this benchmark shape.
- The full dump count was measured with the dedicated Go page counter service:
  - it is useful to estimate total runtime because it counts `<page>` tags cheaply
  - it does not replace XML validation, since it does not parse full XML structure
- In the prefetch round, PHP stayed on the same `XMLReader` path as a control because there is no clean built-in way to overlap file reads and XML parsing in plain PHP CLI without extra extensions.
- The `Prefetch + Buffer Reuse` refinement was implemented only for `Java` and `Go`, the two languages where we can explicitly control both the producer/consumer pipeline and buffer lifetime.
- The specialized scanner experiments for `Go`, `Node`, and `Python` were kept only as discarded references and are excluded from the final comparison because they do not provide full XML structural validation.
- The discarded in-memory/specialized scanner experiments show the rough performance upside of dropping full XML parsing:
  - `Node`: from `200000` to `8700000` pages in ~60s
  - `Go`: from `200000` to `8000000` pages in ~60s
  - `Python`: from `1000000` to `3100000` pages in ~60s
- The tradeoff is correctness and robustness:
  - they validate the expected dump shape in memory, not XML structure in the strict parser sense
  - malformed XML such as missing closing tags can pass silently as incomplete/unmatched data instead of failing as a parser error
  - because of that, they are useful only as throughput experiments, not as final validators
- The final structured scanner mode for `Go` and `Node` is intentionally presented as its own category:
  - stronger than the discarded fast scanners
  - weaker than a full XML parser
  - useful when the goal is high throughput with a bounded set of structural guarantees around `<page>` and required fields
