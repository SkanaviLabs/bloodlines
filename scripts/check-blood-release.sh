#!/usr/bin/env bash
# Checks the plugin against an official Blood release.
#
#   scripts/check-blood-release.sh              check the newest release
#   scripts/check-blood-release.sh 0.0.22       check that release
#   scripts/check-blood-release.sh --status     compare the newest release with bloodVersion;
#                                               exit code 10 when a newer one is out
#
# The compiler and the sources are kept in build/blood-release/<version>. Set LOCAL_IDE_PATH to use an
# installed IntelliJ IDEA. Reports: build/blood-release/<version>/{corpus,agreement}.txt
set -euo pipefail

repo=https://github.com/anomalyco/blood
root=$(cd "$(dirname "$0")/.." && pwd)
supported=$(sed -n 's/^bloodVersion=//p' "$root/gradle.properties")

die() { echo "error: $*" >&2; exit 1; }

latest() {
    local url
    url=$(curl -fsS --retry 3 -o /dev/null -w '%{redirect_url}' "$repo/releases/latest")
    [[ $url == */tag/v* ]] || die "cannot tell the newest Blood release from '$url'"
    echo "${url##*/tag/v}"
}

if [[ ${1:-} == --status ]]; then
    newest=$(latest)
    echo "supported=$supported newest=$newest"
    [[ $newest == "$supported" ]] || exit 10
    exit 0
fi

version=${1:-$(latest)}
version=${version#v}
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$ ]] || die "not a version: $version"

case "$(uname -s)-$(uname -m)" in
    Darwin-arm64) platform=macos-arm64 ;;
    Linux-x86_64) platform=linux-x86_64 ;;
    Linux-aarch64 | Linux-arm64) platform=linux-arm64 ;;
    *) die "Blood publishes no compiler for this machine" ;;
esac

work=$root/build/blood-release/$version
mkdir -p "$work"

if [[ ! -x $work/compiler/blood ]]; then
    archive=blood-$version-$platform.tar.gz
    curl -fsSL --retry 3 -o "$work/$archive" "$repo/releases/download/v$version/$archive"
    curl -fsSL --retry 3 -o "$work/SHA256SUMS.txt" "$repo/releases/download/v$version/SHA256SUMS.txt"
    (cd "$work" && grep -F "$archive" SHA256SUMS.txt | shasum -a 256 -c -) || die "wrong checksum: $archive"
    rm -rf "$work/compiler.part" "$work/compiler"
    mkdir "$work/compiler.part"
    tar -xzf "$work/$archive" -C "$work/compiler.part"
    mv "$work/compiler.part" "$work/compiler"
    rm "$work/$archive"
fi

if [[ ! -d $work/source ]]; then
    rm -rf "$work/source.part"
    git -c advice.detachedHead=false clone --quiet --depth 1 --branch "v$version" "$repo.git" "$work/source.part"
    mv "$work/source.part" "$work/source"
fi

echo "Checking against Blood $version (the plugin supports $supported)"
rm -f "$work/corpus.txt" "$work/agreement.txt"
cd "$root"
status=0
BLOOD_COMPILER=$work/compiler/blood BLOOD_CORPUS=$work/source \
BLOOD_CORPUS_SECONDS=${BLOOD_CORPUS_SECONDS:-1800} \
BLOOD_CORPUS_REPORT=$work/corpus.txt BLOOD_AGREEMENT_REPORT=$work/agreement.txt \
    ./gradlew test --rerun --tests '*BloodCorpusTest' --tests '*BloodCompilerAgreementTest' --console=plain || status=$?
for report in corpus agreement; do
    if [[ -s $work/$report.txt ]]; then echo "$report: $(head -1 "$work/$report.txt")"; else echo "$report: did not run"; status=1; fi
done
[[ $status == 0 ]] || die "Blood $version needs changes in the plugin; reports are in $work"
echo "The plugin agrees with Blood $version."
