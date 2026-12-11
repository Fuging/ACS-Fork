#!/usr/bin/env python3
"""
Patch Go's standard library so the pure-Go DNS resolver reads its configuration from the file
named by $ACS_RESOLV_CONF (falling back to /etc/resolv.conf).

Why: Android has no /etc/resolv.conf. A statically linked Go program (such as the upstream
cloudflared release) then falls back to 127.0.0.1:53 / [::1]:53 and every lookup fails with
"dial tcp: lookup api.trycloudflare.com on [::1]:53: read udp ...: connection refused".
Termux solves this by patching Go the same way; this script does it for ACS's own prefix.

Usage: patch-go-resolv.py <GOROOT>
"""
import re
import sys
from pathlib import Path

goroot = Path(sys.argv[1])
net_dir = goroot / "src" / "net"
target = net_dir / "dnsclient_unix.go"
if not target.is_file():
    sys.exit(f"{target} not found; is {goroot} a Go root?")

source = target.read_text(encoding="utf-8")
if "acsResolvConf()" in source:
    print("already patched")
    sys.exit(0)

out, replaced = [], 0
for line in source.splitlines(keepends=True):
    # only touch real code: skip comment lines
    if not line.lstrip().startswith("//") and '"/etc/resolv.conf"' in line:
        line = line.replace('"/etc/resolv.conf"', "acsResolvConf()")
        replaced += 1
    out.append(line)

if replaced < 2:
    sys.exit(f"expected to patch at least 2 call sites, patched {replaced}; Go layout changed?")

target.write_text("".join(out), encoding="utf-8")
(net_dir / "acs_resolv.go").write_text(
    "package net\n\n"
    'import "os"\n\n'
    "// acsResolvConf returns the resolv.conf path (patched in for Android, see patch-go-resolv.py).\n"
    "func acsResolvConf() string {\n"
    '\tif p := os.Getenv("ACS_RESOLV_CONF"); p != "" {\n'
    "\t\treturn p\n"
    "\t}\n"
    '\treturn "/etc/resolv.conf"\n'
    "}\n",
    encoding="utf-8",
)
print(f"patched {replaced} call sites in {target}")
