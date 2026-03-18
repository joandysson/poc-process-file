#!/bin/bash
set -e

LANGUAGES=("python" "node" "golang" "php" "java")
RESULTS_FILE="benchmark_results.txt"

print_header() {
    echo "=============================================="
    echo " Wikipedia XML Benchmark"
    echo " $(date)"
    echo "=============================================="
}

print_separator() {
    echo "----------------------------------------------"
}

wait_for_mysql() {
    echo "[*] Starting MySQL..."
    docker compose up -d mysql
    echo "[*] Waiting for MySQL to be ready..."
    until docker compose exec mysql mysqladmin ping -h localhost -uroot -proot --silent 2>/dev/null; do
        sleep 2
    done
    echo "[✓] MySQL is ready."
}

truncate_table() {
    echo "[*] Truncating wiki_pages table..."
    docker compose exec mysql mysql -uroot -proot -e "TRUNCATE TABLE wikidb.wiki_pages;" 2>/dev/null
    echo "[✓] Table truncated."
}

get_row_count() {
    docker compose exec mysql mysql -uroot -proot -N -e "SELECT COUNT(*) FROM wikidb.wiki_pages;" 2>/dev/null | tr -d ' '
}

run_validate() {
    print_header
    echo ""
    echo ">>> PHASE 1: VALIDATION BENCHMARK"
    echo ""

    VALIDATE_RESULTS="validation_results.txt"
    echo "| Language | Time (s) | Total Pages | Valid | Errors |" > "$VALIDATE_RESULTS"
    echo "|----------|----------|-------------|-------|--------|" >> "$VALIDATE_RESULTS"

    for lang in "${LANGUAGES[@]}"; do
        print_separator
        echo "[*] Running ${lang} validator..."

        START=$(date +%s)
        OUTPUT=$(docker compose --profile validate run --rm "${lang}-validator" 2>&1)
        END=$(date +%s)
        ELAPSED=$((END - START))

        echo "$OUTPUT" | tail -10
        echo "[✓] ${lang} validator finished in ${ELAPSED}s"

        RESULT_LINE=$(echo "$OUTPUT" | grep "VALIDATION_RESULT:" | tail -1 || echo "")
        if [ -n "$RESULT_LINE" ]; then
            TOTAL=$(echo "$RESULT_LINE" | awk '{print $3}')
            VALID=$(echo "$RESULT_LINE" | awk '{print $4}')
            ERRORS=$(echo "$RESULT_LINE" | awk '{print $5}')
            echo "| ${lang} | ${ELAPSED} | ${TOTAL} | ${VALID} | ${ERRORS} |" >> "$VALIDATE_RESULTS"
        else
            echo "| ${lang} | ${ELAPSED} | ? | ? | ? |" >> "$VALIDATE_RESULTS"
        fi
    done

    echo ""
    echo ">>> VALIDATION RESULTS:"
    echo ""
    cat "$VALIDATE_RESULTS"
}

run_import() {
    print_header
    echo ""
    echo ">>> PHASE 2: IMPORT BENCHMARK"
    echo ""

    wait_for_mysql

    IMPORT_RESULTS="import_results.txt"
    echo "| Language | Time (s) | Rows Inserted |" > "$IMPORT_RESULTS"
    echo "|----------|----------|---------------|" >> "$IMPORT_RESULTS"

    for lang in "${LANGUAGES[@]}"; do
        truncate_table
        print_separator
        echo "[*] Running ${lang} importer..."

        START=$(date +%s)
        docker compose --profile import run --rm "${lang}-importer" 2>&1 | tail -10
        END=$(date +%s)
        ELAPSED=$((END - START))

        ROWS=$(get_row_count)
        echo "[✓] ${lang} importer finished in ${ELAPSED}s — ${ROWS} rows inserted"
        echo "| ${lang} | ${ELAPSED} | ${ROWS} |" >> "$IMPORT_RESULTS"
    done

    echo ""
    echo ">>> IMPORT RESULTS:"
    echo ""
    cat "$IMPORT_RESULTS"
}

case "${1:-}" in
    validate)
        run_validate
        ;;
    import)
        run_import
        ;;
    all)
        run_validate
        echo ""
        echo ""
        run_import
        ;;
    *)
        echo "Usage: $0 {validate|import|all}"
        echo ""
        echo "  validate  - Run XML validation benchmark (no MySQL needed)"
        echo "  import    - Run MySQL import benchmark"
        echo "  all       - Run both benchmarks sequentially"
        exit 1
        ;;
esac
