#!/bin/sh
# Runs on the Android side inside an Alpine root with linux-virt installed. Usage: make_initramfs.sh BINARIES OUTPUT
set -eu
binaries=$1 output=$2
kernel=$(ls /lib/modules)
root=$(mktemp -d)
mkdir -p "$root/bin" "$root/lib" "$root/lib/modules/$kernel"
cp /bin/busybox "$root/bin/"
cp /lib/ld-musl-aarch64.so.1 "$root/lib/"
cp "$binaries"/* "$root/bin/"
cp "$(dirname "$0")/init" "$root/init"
chmod 755 "$root/init" "$root"/bin/*
ln -s busybox "$root/bin/sh"
for module in virtio_pci vmw_vsock_virtio_transport virtiofs; do
    modprobe -S "$kernel" --show-depends "$module" | awk '$1 == "insmod" { print $2 }' | while read -r file; do
        mkdir -p "$root$(dirname "$file")"
        cp "$file" "$root$file"
    done
done
cp /lib/modules/"$kernel"/modules.builtin* /lib/modules/"$kernel"/modules.order "$root/lib/modules/$kernel/"
depmod -b "$root" "$kernel"
(cd "$root" && find . | busybox cpio -o -H newc 2>/dev/null | gzip -1) > "$output"
rm -rf "$root"
