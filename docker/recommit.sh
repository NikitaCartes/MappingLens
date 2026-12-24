#!/bin/sh
# recommit.sh <repository> <folder>: gives new sources to versions that a source repository already holds.
# The folder holds the new files of each version in a folder with the name of the version.
#
# GitCraft commits the versions in a chain, so a change of one version gives a new id to every later
# commit. A later commit keeps its files, its message and its dates here. The ids are the same as the
# ids that GitCraft gives when it commits all of these versions again.
set -eu
GIT_DIR=$1/.git
export GIT_DIR
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# $tmp/tree/<commit> holds the new tree of a commit, and $tmp/new/<commit> the commit that replaces it.
mkdir "$tmp/tree" "$tmp/new"

for sources in "$2"/*/; do
	[ -d "$sources" ] || continue
	commit=$(git rev-parse --verify --quiet "refs/tags/$(basename "$sources")^{commit}") || continue
	GIT_INDEX_FILE=$tmp/index git --work-tree="$sources" -c core.autocrlf=false -c core.fileMode=false add --all --force "$sources"
	tree=$(GIT_INDEX_FILE=$tmp/index git write-tree)
	rm "$tmp/index"
	[ "$tree" = "$(git rev-parse "$commit^{tree}")" ] || echo "$tree" > "$tmp/tree/$commit"
done

git rev-list --topo-order --reverse --parents --all | while read -r commit parents; do
	edit=
	[ -f "$tmp/tree/$commit" ] && edit="1s/.*/tree $(cat "$tmp/tree/$commit")/;"
	for parent in $parents; do
		[ -f "$tmp/new/$parent" ] && edit="${edit}1,/^\$/s/^parent $parent\$/parent $(cat "$tmp/new/$parent")/;"
	done
	[ -z "$edit" ] || git cat-file commit "$commit" | sed "$edit" | git hash-object -t commit -w --stdin > "$tmp/new/$commit"
done

git for-each-ref --format='%(refname) %(objectname) %(objecttype) %(*objectname)' | while read -r ref id type target; do
	[ -f "$tmp/new/${target:-$id}" ] || continue
	new=$(cat "$tmp/new/${target:-$id}")
	[ "$type" = tag ] && new=$(git cat-file tag "$id" | sed "1s/.*/object $new/" | git hash-object -t tag -w --stdin)
	echo "update $ref $new $id"
done | git update-ref --stdin
echo "[recommit] $(ls "$tmp/tree" | wc -l) versions have new sources, $(ls "$tmp/new" | wc -l) commits are new"
