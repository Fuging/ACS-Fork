"""Tiny fake DNS server on 127.0.0.1:53 (needs root). Logs every query; answers A with 192.0.2.7.
Used by CI to prove that the patched cloudflared sends its DNS lookups to $ACS_RESOLV_CONF's nameserver."""
import socket, struct, sys
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(("127.0.0.1", 53))
s.settimeout(float(sys.argv[1]) if len(sys.argv) > 1 else 15)
print("fake DNS up", flush=True)
try:
    while True:
        data, addr = s.recvfrom(512)
        # parse qname
        i, labels = 12, []
        while data[i] != 0:
            n = data[i]; labels.append(data[i+1:i+1+n].decode()); i += n + 1
        qtype = struct.unpack("!H", data[i+1:i+3])[0]
        print("   DNS QUERY received: %s type=%d" % (".".join(labels), qtype), flush=True)
        hdr = data[:2] + b"\x81\x80" + data[4:6] + (b"\x00\x01" if qtype == 1 else b"\x00\x00") + b"\x00\x00\x00\x00"
        q = data[12:i+5]
        ans = b"\xc0\x0c\x00\x01\x00\x01\x00\x00\x00\x3c\x00\x04" + bytes([192,0,2,7]) if qtype == 1 else b""
        s.sendto(hdr + q + ans, addr)
except socket.timeout:
    pass
