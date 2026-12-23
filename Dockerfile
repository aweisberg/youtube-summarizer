# Copyright 2026 Ariel Weisberg
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# The summarizer, the two programs it runs and the model it searches with, in one image. The claude
# program is not among them: it runs outside the container (scripts/claude-runner), with the Claude login.
# Rebuild it to take in updates, above all yt-dlp's, which must keep up with YouTube:
#   docker compose build --pull --no-cache && docker compose up -d

FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY pom.xml mvnw ./
COPY .mvn .mvn
COPY src/main src/main
RUN ./mvnw -q -DskipTests package

FROM eclipse-temurin:25-jre
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates curl unzip iptables python3 python3-venv \
 && rm -rf /var/lib/apt/lists/*

# yt-dlp with its JavaScript challenge solver, and deno to run that solver in.
RUN python3 -m venv /opt/yt-dlp \
 && /opt/yt-dlp/bin/pip install --no-cache-dir "yt-dlp[default]" \
 && ln -s /opt/yt-dlp/bin/yt-dlp /usr/local/bin/yt-dlp
RUN curl -fsSL -o /tmp/deno.zip \
      "https://github.com/denoland/deno/releases/latest/download/deno-$(uname -m)-unknown-linux-gnu.zip" \
 && unzip -q /tmp/deno.zip -d /usr/local/bin && rm /tmp/deno.zip

# The embedding model: numbers only, fetched at a fixed revision and checked against checksums.
COPY scripts/fetch-model /tmp/fetch-model
RUN /tmp/fetch-model /app/model > /dev/null && rm /tmp/fetch-model

RUN useradd --uid 10001 --home-dir /data/home --no-create-home --shell /usr/sbin/nologin ytsum
COPY --from=build /src/target/ytsum.jar /app/ytsum.jar
COPY --from=build /src/target/lib /app/lib
COPY docker/ytsum.properties /app/ytsum.properties
COPY docker/entrypoint.sh /app/entrypoint.sh

EXPOSE 8444
ENTRYPOINT ["/app/entrypoint.sh"]
