FROM rust:1-slim-trixie AS build
RUN apt-get update && apt-get install -y --no-install-recommends \
    build-essential ca-certificates cmake curl git libclang-dev libssl-dev \
    libwayland-dev libx11-dev libxkbcommon-dev pkg-config protobuf-compiler \
    && rm -rf /var/lib/apt/lists/*
RUN apt-get update && apt-get install -y --no-install-recommends sqlite3 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY Cargo.toml Cargo.lock build.rs ./
COPY libs/hbb_common/ libs/hbb_common/
COPY src/ src/
COPY docker/nas-sqlx-schema.sql ./
RUN --mount=type=cache,id=rustdesk-nas-registry,target=/usr/local/cargo/registry \
    --mount=type=cache,id=rustdesk-nas-git,target=/usr/local/cargo/git \
    --mount=type=cache,id=rustdesk-nas-target,target=/src/target \
    sqlite3 /tmp/rustdesk-build.sqlite3 < nas-sqlx-schema.sql && \
    (test -f src/version.rs || printf 'pub const VERSION: &str = "%s";\n' \
        "$(sed -n 's/^version[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' Cargo.toml | tr -d '\r' | head -1)" > src/version.rs) && \
    DATABASE_URL=sqlite:///tmp/rustdesk-build.sqlite3 \
    CARGO_HTTP_TIMEOUT=120 CARGO_HTTP_MULTIPLEXING=false CARGO_NET_RETRY=5 \
    cargo build --locked --release --bin hbbs --bin hbbr --bin rustdesk-utils && \
    install -D target/release/hbbs /out/hbbs && \
    install -D target/release/hbbr /out/hbbr && \
    install -D target/release/rustdesk-utils /out/rustdesk-utils

FROM debian:trixie-slim
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates libssl3t64 libwayland-client0 libx11-6 libxkbcommon0 \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /out/hbbs /out/hbbr /out/rustdesk-utils /usr/local/bin/
RUN hbbs --version && hbbr --version && test -x /usr/local/bin/rustdesk-utils
WORKDIR /data
