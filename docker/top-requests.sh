#!/bin/sh
# Shows which requests come most often and which take the longest, from the files that serve writes to
# MAPPINGLENS_REQUEST_LOG. Usage: top-requests.sh [days], 7 days by default.
#
# The columns of a file: time, milliseconds, status, endpoint, URL, body.
tab=$(printf '\t')
lines=$(mktemp)
trap 'rm -f "$lines"' EXIT
find "$MAPPINGLENS_REQUEST_LOG" -name 'requests-*.tsv' -mtime "-${1:-7}" -exec cat {} + > "$lines"
[ -s "$lines" ] || { echo "no requests in $MAPPINGLENS_REQUEST_LOG"; exit 1; }

echo "Endpoints, by the total time. The times are milliseconds, and 'errors' counts the answers from 400 on."
printf '%8s %8s %10s %8s %8s %8s  %s\n' calls errors total median p95 max endpoint
sort -t "$tab" -k4,4 -k2,2n "$lines" | awk -F '\t' '
	function out() {
		if (n) printf "%8d %8d %10d %8d %8d %8d  %s\n", n, errors, total, ms[int((n + 1) / 2)], ms[int(n * 0.95 + 0.95)], ms[n], endpoint
		n = errors = total = 0
	}
	$4 != endpoint { out(); endpoint = $4 }
	{ ms[++n] = $2; total += $2; if ($3 >= 400) errors++ }
	END { out() }' | sort -k3,3nr

echo
echo "The slowest requests, each one time: milliseconds, status, time, URL, body."
sort -t "$tab" -k2,2nr "$lines" | awk -F '\t' '!seen[$5, $6]++ && ++n <= 20 { printf "%8d %4s  %s  %s %s\n", $2, $3, $1, $5, substr($6, 1, 150) }'

echo
echo "The most frequent requests: calls, URL, body."
cut -f5,6 "$lines" | sort | uniq -c | sort -k1,1nr | awk 'NR <= 20 { print substr($0, 1, 250) }'
