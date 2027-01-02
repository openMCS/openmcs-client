# syntax=docker/dockerfile:1
#
# OpenMCS Licence Information : AGPL-3.0-or-later
#

# The MC client image (openmcx-client): one build stage on the development image, then a slim Ubuntu image with
# only the client's run-time packages and the client stripped of its debug information (the same -O2 machine code),
# plus curl and Python for the lab's health checks. Build with tools/build-image, which stages this repository under
# /client and the needed openmcx-server files under /openmcx-server.

ARG DEV_IMAGE=openmcx-dev:0.7
ARG RUNTIME_BASE=ubuntu:26.04@sha256:a8417def3fc37c2d8cf513fe69ef871d415a45a27847779fae461c5047710edd
# The Ubuntu release of RUNTIME_BASE and of the development image (24.04 or 26.04): the library package names differ.
ARG UBUNTU=26.04

#------------------------------------------------------------------------------
# Build: the client and its test; a stripped copy for the runtime image.
FROM ${DEV_IMAGE} AS build
# The C++ compile goes through ccache, its cache in a BuildKit cache mount kept between builds (the same cache as
# openmcs-server's docker/Dockerfile): a change recompiles only the sources it touches. ccache keys on the
# preprocessed content, so the files tools/build-image stages afresh each time still hit it.
RUN apt-get update && apt-get install -y --no-install-recommends ccache && rm -rf /var/lib/apt/lists/*
ENV CCACHE_DIR=/ccache CCACHE_MAXSIZE=5G CCACHE_COMPILERCHECK=content
COPY openmcx-server /openmcx-server
COPY client /client
RUN --mount=type=cache,id=openmcx-ccache,target=/ccache \
    cmake -S /client -B /build -DCMAKE_BUILD_TYPE=RelWithDebInfo -DOPENMCX_SERVER_DIR=/openmcx-server \
      -DCMAKE_C_COMPILER_LAUNCHER=ccache -DCMAKE_CXX_COMPILER_LAUNCHER=ccache \
    && cmake --build /build --target mcx-client -j4 \
    && (ccache --show-stats --verbose | grep -E 'Hits|Misses' || true) \
    && python3 /client/tests/test_binary.py /build/mcx-client \
    && strip --strip-debug -o /build/mcx-client.stripped /build/mcx-client

#------------------------------------------------------------------------------
# Runtime: SIP and media (SRTP, AMR-WB, OpenH264 for MCVideo, TS 26.281), HTTP to the common services.
FROM ${RUNTIME_BASE} AS openmcx-client
ARG UBUNTU
ENV DEBIAN_FRONTEND=noninteractive
# The security updates since the base image was made; pebble (a service manager of that image, not a package) is not
# used here.
RUN case "$UBUNTU" in \
      24.04) libs="libxml2 libopenh264-7" ;; \
      26.04) libs="libxml2-16 libopenh264-8" ;; \
      *) echo "no package list for Ubuntu $UBUNTU (24.04 or 26.04)" >&2; exit 1 ;; \
    esac \
    && apt-get update && apt-get upgrade -y && apt-get install -y --no-install-recommends ca-certificates curl python3 \
       libcurl4t64 libssl3t64 libuuid1 libopencore-amrwb0 libvo-amrwbenc0 $libs \
    && rm -rf /var/lib/apt/lists/* /usr/bin/pebble
COPY --from=build /build/mcx-client.stripped /usr/local/bin/mcx-client
COPY openmcx-server/tools/healthcheck.py /healthcheck.py
COPY LICENSE NOTICE /usr/share/doc/openmcx-client/
# hostap's licence (BSD) for the MILENAGE of the IMS AKA ISIM (openmcs-server dependencies/hostap).
COPY openmcx-server/dependencies/hostap/README /usr/share/doc/openmcx-client/hostap-README
# libsrtp's licence (BSD-3-Clause): the client links the development image's libsrtp, built with OpenMCS's patch
# (openmcs-server dependencies/libsrtp), statically.
COPY --from=build /usr/local/share/doc/libsrtp/LICENSE /usr/share/doc/openmcx-client/libsrtp-LICENSE
# reSIProcate's licences (the Vovida Software License 1.0 and, for its bundled resolver, c-ares's): the client links
# the development image's rutil, resip and dum statically (openmcs-server dependencies/resiprocate).
COPY --from=build /opt/resiprocate/share/doc/resiprocate/LICENSE.md /usr/share/doc/openmcx-client/resiprocate-LICENSE.md
LABEL org.opencontainers.image.licenses="AGPL-3.0-or-later" \
      org.opencontainers.image.source="https://github.com/openMCS/openmcs-client"
WORKDIR /workspace
ENTRYPOINT ["/usr/local/bin/mcx-client"]
