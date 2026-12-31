#!/bin/sh
# Prepares the virtual machine transport of guest_tests.py on a device with `adb root`: an Alpine root
# with QEMU and a guest kernel in /data/local/ars-alpine, about 300 MB. Needs network on both sides.
set -eu
version=${ALPINE_VERSION:-3.25.1}
branch=v${version%.*}
file=alpine-minirootfs-$version-aarch64.tar.gz
url=https://dl-cdn.alpinelinux.org/alpine/$branch/releases/aarch64/$file
root=/data/local/ars-alpine

directory=$(mktemp -d)
trap 'rm -rf "$directory"' EXIT
curl -fsSL -o "$directory/$file" "$url"
curl -fsSL -o "$directory/$file.sha256" "$url.sha256"
(cd "$directory" && shasum -a 256 -c "$file.sha256")

adb root
sleep 1
adb wait-for-device
adb push "$directory/$file" /data/local/tmp/ars-alpine.tgz
adb shell "set -e
mkdir -p $root
# Unpacking must not write into the device's own /dev.
umount $root/dev $root/proc 2>/dev/null || true
tar xzf /data/local/tmp/ars-alpine.tgz -C $root
rm /data/local/tmp/ars-alpine.tgz
echo 'nameserver 8.8.8.8' > $root/etc/resolv.conf
mountpoint -q $root/dev || mount -o bind /dev $root/dev
mountpoint -q $root/proc || mount -t proc proc $root/proc
export PATH=/usr/sbin:/usr/bin:/sbin:/bin HOME=/root TMPDIR=/tmp
chroot $root /sbin/apk update
chroot $root /sbin/apk add --no-progress qemu-system-aarch64 linux-virt virtiofsd
chroot $root /usr/bin/qemu-system-aarch64 --version"
