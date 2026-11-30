# U1 Bridge backend: FastAPI + Snapmaker Orca CLI (headless) + U1 profiles. x86-64 only.
# Build:  docker build --platform linux/amd64 -t u1bridge-backend backend/
# The slicer AppImage is downloaded from Snapmaker's GitHub release and checked against a pinned hash.

FROM ubuntu:24.04 AS orca
ARG ORCA_URL=https://github.com/Snapmaker/OrcaSlicer/releases/download/v2.4.2/Snapmaker_Orca_Linux_ubuntu_2404_V2.4.2.AppImage
ARG ORCA_SHA256=aa0a0fd603f8070911edd6346dafc388daf75e1d3fe08cff8f8c910e36f07b58
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl squashfs-tools python3 \
 && rm -rf /var/lib/apt/lists/*
RUN curl -fsSL -o /tmp/orca.AppImage "$ORCA_URL" \
 && echo "$ORCA_SHA256  /tmp/orca.AppImage" | sha256sum -c - \
 # squashfs payload starts where the ELF runtime ends (end of its section header table)
 && OFF=$(python3 -c "import struct;d=open('/tmp/orca.AppImage','rb').read(64);s=struct.unpack_from('<Q',d,0x28)[0];e,n=struct.unpack_from('<HH',d,0x3A);print(s+e*n)") \
 && unsquashfs -q -o "$OFF" -d /opt/orca /tmp/orca.AppImage && rm /tmp/orca.AppImage

FROM ubuntu:24.04
ENV DEBIAN_FRONTEND=noninteractive PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
# The slicer binary links against GTK3/WebKitGTK/GStreamer/GL even in CLI mode (no display is used).
RUN apt-get update && apt-get install -y --no-install-recommends \
      libopengl0 libglu1-mesa libgl1 libegl1 libgtk-3-0t64 libwebkit2gtk-4.1-0 libgstreamer1.0-0 \
      libgstreamer-plugins-base1.0-0 libwayland-egl1 libfontconfig1 libdbus-1-3 \
      python3 python3-venv ca-certificates \
 && rm -rf /var/lib/apt/lists/*
COPY --from=orca /opt/orca /opt/orca
WORKDIR /srv
COPY requirements.txt .
RUN python3 -m venv /srv/venv && /srv/venv/bin/pip install --no-cache-dir -r requirements.txt
COPY app ./app
RUN useradd -m -u 10001 bridge && mkdir -p /data && chown bridge /data
USER bridge
ENV DATA_DIR=/data ORCA_BIN=/opt/orca/AppRun PROFILES_DIR=/opt/orca/resources/profiles/Snapmaker \
    SLICER_MODE=orca SLICER_VERSION="Snapmaker Orca 2.4.2"
EXPOSE 8000
CMD ["sh", "-c", "exec /srv/venv/bin/uvicorn app.main:app --host 0.0.0.0 --port ${PORT:-8000} --proxy-headers"]
