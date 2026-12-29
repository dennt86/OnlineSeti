"""Run on each lab client. No direct destination sockets, no automatic fallback."""
import argparse
import getpass
import ipaddress
import secrets
import socket
import struct
import time
import warnings
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone

from check_lan_proxy import negotiate, read, target


def exchange(c, relay, port, dest, protocol, label):
    dns = protocol.startswith("dns-")
    nonce = secrets.token_bytes(8)
    data = label.encode() + nonce
    if dns:
        name = label.encode() + nonce.hex().encode()
        data = nonce[:2] + bytes.fromhex("01000001000000000000") + bytes([len(name)]) + name + b"\x07invalid\0\0\1\0\1"
    if port is not None:
        header = bytes(3) + target(dest)
        relay.send(header + data)
        packet = relay.recv(4096)
        if not packet.startswith(header):
            raise ValueError("unexpected relay source")
        answer = packet[len(header):]
    elif dns:
        c.sendall(struct.pack("!H", len(data)) + data)
        answer = read(c, int.from_bytes(read(c, 2), "big"))
    else:
        c.sendall(data)
        answer = read(c, len(data))
    if dns:
        if (len(answer) < 12 or answer[:2] != nonce[:2] or not answer[2] & 128
                or answer[3] & 15 != 3 or answer[12:len(data)] != data[12:]):
            raise ValueError("expected NXDOMAIN")
    elif answer != data:
        raise ValueError("invalid echo")


def worker(args, credentials, end, ip, protocol, persistent):
    dest = (ip, args.dns if protocol.startswith("dns-") else args.echo)
    proxy = (args.phone, args.http if protocol == "http" else args.socks)
    seq = 0

    def log(state):
        print(datetime.now(timezone.utc).isoformat(timespec="milliseconds"), args.label,
              "v" + str(ipaddress.ip_address(ip).version), protocol,
              "stream" if persistent else "new", seq, state, flush=True)

    while time.monotonic() < end:
        seq += 1
        phase = "listener-unreachable"
        try:
            with socket.create_connection(proxy, 2) as c, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as relay:
                phase = "negotiation-failed"
                relay.settimeout(2)
                relay.bind((c.getsockname()[0], 0))
                port = negotiate(c, relay, protocol, dest, args.phone, *credentials)
                if port is not None:
                    if not port:
                        raise ValueError("invalid relay port")
                    relay.connect((args.phone, port))
                phase = "no-valid-reply"
                while True:
                    exchange(c, relay, port, dest, protocol, args.label)
                    log("reply")
                    if not persistent:
                        break
                    time.sleep(1)
                    if time.monotonic() >= end:
                        return
        except (OSError, AssertionError, ValueError):
            log(phase)
        time.sleep(1)


def run(args, credentials):
    end = time.monotonic() + args.seconds
    with ThreadPoolExecutor(max_workers=20) as pool:
        jobs = [pool.submit(worker, args, credentials, end, ip, protocol, persistent)
                for ip in (args.v4, args.v6)
                for protocol in ("tcp", "http", "udp", "dns-tcp", "dns-udp")
                for persistent in (False, True)]
        for job in jobs:
            job.result()


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("assertions required")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("label", choices=["a", "b"])
    parser.add_argument("phone", type=lambda s: str(ipaddress.IPv4Address(s)))
    parser.add_argument("v4", type=lambda s: str(ipaddress.IPv4Address(s)))
    parser.add_argument("v6", type=lambda s: str(ipaddress.IPv6Address(s)))
    for field in ("http", "socks", "echo", "dns"):
        parser.add_argument("--" + field, type=int, required=True)
    parser.add_argument("--seconds", type=int, default=120)
    options = parser.parse_args()
    if not ipaddress.ip_address(options.phone).is_private or not 1 <= options.seconds <= 900:
        parser.error("use a private phone IP and 1..900 seconds")
    if not all(1 <= port <= 65535 for port in (options.http, options.socks, options.echo, options.dns)):
        parser.error("invalid port")
    warnings.simplefilter("error", getpass.GetPassWarning)
    auth = (getpass.getpass("Proxy user: "), getpass.getpass("Proxy password: "))
    if any(not 1 <= len(field.encode()) <= 255 for field in auth):
        parser.error("credentials must contain 1..255 bytes each")
    run(options, auth)
