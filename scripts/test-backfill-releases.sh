#!/bin/sh
# Tests for backfill-releases.sh. Runs under any POSIX sh (dash, macOS sh)
# from any working directory, against a fake `gh` placed first in PATH;
# prints one line per case and exits non-zero when a case fails.
set -u

here=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
script="$here/backfill-releases.sh"
section="$here/changelog-section.sh"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
trap 'exit 1' INT TERM

passes=0
failures=0

pass() {
    passes=$((passes + 1))
    printf 'ok   %s\n' "$1"
}

fail() {
    failures=$((failures + 1))
    printf 'FAIL %s: %s\n' "$1" "$2"
}

# The fake gh serves the release of a tag from $FAKE_GH_RELEASES/<tag>
# (the file holds its body; no file means no release), fails with an
# unexpected error for $FAKE_GH_FAIL_TAG, appends every invocation to
# $FAKE_GH_LOG and copies the notes file of a create or edit to
# $FAKE_GH_NOTES/<tag>.
mkdir "$tmp/bin"
cat > "$tmp/bin/gh" <<'EOF'
#!/bin/sh
printf '%s\n' "$*" >> "$FAKE_GH_LOG"
if [ "$1" != release ]; then
    echo "fake gh: unsupported command $*" >&2
    exit 1
fi
command=$2
tag=$3
shift 3
if [ "$tag" = "${FAKE_GH_FAIL_TAG:-}" ]; then
    echo "HTTP 502: Bad Gateway" >&2
    exit 1
fi
case "$command" in
    view)
        if [ ! -f "$FAKE_GH_RELEASES/$tag" ]; then
            echo "release not found" >&2
            exit 1
        fi
        cat "$FAKE_GH_RELEASES/$tag"
        ;;
    create|edit)
        while [ "$#" -gt 0 ]; do
            if [ "$1" = --notes-file ]; then
                cp "$2" "$FAKE_GH_NOTES/$tag"
            fi
            shift
        done
        ;;
    *)
        echo "fake gh: unsupported command release $command" >&2
        exit 1
        ;;
esac
EOF
chmod +x "$tmp/bin/gh"

changelog="$tmp/CHANGELOG.md"
cat > "$changelog" <<'EOF'
# Changelog

## [Unreleased]

### Added

- unreleased entry

## [4.0.0] - 2026-04-01

### Added

- missing release entry

## [3.0.0] - 2026-03-01

### Changed

- hand-written release entry

## [2.0.0] - 2026-02-01

### Fixed

- auto-generated release entry

## [1.0.0] - 2026-01-01

- empty release entry

[Unreleased]: https://example.com/compare/R-4.0.0...HEAD
[4.0.0]: https://example.com/compare/R-3.0.0...R-4.0.0
EOF

releases="$tmp/releases"
mkdir "$releases"
printf '# Migration guide\n\nHand-written.\n' > "$releases/R-3.0.0"
printf "\n## What's Changed\n* Bump something by @bot in #1\n" > "$releases/R-2.0.0"
printf '\n' > "$releases/R-1.0.0"
# A tag without a changelog section: never looked at.
printf "## What's Changed\n" > "$releases/R-0.1.0"

# Runs the script with the given arguments against a fresh log; sets
# $status and writes its standard output and error to $tmp/out and
# $tmp/err.
run() {
    rm -rf "$tmp/notes"
    mkdir "$tmp/notes"
    : > "$tmp/gh.log"
    status=0
    PATH="$tmp/bin:$PATH" FAKE_GH_LOG="$tmp/gh.log" FAKE_GH_RELEASES="$releases" \
        FAKE_GH_NOTES="$tmp/notes" sh "$script" "$@" > "$tmp/out" 2> "$tmp/err" || status=$?
}

# expect_log <case> <grep -E pattern on the gh log> [absent]
expect_log() {
    if grep -E -q -- "$2" "$tmp/gh.log"; then
        found=1
    else
        found=0
    fi
    if [ "${3:-present}" = absent ]; then
        if [ "$found" -eq 1 ]; then
            fail "$1" "gh log has '$2':
$(cat "$tmp/gh.log")"
        else
            pass "$1"
        fi
    elif [ "$found" -eq 1 ]; then
        pass "$1"
    else
        fail "$1" "gh log lacks '$2':
$(cat "$tmp/gh.log")"
    fi
}

