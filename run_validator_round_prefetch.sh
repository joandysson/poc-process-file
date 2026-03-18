#!/bin/bash
set -euo pipefail

DURATION=${DURATION:-60}
LANGUAGES=(java php python golang node)

best_buffer_for() {
    case "$1" in
        java) echo 4 ;;
        php) echo 8 ;;
        python) echo 8 ;;
        golang) echo 16 ;;
        node) echo 8 ;;
        *) echo 4 ;;
    esac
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

peak_cpu() {
    awk -F'|' '
        function to_num(v) { gsub(/%/, "", v); return v + 0 }
        NF >= 2 { if (to_num($1) > max) max = to_num($1) }
        END { if (max == "") print "?"; else printf "%.2f%%", max }
    ' "$1"
}

peak_mem() {
    awk -F'|' '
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
        END { if (max == "") print "?"; else printf "%.2f MiB", max }
    ' "$1"
}

run_one() {
    local lang=$1
    local buffer_mb
    local service="${lang}-validator"
    local container="wiki-${lang}-validator"
    local log_file stats_file progress_line pages elapsed rate cpu mem

    buffer_mb=$(best_buffer_for "$lang")
    log_file="/tmp/${container}.prefetch.log"
    stats_file="/tmp/${container}.prefetch.stats"

    rm -f "$log_file" "$stats_file"
    docker rm -f "$container" >/dev/null 2>&1 || true

    VALIDATOR_BUFFER_MB="$buffer_mb" VALIDATOR_PREFETCH=1 PHP_BENCHMARK_MODE=1 \
        docker compose --profile validate up -d "$service" >/dev/null 2>&1

    for _ in $(seq 1 "$DURATION"); do
        docker stats --no-stream --format '{{.CPUPerc}}|{{.MemUsage}}' "$container" >> "$stats_file" 2>/dev/null || true
        sleep 1
    done

    docker kill "$container" >/dev/null 2>&1 || true
    docker logs "$container" > "$log_file" 2>&1 || true
    docker rm -f "$container" >/dev/null 2>&1 || true

    progress_line=$(extract_progress_at_or_before "$log_file" "$DURATION")
    pages=$(extract_pages "$progress_line")
    elapsed=$(extract_time "$progress_line")
    cpu=$(peak_cpu "$stats_file")
    mem=$(peak_mem "$stats_file")

    if [ -n "${pages:-}" ] && [ -n "${elapsed:-}" ]; then
        rate=$(awk -v p="$pages" -v t="$elapsed" 'BEGIN { printf "%.0f", p / t }')
    else
        pages="?"
        elapsed="?"
        rate="?"
    fi

    printf '| %s | %s MiB | %s | %s | %s | %s | %s |\n' \
        "$lang" "$buffer_mb" "$pages" "$elapsed" "$rate" "$cpu" "$mem"
}

echo "| Language | Buffer | Pages | Progress Time | Rate (pages/s) | Peak CPU | Peak Mem |"
echo "|---|---:|---:|---:|---:|---:|---:|"
for lang in "${LANGUAGES[@]}"; do
    run_one "$lang"
done
