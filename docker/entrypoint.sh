#!/bin/sh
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

# Starts as root for two things only, then runs the summarizer as an unprivileged user that can undo neither.
#
# 1. A firewall on what the container may connect to: the internet, and nothing with a private or local
#    address. Whoever broke into the summarizer would find no way from it to the machines of the home
#    network or to the Mac that hosts it. Connections coming in, and the answers to them, are untouched.
# 2. Dropping every privilege: the summarizer, yt-dlp and deno run as user ytsum with no
#    capabilities and no way to gain any, so the firewall cannot be changed from inside.
#
# If the firewall cannot be set, nothing starts.
set -eu

firewall() {   # firewall <iptables command> <private range>...
  ipt=$1; shift
  $ipt -F OUTPUT
  $ipt -A OUTPUT -o lo -j ACCEPT
  $ipt -A OUTPUT -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
  if [ "$ipt" = ip6tables ]; then
    # Finding the router on the local link, without which there is no IPv6 at all.
    for type in 133 134 135 136; do $ipt -A OUTPUT -p ipv6-icmp --icmpv6-type $type -j ACCEPT; done
  fi
  for range in "$@"; do $ipt -A OUTPUT -d "$range" -j REJECT; done
}

firewall iptables 10.0.0.0/8 172.16.0.0/12 192.168.0.0/16 169.254.0.0/16 100.64.0.0/10 127.0.0.0/8 224.0.0.0/4 \
  || { echo "entrypoint: could not set the IPv4 firewall; not starting" >&2; exit 1; }
if [ -e /proc/net/if_inet6 ]; then
  firewall ip6tables fc00::/7 fe80::/10 ff00::/8 ::1/128 \
    || { echo "entrypoint: could not set the IPv6 firewall; not starting" >&2; exit 1; }
fi

mkdir -p /data/home
chown ytsum:ytsum /data /data/home 2>/dev/null || true

# Memory: the embedding model takes about 700 MB of the heap and the library the rest, so the heap is
# given a fixed size (YTSUM_HEAP) and not a share of the machine. The serial collector has the least
# overhead of its own, and hands memory back once a peak has passed.
exec setpriv --reuid ytsum --regid ytsum --init-groups --inh-caps=-all --bounding-set=-all --no-new-privs \
  java --add-modules jdk.incubator.vector -XX:+UseSerialGC "-Xmx${YTSUM_HEAP:-1g}" \
  -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20 -jar /app/ytsum.jar /app/ytsum.properties
