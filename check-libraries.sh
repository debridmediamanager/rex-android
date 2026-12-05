#!/usr/bin/env bash
# check-libraries.sh <apk or aab>...: refuses any library in lib/<abi>/ that needs a system library
# outside the few that live in /system/lib*. A program run from an app installed on adopted storage
# (/mnt/expand) gets no linker namespace links to the APEXes, so libandroid, libmediandk and their
# dependencies (libicu, libandroidicu) fail to load: "CANNOT LINK EXECUTABLE ... libicu.so not found".
set -euo pipefail
sdk=${ANDROID_HOME:?Set ANDROID_HOME}
ndk=${ANDROID_NDK_HOME:-$sdk/ndk/28.2.13676358}
case "$(uname -s)" in Darwin) host=darwin-x86_64 ;; *) host=linux-x86_64 ;; esac
readelf="$ndk/toolchains/llvm/prebuilt/$host/bin/llvm-readelf"
allowed="libc.so libdl.so liblog.so libm.so libz.so"
# MediaCodec, ffmpeg's only H.264 encoder, needs these; the app points LD_LIBRARY_PATH at the i18n APEX
# for it when installed on adopted storage (Runtime.nativeEnvironment).
allowed_ffmpeg="libandroid.so libmediandk.so"
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
bad=0
for archive; do
    unzip -Z1 "$archive" | grep -E '^(base/)?lib/[^/]+/[^/]+\.so$' > "$scratch/entries" || true
    test -s "$scratch/entries" || { echo "$archive holds no libraries" >&2; exit 1; }
    while read -r entry; do
        unzip -p "$archive" "$entry" > "$scratch/lib"
        allow="$allowed"
        [ "$(basename "$entry")" = libffmpeg.so ] && allow="$allow $allowed_ffmpeg"
        "$readelf" --needed-libs "$scratch/lib" | sed -n 's/^ *\(lib[^ ]*\.so\).*/\1/p' > "$scratch/needed"
        # Every Android library needs libc at least: none listed means readelf read nothing.
        grep -qx libc.so "$scratch/needed" || { echo "$archive: $entry lists no libc.so; can't read it" >&2; exit 1; }
        for needed in $(cat "$scratch/needed"); do
            case " $allow " in *" $needed "*) ;; *) echo "$archive: $entry needs $needed" >&2; bad=1 ;; esac
        done
    done < "$scratch/entries"
done
exit $bad
