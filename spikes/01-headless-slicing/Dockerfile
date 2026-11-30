# Spike: run Snapmaker Orca (Linux AppImage) CLI headless on x86_64 Ubuntu 24.04.
# The AppImage is extracted with unsquashfs (no FUSE, and no need to execute the
# AppImage runtime, which fails under binfmt emulation because of the AppImage magic bytes).
FROM ubuntu:24.04 AS extract
RUN apt-get update && apt-get install -y --no-install-recommends squashfs-tools python3 && rm -rf /var/lib/apt/lists/*
ARG APPIMAGE=Snapmaker_Orca_Linux_ubuntu_2404_V2.4.2.AppImage
COPY ${APPIMAGE} /tmp/orca.AppImage
# offset of the squashfs payload = end of the ELF runtime (section header table end)
RUN OFF=$(python3 -c "import struct;d=open('/tmp/orca.AppImage','rb').read(64);shoff=struct.unpack_from('<Q',d,0x28)[0];shentsize,shnum=struct.unpack_from('<HH',d,0x3A);print(shoff+shentsize*shnum)") \
 && unsquashfs -q -o $OFF -d /opt/orca /tmp/orca.AppImage && rm /tmp/orca.AppImage

FROM ubuntu:24.04
ENV DEBIAN_FRONTEND=noninteractive
# Runtime libs: the AppImage leaves out GTK3, WebKitGTK 4.1, GStreamer and GL. The binary is
# dynamically linked against them, so they must exist even for CLI-only use (no display needed).
RUN apt-get update && apt-get install -y --no-install-recommends \
      libopengl0 libglu1-mesa libgl1 libegl1 \
      libgtk-3-0t64 libwebkit2gtk-4.1-0 libgstreamer1.0-0 libgstreamer-plugins-base1.0-0 libwayland-egl1 libfontconfig1 libdbus-1-3 \
    && rm -rf /var/lib/apt/lists/*
COPY --from=extract /opt/orca /opt/orca
WORKDIR /work
