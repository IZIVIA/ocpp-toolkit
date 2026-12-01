#!/bin/sh
# Copies each version's CHANGELOG.md section into the GitHub release of its
# `R-<version>` tag, for the releases published before publish.yml did it.
#
# Usage: backfill-releases.sh [--apply] [changelog, default CHANGELOG.md]
#
# Run it with a `gh` login that can write releases. From a fork clone, point
# `gh` at the upstream repository:
#
#     GH_REPO=IZIVIA/ocpp-toolkit sh scripts/backfill-releases.sh
#     GH_REPO=IZIVIA/ocpp-toolkit sh scripts/backfill-releases.sh --apply
#
# Without --apply, only reads releases and prints what would happen. Every
# `## [x.y.z]` section of the changelog except `[Unreleased]` is handled;
# tags without a section are never looked at. For tag R-x.y.z:
#
# - no release: `create`, titled "Version x.y.z", with --latest=false so
#   that an old version never takes "Latest" from the current one;
# - an empty body, or one whose first non-blank line is `## What's Changed`
#   (GitHub's generated notes): `edit` replaces the notes;
# - any other body: `skip`, the hand-written notes are kept.
#
# Every release is read before anything is written, and any `gh` error
# other than "release not found" stops the script with a non-zero exit.
set -eu

usage() {
    echo "usage: backfill-releases.sh [--apply] [changelog, default CHANGELOG.md]" >&2
    exit 2
}

apply=0
if [ "$#" -gt 0 ] && [ "$1" = --apply ]; then
    apply=1
    shift
fi
case "${1:-}" in
    -*) usage ;;
esac
if [ "$#" -gt 1 ]; then
    usage
fi
changelog=${1:-CHANGELOG.md}

if [ ! -f "$changelog" ] || [ ! -r "$changelog" ]; then
    echo "backfill-releases.sh: cannot read $changelog" >&2
    exit 1
fi

here=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
section="$here/changelog-section.sh"

tmp=$(mktemp -d "${TMPDIR:-/tmp}/backfill-releases.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
trap 'exit 1' INT TERM

awk '
    { sub(/\r$/, "") }
    /^## \[/ {
        version = substr($0, 5)
        sub(/\].*/, "", version)
        if (version != "Unreleased") {
            print version
        }
    }
' "$changelog" > "$tmp/versions"

# Plan: read every release first, so that an unexpected error stops the
# script before anything is written.
: > "$tmp/plan"
while IFS= read -r version; do
    tag="R-$version"
    sh "$section" "$version" "$changelog" > "$tmp/$tag.md"
    if gh release view "$tag" --json body --jq .body < /dev/null > "$tmp/body" 2> "$tmp/err"; then
        first=$(awk '{ sub(/\r$/, "") } /[^ \t]/ { print; exit }' "$tmp/body")
        if [ -z "$first" ] || [ "$first" = "## What's Changed" ]; then
            action=edit
        else
            action=skip
        fi
    elif grep -qx 'release not found' "$tmp/err"; then
        action=create
    else
        cat "$tmp/err" >&2
        echo "backfill-releases.sh: cannot read the release of $tag" >&2
        exit 1
    fi
    printf '%s %s %s\n' "$action" "$tag" "$version" >> "$tmp/plan"
done < "$tmp/versions"

created=0
edited=0
skipped=0
while read -r action tag version; do
    case "$action" in
        create)
            echo "create $tag"
            if [ "$apply" -eq 1 ]; then
                gh release create "$tag" --verify-tag --title "Version $version" \
                    --notes-file "$tmp/$tag.md" --latest=false < /dev/null
            fi
            created=$((created + 1))
            ;;
        edit)
            echo "edit $tag"
            if [ "$apply" -eq 1 ]; then
                gh release edit "$tag" --notes-file "$tmp/$tag.md" < /dev/null
            fi
            edited=$((edited + 1))
            ;;
        skip)
            echo "skip $tag (hand-written)"
            skipped=$((skipped + 1))
            ;;
    esac
done < "$tmp/plan"

if [ "$apply" -eq 1 ]; then
    echo "applied: $created created, $edited edited, $skipped skipped"
else
    echo "dry run: $created to create, $edited to edit, $skipped skipped"
fi
