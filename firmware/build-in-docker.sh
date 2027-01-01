#!/bin/sh
# Builds the CGD1+ firmware (out/CGD1.bin) inside a throwaway container, without network.
#
# Needs: Docker and the Telink Linux toolchain zip "LinuxToolChain2020-06-26.zip"
# (linked from pvvx/ATC_MiThermometer README: https://yadi.sk/d/pt_qTBB-t24i9A,
# sha256 5c98366922cdd87fff7359b02ded4f77de04d0b4a495c91b9eea558f62dc3a6f),
# and an image with make and python3 (e.g. `docker build -t buwudzik-fw-build` from a
# Debian image with those two packages).
#
# Usage: ./build-in-docker.sh /path/to/LinuxToolChain2020-06-26.zip [image]
set -eu
ZIPDIR=$(cd "$(dirname "$1")" && (pwd -W 2>/dev/null || pwd))
ZIPNAME=$(basename "$1")
IMAGE=${2:-buwudzik-fw-build}
HERE=$(cd "$(dirname "$0")" && (pwd -W 2>/dev/null || pwd))
mkdir -p "$HERE/out"
MSYS_NO_PATHCONV=1 docker run --rm --network none \
    -v "$ZIPDIR:/tc:ro" -e ZIPNAME="$ZIPNAME" -v "$HERE:/src:ro" -v "$HERE/out:/out" "$IMAGE" sh -ec '
    cd /tmp
    python3 -c "import zipfile; import os; zipfile.ZipFile(\"/tc/\" + os.environ[\"ZIPNAME\"]).extractall(\"/tmp\")"
    tar xzf "/tmp/LinuxToolChain2020-06-26/Linux Tool Chain/Linux_tools-2020-06-26.tgz"
    sh Linux_tools/telinksdk_161215_all.bz2.run --noexec --target /opt/tk >/dev/null 2>&1
    tar xjf /opt/tk/tc32.tar.bz2 -C /opt
    # The toolchain ships no C library headers: let GCC'"'"'s own <stdint.h> be found.
    mkdir -p /opt/tc32/tc32-elf/include
    echo "#include <stdint-gcc.h>" > /opt/tc32/tc32-elf/include/stdint.h
    # ... nor <string.h>: declare the few functions the CGD1 code uses (the SDK implements them).
    printf "%s\n" "#pragma once" \
        "void *memmove(void *dest, const void *src, unsigned int n);" \
        "void *memset(void *d, int c, unsigned int n);" \
        "void *memcpy(void *des_ptr, const void *src_ptr, unsigned int n);" \
        "int memcmp(const void *s1, const void *s2, unsigned int n);" \
        "unsigned int strlen(const char *s);" > /opt/tc32/tc32-elf/include/string.h
    cp -r /src /build && cd /build && rm -rf out
    make -f MakeCGD1 TC32_PATH=/opt/tc32/bin/
    cp CGD1.bin /out/CGD1.bin
    ls -l /out/CGD1.bin'
