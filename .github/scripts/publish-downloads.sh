#!/usr/bin/env bash
# Publishes a release's downloads to the public SillyPad-downloads repo (the code repo can stay private):
# the same tag, title and notes, the three files, plus a README and the privacy policy.
#   publish-downloads.sh <tag> <folder with the three files>
# Needs DOWNLOADS_TOKEN (a token that can write to SillyPad-downloads) and SOURCE_TOKEN (reads this repo's release).
set -euo pipefail
TAG="$1"; FILES_DIR="$2"
REPO="${DOWNLOADS_REPO:-SillyCrap/SillyPad-downloads}"
: "${DOWNLOADS_TOKEN:?DOWNLOADS_TOKEN secret is missing}"
ROOT="${GITHUB_WORKSPACE:-$(pwd)}"
FILES=("$FILES_DIR/SillyPad.apk" "$FILES_DIR/SillyPadBridge.exe" "$FILES_DIR/SillyPadBridge-SteamDeck.tar.gz")

# 1. The README and privacy policy (this also makes sure the repo isn't empty, which releases need).
work="$(mktemp -d)"
git clone -q "https://x-access-token:${DOWNLOADS_TOKEN}@github.com/${REPO}.git" "$work/dl"
cd "$work/dl"
git checkout -q -B main
cp "$ROOT/store/downloads-README.md" README.md
cp "$ROOT/store/privacy-policy.md" privacy-policy.md
git add README.md privacy-policy.md
if ! git diff --cached --quiet; then
  git -c user.name="SillyPad releases" -c user.email="41898282+github-actions[bot]@users.noreply.github.com" \
    commit -q -m "SillyPad $TAG"
  git push -q origin HEAD:main
fi
cd - >/dev/null

# 2. The release: same title and notes as on the code repo.
info="$(GH_TOKEN="${SOURCE_TOKEN}" gh release view "$TAG" -R "$GITHUB_REPOSITORY" --json name,body)"
title="$(jq -r .name <<<"$info")"
jq -r .body <<<"$info" > "$work/notes.md"
export GH_TOKEN="$DOWNLOADS_TOKEN"
if gh release view "$TAG" -R "$REPO" >/dev/null 2>&1; then
  gh release upload "$TAG" "${FILES[@]}" -R "$REPO" --clobber
  gh release edit "$TAG" -R "$REPO" --title "$title" --notes-file "$work/notes.md" --latest
else
  gh release create "$TAG" "${FILES[@]}" -R "$REPO" --title "$title" --notes-file "$work/notes.md" --target main --latest
fi
echo "Published $TAG to https://github.com/$REPO/releases/tag/$TAG"
