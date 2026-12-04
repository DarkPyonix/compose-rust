# Sourced by build-compose.sh, publish-window.sh, publish-window-mobile.sh and
# scripts/publish-skiko-awt.sh (scripts/tests/fork-dev-version.test.sh tests it).
#
# The fork publishes every line as <upstream>-ext.<N>, and a commit past its release of N still
# says -ext.<N> in its files. Publishing such a commit under -ext.<N> would put different
# content at the released coordinates in ~/.m2, which every checkout on the machine reads, and a
# build of another branch would link it without knowing. So a pin past the release names
# <upstream>-ext.<N>-dev in build-compose.sh, and the fork's builds publish it as that: the
# Compose build with -Pextended.publication.dev=true, and the Amper window projects and
# skiko-awt's script, which name the version in their own files, with those files rewritten
# to -dev in the fetched checkout first. This is what the fork's own publish-local-all.sh --dev
# does (its extended/dev-version.sh); the fetched checkouts here hold only extended/window or
# extended/skiko, so the rewrite is repeated here.

# True when the version is a development build of a fork release.
fork_is_dev_version() { # <version>
    [[ "$1" == *-dev ]]
}

# The release a version is a build of: 1.13.0-rc01-ext.1 for 1.13.0-rc01-ext.1-dev.
fork_release_version() { # <version>
    echo "${1%-dev}"
}

# In a fetched fork directory, rewrites every <release> to <release>-dev in the files that name
# it, documentation and tests aside, when <version> is a -dev one. A version that already says
# -dev stays as it is, so running it twice changes nothing. A release version changes nothing.
#
# The exclusions are matched here, against each path relative to <dir>, not with grep's
# --exclude: BSD grep (macOS) matches --exclude against the whole path it walked, so a fork
# fetched under any directory whose name holds "test" had every file excluded, while GNU grep
# matches the base name only.
fork_dev_version_apply() { # <dir> <version>
    local dir="$1" version="$2" release file rel name
    fork_is_dev_version "$version" || return 0
    release="$(fork_release_version "$version")"
    while IFS= read -r file; do
        [[ -n "$file" ]] || continue
        rel="${file#./}"
        name="${rel##*/}"
        case "$name" in *.md | *test*) continue ;; esac
        case "/$rel" in */test/* | */tests/* | */.git/*) continue ;; esac
        RELEASE="$release" perl -pi -e 's/\Q$ENV{RELEASE}\E(?!-dev)/$ENV{RELEASE}-dev/g' "$dir/$rel"
    done < <(cd "$dir" && command grep -rlF -- "$release" . || true)
}
