FROM rust:1.75.0-bookworm
ENV ANDROID_HOME=/opt/android GRADLE_USER_HOME=/cache/gradle
ENV PATH="${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/build-tools/36.0.0:${PATH}"
RUN apt-get update && apt-get install -y --no-install-recommends \
    openjdk-17-jdk-headless unzip zip clang libclang-dev cmake ninja-build nasm \
    pkg-config python3 curl git util-linux autoconf automake libtool yasm gettext \
    && rm -rf /var/lib/apt/lists/*
RUN curl -fsSL https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip -o /tmp/sdk.zip \
    && mkdir -p "$ANDROID_HOME/cmdline-tools" \
    && unzip -q /tmp/sdk.zip -d /tmp && rm /tmp/sdk.zip \
    && mv /tmp/cmdline-tools "$ANDROID_HOME/cmdline-tools/latest" \
    && yes | sdkmanager --licenses >/dev/null \
    && sdkmanager 'platforms;android-36' 'build-tools;35.0.0' 'build-tools;36.0.0' 'ndk;28.2.13676358'
WORKDIR /work
COPY release.sh /release.sh
RUN sed -i 's/\r$//' /release.sh
ENTRYPOINT ["bash", "/release.sh"]
