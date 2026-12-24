#!/usr/bin/env bash
# The "what's new" lines (whats-new.txt) of a release.
#
#   notes.sh check <notes file> <app path>...   stops the release when something under the app paths
#                                               changed since the last release but the notes did not
#   notes.sh json <notes file>                  the lines as a JSON list, for the update manifest
#
# The last release is the commit of the last successful run of this workflow on main (asked with
# GH_TOKEN), else the "latest" tag. To try it by hand: NOTES_BASE=<commit> notes.sh check ...
set -euo pipefail

# The lines viewers see: no blank ones and none starting with "#". The apps read the file the same way.
lines() { sed -e 's/\r$//' -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' "$1" | grep -v -e '^#' -e '^$' || true; }

stop() { echo "::error title=What's new::$1"; exit 1; }

last_release() {
  local sha="${NOTES_BASE:-}" workflow="${GITHUB_WORKFLOW_REF:-}"
  if [ -z "$sha" ] && [ -n "$workflow" ]; then
    workflow="${workflow%%@*}"
    sha="$(gh api "repos/$GITHUB_REPOSITORY/actions/workflows/${workflow##*/}/runs?status=success&branch=main&per_page=1" \
      -q '.workflow_runs[0].head_sha // empty' 2> /dev/null || true)"
  fi
  [[ "$sha" =~ ^[0-9a-f]{7,40}$ ]] ||
    sha="$(git ls-remote origin refs/tags/latest 2> /dev/null | cut -f1 || true)"
  echo "$sha"
}

case "${1:-}" in
  check)
    file="$2"; shift 2
    [ -f "$file" ] || stop "$file is missing. Write one to five short lines about this update in it."
    count="$(lines "$file" | wc -l | tr -d ' ')"
    [ "$count" -ge 1 ] || stop "$file has no lines. Write at least one, even if only about small fixes."
    [ "$count" -le 5 ] || stop "$file has $count lines. Keep it to five, the ones viewers will notice."

    base="$(last_release)"
    # A shallow checkout lacks that commit; one commit is enough to compare with.
    if [ -z "$base" ] || { ! git cat-file -e "$base^{commit}" 2> /dev/null && ! git fetch -q --depth=1 origin "$base"; }; then
      echo "::warning title=What's new::The last release was not found, so nobody checked that $file is new."
      exit 0
    fi
    if git diff --quiet "$base" HEAD -- "$@" ":(exclude)$file"; then
      echo "The app itself has not changed since the last release (${base:0:7})."
    elif git diff --quiet "$base" HEAD -- "$file"; then
      stop "The app changed since the last release (${base:0:7}) but $file did not. Rewrite it with what this update brings, then push again. Nothing was published."
    else
      echo "$file is new since the last release (${base:0:7}):"
      lines "$file"
    fi
    ;;
  json)
    lines "$2" | jq -R . | jq -cs .
    ;;
  *)
    echo "usage: notes.sh check <notes file> <app path>... | json <notes file>" >&2
    exit 2
    ;;
esac
