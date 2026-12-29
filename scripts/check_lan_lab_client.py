"""Local smoke test for both copies of lan_lab_client, with no external listeners."""
import io
import socket
import socketserver
import struct
import threading
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, redirect_stdout
from types import SimpleNamespace

import check_lan_proxy as box
import lan_lab_client as client


def reply(data, dns):
    if dns:
        return data[:2] + b"\x81\x83" + data[4:]
    return data


class TCP(socketserver.BaseRequestHandler):
    def handle(self):
        c = self.request
        c.settimeout(4)
        try:
            while True:
                if self.server.dns:
                    size = box.read(c, 2)
                    c.sendall(size + reply(box.read(c, int.from_bytes(size, "big")), True))
                else:
                    c.sendall(box.read(c, 9))
        except OSError:
            return


class UDP(socketserver.BaseRequestHandler):
    def handle(self):
        data, sock = self.request
        sock.sendto(reply(data, self.server.dns), self.client_address)


def fixture(stack, dns):
    port = 0
    for family, host in [(socket.AF_INET, box.HOST), (socket.AF_INET6, "::1")]:
        for base, handler in [(socketserver.ThreadingTCPServer, TCP), (socketserver.UDPServer, UDP)]:
            cls = type("Local", (base,), {"address_family": family, "dns": dns, "daemon_threads": True})
            server = stack.enter_context(cls((host, port), handler))
            port = server.server_address[1]
            threading.Thread(target=server.serve_forever, args=(.05,), daemon=True).start()
            stack.callback(server.shutdown)
    return port


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("assertions required")
    with ExitStack() as stack:
        echo, dns = fixture(stack, False), fixture(stack, True)
        with box.local(socket.AF_INET, socket.SOCK_STREAM) as a, box.local(socket.AF_INET, socket.SOCK_STREAM) as b:
            socks, http = a.getsockname()[1], b.getsockname()[1]
        cfg = dict(inbounds=[box.inbound("mixed-in", "socks", socks), box.inbound("http-in", "http", http)],
                   outbounds=[dict(type="direct", tag="exit")],
                   route=dict(rules=[dict(ip_cidr=["127.0.0.1/32", "::1/128"], action="route", outbound="exit"),
                                     dict(action="reject")]))
        stack.enter_context(box.core(cfg))
        output = io.StringIO()
        with redirect_stdout(output), ThreadPoolExecutor(max_workers=2) as pool:
            jobs = []
            for label in "ab":
                args = SimpleNamespace(label=label, phone=box.HOST, http=http, socks=socks,
                                       v4=box.HOST, v6="::1", echo=echo, dns=dns, seconds=4)
                jobs.append(pool.submit(client.run, args, (box.USER, box.KEY)))
            for job in jobs:
                job.result()
        rows = [line.split() for line in output.getvalue().splitlines()]
        counts = Counter(tuple(row[1:5]) for row in rows if row[-1] == "reply")
        failures = [row for row in rows if row[-1] != "reply"]
        print("local client paths", len(counts), "replies", sum(counts.values()), "failures", len(failures))
        assert not failures, failures[:3]
        assert len(counts) == 40 and min(counts.values()) >= 2, counts
        assert all(row[5] == "1" for row in rows if row[4] == "stream")
