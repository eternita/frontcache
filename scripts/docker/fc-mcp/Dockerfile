# syntax=docker/dockerfile:1
#
# frontedge-mcp image - the management API as MCP tools - built FROM the published distribution archive.
#
# An MCP client starts it as a subprocess and talks to it over stdin and stdout, so it is run with -i, never with -t
# (a terminal rewrites the stream) and never with -d. It listens on nothing: no EXPOSE, and no HEALTHCHECK - it lives
# as long as its client's session.
#
#   docker run -i --rm -e FRONTCACHE_EDGES -e FRONTCACHE_API_KEY pavlikovskiy/frontedge-mcp:2.17.0
#
# Build context is a staging directory assembled by scripts/docker/build-push-images.sh (this Dockerfile and the
# distribution tarball renamed to frontedge-mcp.tar.gz).
#
#   ./scripts/docker/build-push-images.sh 2.17.0 --only mcp
ARG FRONTCACHE_VERSION=2.17.0

FROM eclipse-temurin:25-jre
ARG FRONTCACHE_VERSION

# What the Frontcache layers are licensed under (the base image's own are its own). The distribution's
# LICENSE, NOTICE and THIRD-PARTY-NOTICES.txt arrive with the archive below.
LABEL org.opencontainers.image.licenses="Apache-2.0"

# ADD auto-extracts a local .tar.gz. The symlink keeps the paths below version-independent.
ADD frontedge-mcp.tar.gz /opt/
RUN test -d "/opt/frontedge-mcp-${FRONTCACHE_VERSION}" \
      || { echo "ERROR: archive did not expand to /opt/frontedge-mcp-${FRONTCACHE_VERSION} - wrong --build-arg FRONTCACHE_VERSION?" >&2; exit 1; } \
 && ln -s "/opt/frontedge-mcp-${FRONTCACHE_VERSION}" /opt/frontedge-mcp

# It writes nothing and binds nothing, so it needs no user of its own. A config file mounted from the host must be
# readable by this one: run it with --user <the file's owner>.
USER 65534:65534

ENTRYPOINT ["/opt/frontedge-mcp/bin/frontedge-mcp"]
