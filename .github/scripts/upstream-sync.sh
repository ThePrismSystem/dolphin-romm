#!/usr/bin/env bash
# Opens a pull request that merges Dolphin's newest release into master, if master doesn't have it
# yet. Dolphin tags its releases on its development branch (2609) and tags hotfixes of a release
# on a branch of their own (2609a, 2609b). A newer release always counts. A hotfix only counts while
# master is based on that release itself: once master has development commits past the release,
# it already has most of those fixes, and merging the hotfix branch only conflicts.
#
# Run by .github/workflows/dolphin-releases.yml. With DRY_RUN=true it only reports what it would do.
set -euo pipefail

upstream=https://github.com/dolphin-emu/dolphin.git
base="${BASE:-master}"
dry_run="${DRY_RUN:-false}"

git fetch --quiet origin "$base"
git fetch --quiet --no-tags "$upstream" '+refs/tags/*:refs/upstream-tags/*' \
  '+refs/heads/master:refs/upstream/master'

releases="$(git for-each-ref --format='%(refname:lstrip=2)' refs/upstream-tags |
  grep -E '^[0-9]{4}[a-z]?$' | sort -V)"
if [[ -z "$releases" ]]; then
  echo "No Dolphin release tags found" >&2
  exit 1
fi

# The newest release (without a hotfix letter) that master has.
current=""
for release in $(grep -E '^[0-9]{4}$' <<< "$releases" | sort -rV); do
  if git merge-base --is-ancestor "refs/upstream-tags/$release" "origin/$base"; then
    current="$release"
    break
  fi
done
on_release=true
if [[ -n "$current" ]] &&
  ! git merge-base --is-ancestor "$(git merge-base "origin/$base" refs/upstream/master)" \
    "refs/upstream-tags/$current"; then
  on_release=false
fi

tag=""
while read -r release; do
  git merge-base --is-ancestor "refs/upstream-tags/$release" "origin/$base" && continue
  number="${release:0:4}"
  if [[ -z "$current" || "$number" -gt "$current" ]] ||
    [[ "$number" == "$current" && "$on_release" == true ]]; then
    tag="$release"
  fi
done <<< "$releases"
if [[ -z "$tag" ]]; then
  echo "$base has Dolphin ${current:-?}$([[ "$on_release" == false ]] && echo " and development commits past it"); no newer release"
  exit 0
fi

branch="upstream/$tag"
if git ls-remote --exit-code --heads origin "$branch" > /dev/null; then
  echo "$branch already exists, so its pull request is open or was closed"
  exit 0
fi

git config user.name "github-actions[bot]"
git config user.email "41898282+github-actions[bot]@users.noreply.github.com"
git checkout --quiet -B "$branch" "origin/$base"
conflicts=""
if ! git merge --quiet --no-edit -m "Merge Dolphin $tag" "refs/upstream-tags/$tag"; then
  conflicts="$(git diff --name-only --diff-filter=U)"
  git merge --abort
  # The branch is then Dolphin's release as is, and the pull request shows the conflicts.
  git checkout --quiet -B "$branch" "refs/upstream-tags/$tag^{commit}"
fi

if [[ "$dry_run" == true ]]; then
  echo "Would push $branch and open a pull request to merge Dolphin $tag into $base."
  if [[ -n "$conflicts" ]]; then
    printf 'The merge conflicts in:\n%s\n' "$conflicts"
  else
    git diff --stat "origin/$base" HEAD | tail -1
  fi
  exit 0
fi

git push --quiet origin "$branch"

body="Dolphin released [$tag](https://github.com/dolphin-emu/dolphin/tree/$tag). This merges it into $base."
if [[ -n "$conflicts" ]]; then
  body+="

The merge conflicts, so this branch is Dolphin $tag as released. To resolve it:

\`\`\`sh
git fetch origin
git checkout $branch
git merge origin/$base
# fix the conflicts, then
git commit
git push origin $branch
\`\`\`

Conflicting files:

$(sed 's/^/- `/; s/$/`/' <<< "$conflicts")"
else
  body+="

The Android build runs on this branch; its APK is attached to the run."
fi
body+="

After merging and testing it, tag the merge commit \`$tag-romm1\` to publish a release."

gh pr create --repo "$GITHUB_REPOSITORY" --base "$base" --head "$branch" \
  --title "Merge Dolphin $tag" --body "$body"

if [[ -z "$conflicts" ]]; then
  gh workflow run android.yml --repo "$GITHUB_REPOSITORY" --ref "$branch"
fi
