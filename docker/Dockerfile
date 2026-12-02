# Dockerfile for RoadLens Automated Headless Build & Verification Environment (KPI 2.6)
FROM eclipse-temurin:21-jdk-jammy

# Set non-interactive debian frontend
ENV DEBIAN_FRONTEND=noninteractive

# Set environment variables for Android SDK
ENV ANDROID_SDK_ROOT=/opt/android-sdk
ENV ANDROID_HOME=/opt/android-sdk
ENV PATH="${PATH}:${ANDROID_SDK_ROOT}/cmdline-tools/latest/bin:${ANDROID_SDK_ROOT}/platform-tools"

# Install core build dependencies
RUN apt-get update && apt-get install -y --no-install-recommends \
    curl \
    unzip \
    git \
    bash \
    file \
    && rm -rf /var/lib/apt/lists/*

# Download, verify SHA-256 checksum, and install Android Command-Line Tools
RUN CMDLINE_TOOLS_SHA256="2d2d50857e4eb553af5a6dc3ad507a17adf43d115264b1afc116f95c92e5e258" && \
    mkdir -p ${ANDROID_SDK_ROOT}/cmdline-tools && \
    curl -fsSL -o /tmp/cmdline-tools.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip && \
    echo "${CMDLINE_TOOLS_SHA256}  /tmp/cmdline-tools.zip" | sha256sum -c - && \
    unzip -q /tmp/cmdline-tools.zip -d ${ANDROID_SDK_ROOT}/cmdline-tools && \
    mv ${ANDROID_SDK_ROOT}/cmdline-tools/cmdline-tools ${ANDROID_SDK_ROOT}/cmdline-tools/latest && \
    rm -f /tmp/cmdline-tools.zip

# Accept Android SDK licenses
RUN yes | sdkmanager --licenses > /dev/null

# Install required Android platform and build tools for compileSdk 37 and AGP 9.5.1
RUN sdkmanager "platform-tools" "platforms;android-37.0" "build-tools;36.0.0"

# Create dedicated non-root user and Gradle home directory
RUN groupadd --system roadlens && \
    useradd --system --gid roadlens --create-home --home-dir /home/roadlens --shell /bin/bash roadlens && \
    mkdir -p /app /home/roadlens/.gradle && \
    chown -R roadlens:roadlens /opt/android-sdk /app /home/roadlens

ENV GRADLE_USER_HOME=/home/roadlens/.gradle

# Set working directory for app build
WORKDIR /app

# Copy repository source code owned by non-root user
COPY --chown=roadlens:roadlens . /app/

# Normalize Windows CRLF line endings on gradlew and ensure execute permission
RUN sed -i 's/\r$//' ./gradlew && \
    chmod 0755 ./gradlew && \
    chown roadlens:roadlens ./gradlew

# Run container as dedicated non-root user
USER roadlens

# Default execution: run automated unit tests, JaCoCo coverage, and assemble debug APK
CMD ["./gradlew", "testDebugUnitTest", "createDebugUnitTestCoverageReport", "assembleDebug", "--no-daemon"]