# expect_out <case> <exact stdout line>
expect_out() {
    if grep -F -x -q -- "$2" "$tmp/out"; then
        pass "$1"
    else
        fail "$1" "stdout lacks '$2':
$(cat "$tmp/out")"
    fi
}

# expect_notes <case> <tag> <version>
expect_notes() {
    sh "$section" "$3" "$changelog" > "$tmp/expected"
    if [ ! -f "$tmp/notes/$2" ]; then
        fail "$1" "no notes file passed for $2"
    elif ! cmp -s "$tmp/expected" "$tmp/notes/$2"; then
        fail "$1" "notes for $2 differ:
$(cat "$tmp/notes/$2")"
    else
        pass "$1"
    fi
}

run "$changelog"
if [ "$status" -eq 0 ]; then
    pass "dry run exits 0"
else
    fail "dry run exits 0" "exit $status, stderr: $(cat "$tmp/err")"
fi
expect_log "dry run makes no create call" '^release create' absent
expect_log "dry run makes no edit call" '^release edit' absent
expect_out "dry run: missing release would be created" "create R-4.0.0"
expect_out "dry run: hand-written body is skipped" "skip R-3.0.0 (hand-written)"
expect_out "dry run: auto-generated body would be edited" "edit R-2.0.0"
expect_out "dry run: empty body would be edited" "edit R-1.0.0"
expect_out "dry run summary counts" "dry run: 1 to create, 2 to edit, 1 skipped"

run --apply "$changelog"
if [ "$status" -eq 0 ]; then
    pass "apply exits 0"
else
    fail "apply exits 0" "exit $status, stderr: $(cat "$tmp/err")"
fi
expect_log "create keeps Latest where it is (--latest=false)" \
    '^release create R-4\.0\.0 .*--latest=false'
expect_log "create verifies the tag (--verify-tag)" '^release create R-4\.0\.0 .*--verify-tag'
expect_log "create sets the title" '^release create R-4\.0\.0 .*--title Version 4\.0\.0'
expect_notes "created notes are the changelog section" R-4.0.0 4.0.0
expect_log "empty body is edited" '^release edit R-1\.0\.0 --notes-file '
expect_notes "edited notes (empty body) are the changelog section" R-1.0.0 1.0.0
expect_log "auto-generated body is edited" '^release edit R-2\.0\.0 --notes-file '
expect_notes "edited notes (auto-generated body) are the changelog section" R-2.0.0 2.0.0
expect_log "hand-written body is never written" '^release (create|edit) R-3\.0\.0' absent
expect_log "edit never touches Latest" '^release edit .*--latest' absent
expect_log "tag without a changelog section is never looked at" 'R-0\.1\.0' absent
expect_log "Unreleased is skipped" 'Unreleased' absent
expect_out "apply summary counts" "applied: 1 created, 2 edited, 1 skipped"
if [ "$(grep -c '^release view ' "$tmp/gh.log")" -eq 4 ]; then
    pass "one view per changelog version"
else
    fail "one view per changelog version" "gh log:
$(cat "$tmp/gh.log")"
fi

FAKE_GH_FAIL_TAG=R-3.0.0
export FAKE_GH_FAIL_TAG
run --apply "$changelog"
unset FAKE_GH_FAIL_TAG
if [ "$status" -eq 0 ]; then
    fail "unexpected gh error fails fast" "exit 0, stdout: $(cat "$tmp/out")"
elif ! grep -F -q 'HTTP 502' "$tmp/err"; then
    fail "unexpected gh error fails fast" "stderr does not show the gh error: $(cat "$tmp/err")"
else
    pass "unexpected gh error fails fast"
fi
expect_log "nothing written after an unexpected gh error" '^release (create|edit)' absent

run --bogus "$changelog"
if [ "$status" -ne 0 ] && grep -F -q usage "$tmp/err"; then
    pass "unknown option prints the usage"
else
    fail "unknown option prints the usage" "exit $status, stderr: $(cat "$tmp/err")"
fi

run "$tmp/absent.md"
if [ "$status" -ne 0 ] && grep -F -q "$tmp/absent.md" "$tmp/err"; then
    pass "unreadable changelog"
else
    fail "unreadable changelog" "exit $status, stderr: $(cat "$tmp/err")"
fi

printf '%s passed, %s failed\n' "$passes" "$failures"
[ "$failures" -eq 0 ]
