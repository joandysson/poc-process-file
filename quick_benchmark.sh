#!/bin/bash
# Quick benchmark: run each validator for ~60 seconds, capture progress and resource usage.
set -e

DURATION=${DURATION:-60}
if [ -n "${LANGUAGES:-}" ]; then
    read -r -a LANGUAGES <<< "$LANGUAGES"
else
    LANGUAGES=("python" "node" "golang" "php" "java")
fi

extract_pages() {
    echo "$1" | awk '
        {
            for (i = 1; i <= NF; i++) {
                if ($i == "pages" && i > 1) {
                    print $(i - 1)
                    exit
                }
            }
        }
    '
}

extract_time() {
    echo "$1" | awk '
        {
            for (i = 1; i <= NF; i++) {
                if ($i == "in" && (i + 1) <= NF) {
                    gsub(/s$/, "", $(i + 1))
                    print $(i + 1)
                    exit
                }
            }
        }
    '
}

extract_pages_from_result() {
    echo "$1" | awk '
        /VALIDATION_RESULT:/ { print $3; exit }
    '
}

extract_time_from_result() {
    echo "$1" | awk '
        /VALIDATION_RESULT:/ { print $2; exit }
    '
}

extract_progress_at_or_before() {
    local log_file=$1
    local max_time=$2

    awk -v max_time="$max_time" '
        /Progress/ {
            for (i = 1; i <= NF; i++) {
                if ($i == "in" && (i + 1) <= NF) {
                    t = $(i + 1)
                    gsub(/s$/, "", t)
                    if ((t + 0) <= max_time) {
                        line = $0
                    }
                    break
                }
            }
        }
        END {
            if (line != "") print line
        }
    ' "$log_file"
}

cleanup_container() {
    local name=$1
    docker rm -f "$name" >/dev/null 2>&1 || true
}

kill_container_hard() {
    local name=$1
    docker kill "$name" >/dev/null 2>&1 || true
}

run_validator_timed() {
    local lang=$1
    local service_name="${lang}-validator"
    local container_name="bench-${lang}-validator"
    local tmplog="/tmp/${container_name}.log"
    local statslog="/tmp/${container_name}.stats"

    cleanup_container "$container_name"
    : > "$tmplog"
    : > "$statslog"

    docker compose --profile validate run -d --name "$container_name" "$service_name" >/dev/null 2>&1
    (
        for _ in $(seq 1 "$DURATION"); do
            if ! docker ps --format '{{.Names}}' | grep -qx "$container_name"; then
                exit 0
            fi
            docker stats --no-stream --format '{{.CPUPerc}}|{{.MemUsage}}' "$container_name" >> "$statslog" 2>/dev/null || true
            sleep 1
        done
    ) &
    local stats_pid=$!

    sleep "$DURATION"
    kill_container_hard "$container_name"
    wait "$stats_pid" 2>/dev/null || true
    docker logs "$container_name" > "$tmplog" 2>&1 || true
    cleanup_container "$container_name"

    local last_line
    local result_line
    local peak_cpu
    local peak_mem_mib

    last_line=$(extract_progress_at_or_before "$tmplog" "$DURATION")
    if [ -z "$last_line" ]; then
        last_line="No output"
    fi
    result_line=$(grep "VALIDATION_RESULT:" "$tmplog" | tail -1 || true)
    if [ -z "$result_line" ]; then
        result_line="NO_RESULT"
    fi
    peak_cpu=$(awk -F'|' '
        function to_num(v) { gsub(/%/, "", v); return v + 0 }
        NF >= 2 { if (to_num($1) > max) max = to_num($1) }
        END { if (max == "") print "?"; else printf "%.2f%%", max }
    ' "$statslog")
    peak_mem_mib=$(awk -F'|' '
        function to_mib(v,    a,n,u) {
            split(v, a, "/")
            gsub(/^[ \t]+|[ \t]+$/, "", a[1])
            n = a[1]
            gsub(/[A-Za-z]+B?/, "", n)
            u = a[1]
            gsub(/[0-9.[:space:]]/, "", u)
            if (u == "GiB") return n * 1024
            if (u == "MiB") return n
            if (u == "KiB") return n / 1024
            if (u == "B") return n / (1024 * 1024)
            return n
        }
        NF >= 2 { val = to_mib($2); if (val > max) max = val }
        END { if (max == "") print "?"; else printf "%.1f MiB", max }
    ' "$statslog")

    if [ -z "$peak_cpu" ]; then
        peak_cpu="?"
    fi
    if [ -z "$peak_mem_mib" ]; then
        peak_mem_mib="?"
    fi

    printf '%s\t%s\t%s\t%s\n' "$last_line" "$result_line" "$peak_cpu" "$peak_mem_mib"
}

echo "=============================================="
echo " Validator Benchmark (${DURATION}s per language)"
echo " $(date)"
echo "=============================================="
echo ""

echo ">>> VALIDATORS (${DURATION}s each)"
echo ""
echo "| Language | Pages Processed | Time (s) | Rate (pages/s) | Peak CPU | Peak Mem |"
echo "|----------|-----------------|----------|----------------|----------|----------|"

for lang in "${LANGUAGES[@]}"; do
    RESULT=$(run_validator_timed "$lang")
    IFS=$'\t' read -r LINE RESULT_LINE CPU MEM <<< "$RESULT"
    
    PAGES=$(extract_pages "$LINE")
    TIME=$(extract_time "$LINE")

    if [ -z "$PAGES" ]; then
        PAGES=$(extract_pages_from_result "$RESULT_LINE")
    fi
    if [ -z "$TIME" ]; then
        TIME=$(extract_time_from_result "$RESULT_LINE")
    fi
    if [ -z "$PAGES" ]; then
        PAGES="?"
    fi
    if [ -z "$TIME" ]; then
        TIME="?"
    fi
    
    if [ "$PAGES" != "?" ] && [ "$TIME" != "?" ]; then
        RATE=$(echo "scale=0; $PAGES / $TIME" | bc 2>/dev/null || echo "?")
    else
        RATE="?"
    fi
    
    echo "| $lang | $PAGES | $TIME | $RATE | $CPU | $MEM |"
done

echo ""
echo "=============================================="
echo " Benchmark Complete"
echo "=============================================="
