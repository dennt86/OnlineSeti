"""Loopback-only test of the LAN rule against a SOCKS upstream that goes offline."""
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier, BrokenBarrierError
import ipaddress
import json
import secrets
import select
import socket
import struct
import subprocess
import sys
import tempfile
import time
from contextlib import contextmanager, closing
from pathlib import Path

HOST = "127.0.0.1"
KEY = secrets.token_hex(24)
USER = "fixture"
AUTH = [{"username": USER, "password": KEY}]


def local(family, kind):
    s = socket.socket(family, kind)
    s.bind((HOST if family == socket.AF_INET else "::1", 0))
    s.settimeout(3)
    if kind == socket.SOCK_STREAM:
        s.listen()
    return s


def inbound(tag, protocol, port):
    return dict(tag=tag, type=protocol, listen=HOST, listen_port=port, users=AUTH)


@contextmanager
def core(config):
    with tempfile.TemporaryDirectory() as folder:
        path = Path(folder, "local.json")
        path.write_text(json.dumps(config))
        proc = subprocess.Popen([sys.argv[1], "run", "-c", str(path)], stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL)
        try:
            for _ in range(60):
                if proc.poll() is not None:
                    raise RuntimeError("local core startup failed")
                try:
                    socket.create_connection((HOST, config["inbounds"][0]["listen_port"]), .1).close()
                    break
                except OSError:
                    time.sleep(.1)
            else:
                raise RuntimeError("local core did not listen")
            yield proc
        finally:
            proc.terminate()
            proc.wait(timeout=5)


def read(s, n):
    buf = b""
    while len(buf) < n:
        part = s.recv(n - len(buf))
        if not part:
            raise ConnectionError("closed")
        buf += part
    return buf


def target(addr):
    ip = ipaddress.ip_address(addr[0])
    return bytes([1 if ip.version == 4 else 4]) + ip.packed + struct.pack("!H", addr[1])


def negotiate(c, relay, protocol, dest, host, user, key):
    import base64
    udp = protocol in ("udp", "dns-udp")
    if protocol == "http":
        authority = (dest[0] if ":" not in dest[0] else "["+dest[0]+"]")+":"+str(dest[1])
        auth = base64.b64encode((user+":"+key).encode()).decode()
        c.sendall(f"CONNECT {authority} HTTP/1.1\r\nHost: {authority}\r\nProxy-Authorization: Basic {auth}\r\n\r\n".encode())
        reply = b""
        while not reply.endswith(b"\r\n\r\n"):
            if len(reply) >= 16384: raise ConnectionError("oversized HTTP header")
            reply += read(c, 1)
        if b" 200 " not in reply:
            raise ConnectionError("proxy refused")
    else:
        c.sendall(b"\5\1\2")
        assert read(c,2)==b"\5\2"
        c.sendall(bytes([1,len(user.encode())])+user.encode()+bytes([len(key.encode())])+key.encode())
        assert read(c,2)==b"\1\0"
        c.sendall(bytes([5,3 if udp else 1,0])+target(relay.getsockname() if udp else dest))
        h = read(c,4)
        if h[1]:
            raise ConnectionError("proxy refused")
        addr = read(c,4 if h[3]==1 else 16)
        port = int.from_bytes(read(c,2),"big")
        if udp:
            assert addr in (socket.inet_aton(host), bytes(4))
            return port


def attempt(origin, protocol, up, cut=None):
    dest = origin.getsockname()
    udp = protocol in ("udp", "dns-udp")
    query = bytes.fromhex("432101000001000000000000") + b"\x05local\x07invalid\0\0\1\0\1"
    nxdomain = query[:2] + bytes.fromhex("8183") + query[4:]
    def frame(data):
        return struct.pack("!H", len(data)) + data if protocol == "dns-tcp" else data
    payload = frame(query) if protocol.startswith("dns-") else b"local-only"
    response = frame(nxdomain) if protocol.startswith("dns-") else payload
    with socket.create_connection((HOST, http if protocol == "http" else socks), 3) as c, closing(local(socket.AF_INET, socket.SOCK_DGRAM)) as relay:
        try:
            port = negotiate(c, relay, protocol, dest, HOST, USER, KEY)
            if udp:
                relay.sendto(bytes(3)+target(dest)+payload,(HOST,port))
            else:
                c.sendall(payload)
        except OSError:
            if up:
                raise
        arrived = bool(select.select([origin],[],[],3 if up else 1)[0])
        assert arrived == up, (protocol, dest[0], up, arrived)
        if not up:
            print(protocol, dest[0], "blocked", flush=True)
            return
        with closing(origin.dup() if udp else origin.accept()[0]) as peer:
            peer.settimeout(3)
            if udp:
                packet, source = peer.recvfrom(1024)
                assert packet == payload
                peer.sendto(response,source)
                assert relay.recv(1024).endswith(response)
            else:
                assert read(peer,len(payload)) == payload
                peer.sendall(response)
                assert read(c,len(response)) == response
            if cut is not None:
                cut.wait(timeout=15)
                try:
                    if udp:
                        relay.sendto(bytes(3)+target(dest)+payload,(HOST,port))
                    else:
                        c.sendall(payload)
                except OSError:
                    pass
                # Detect both reuse and a silent new direct connection.
                watched = [origin] if udp else [origin, peer]
                deadline = time.monotonic() + 2
                while time.monotonic() < deadline:
                    ready = select.select(watched, [], [], max(0, deadline-time.monotonic()))[0]
                    assert origin not in ready, (protocol, dest[0], "direct fallback")
                    if peer in ready:
                        try:
                            assert not peer.recv(1024), "data delivered after cut"
                        except ConnectionResetError:
                            pass
                        watched.remove(peer)
            print(protocol, dest[0], "relayed then cut" if cut else "relayed", flush=True)


def probe(family, protocol, up=True, cut=None):
    kind = socket.SOCK_DGRAM if protocol in ("udp","dns-udp") else socket.SOCK_STREAM
    with closing(local(family, kind)) as origin:
        attempt(origin, protocol, up, cut)


def stop(proc):
    proc.terminate()
    proc.wait(timeout=5)


def require_client_auth():
    # An unconfigured LAN client must not get a tunnel or reach the origin.
    with socket.create_connection((HOST, socks), 3) as c:
        c.sendall(bytes([5, 1, 0]))
        assert read(c, 2) == bytes([5, 255]), "SOCKS accepted no-auth"
    with closing(local(socket.AF_INET, socket.SOCK_STREAM)) as origin:
        authority = f"{HOST}:{origin.getsockname()[1]}"
        with socket.create_connection((HOST, http), 3) as c:
            c.sendall(f"CONNECT {authority} HTTP/1.1\r\nHost: {authority}\r\n\r\n".encode())
            assert read(c, 12).endswith(b" 407"), "HTTP did not request authentication"
        assert not select.select([origin], [], [], .5)[0], "unauthenticated origin connection"
    print("Unauthenticated SOCKS and HTTP refused", flush=True)


def cut_sessions(cases, proc):
    with ThreadPoolExecutor(max_workers=len(cases)) as pool:
        cut = Barrier(len(cases), action=lambda: stop(proc))
        def checked(family, protocol):
            try:
                probe(family, protocol, True, cut)
            except BrokenBarrierError:
                raise
            except Exception as exc:
                cut.abort()
                raise RuntimeError(f"{family.name} {protocol} failed") from exc
        tasks = [pool.submit(checked, family, protocol) for family, protocol in cases]
        # A waiting peer's broken barrier must not mask the failed connection.
        for task in sorted(tasks, key=lambda t: isinstance(t.exception(), BrokenBarrierError)):
            task.result()


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("assertions required")
    ports = [local(socket.AF_INET,socket.SOCK_STREAM) for _ in range(3)]
    socks,http,upstream = [s.getsockname()[1] for s in ports]
    for s in ports:
        s.close()
    front = dict(inbounds=[inbound("mixed-in","socks",socks),inbound("http-in","http",http)],
                 outbounds=[dict(type="socks",tag="proxy",server=HOST,server_port=upstream,**AUTH[0]),
                            dict(type="direct",tag="direct")],
                 route=dict(rules=[dict(inbound=["mixed-in","http-in"],action="route",outbound="proxy"),
                                   dict(ip_is_private=True,action="route",outbound="direct")],final="direct"))
    back = dict(inbounds=[inbound("up","socks",upstream)],outbounds=[dict(type="direct",tag="exit")],
                route=dict(rules=[dict(ip_cidr=["127.0.0.0/8","::1/128"],action="route",outbound="exit"),
                                  dict(action="reject")]))
    families = {"both": (socket.AF_INET, socket.AF_INET6), "ipv4": (socket.AF_INET,), "ipv6": (socket.AF_INET6,)}
    selected = sys.argv[2] if len(sys.argv) > 2 else "both"
    print("Loopback address families:", selected, flush=True)
    cases = [(family, protocol) for family in families[selected]
             for protocol in ("tcp","http","udp","dns-tcp","dns-udp")]
    with core(front) as listener:
        with core(back) as tunnel:
            require_client_auth()
            print("Stopping upstream")
            cut_sessions(cases, tunnel)
        for family, protocol in cases:
            probe(family, protocol, False)
            assert listener.poll() is None
        # The port can already be listening after a restart while the new
        # bridge refuses the old secret. Do not retry via the direct route.
        rejecting = dict(back, inbounds=[dict(back["inbounds"][0],
            users=[{"username": USER, "password": secrets.token_hex(24)}])])
        with core(rejecting) as denied:
            print("Upstream listening but authentication rejected", flush=True)
            for family, protocol in cases:
                probe(family, protocol, False)
                assert listener.poll() is None and denied.poll() is None
        with core(back):
            for family, protocol in cases:
                probe(family, protocol)
            print("Stopping listener with healthy upstream")
            cut_sessions(cases, listener)
            for port in (socks, http):
                with socket.socket() as test:
                    test.settimeout(2)
                    assert test.connect_ex((HOST,port)) != 0, "listener still open"
            with core(front):
                require_client_auth()
                for family, protocol in cases:
                    probe(family, protocol)
