"""Exercise idle windows without replaying requests or losing partial HTTP/TLS data."""

import shutil
import socket
import ssl
import subprocess
import threading
import time
from contextlib import closing
from http.client import HTTPResponse, HTTPSConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from open_eos_bridge.ccapi import UrllibCcapiTransport, _CancellableSocketReader, _CcapiDownloadAbort
from open_eos_bridge.media_cancellation import MediaCancellation


def test_https_proxy_setup_keeps_standard_reader_until_connected(monkeypatch):
    monkeypatch.setattr("open_eos_bridge.ccapi._POLL_DOWNLOAD_READS", True)
    owner = _CcapiDownloadAbort(MediaCancellation())
    _, handler = owner.handlers()
    monkeypatch.setattr(handler, "do_open", lambda connection, *args, **kwargs: connection)
    connection = handler.https_open(None)("localhost", timeout=3)
    sock, peer = socket.socketpair()
    with sock, peer:
        def establish(proxy_connection):
            # HTTPSConnection.connect() parses the proxy CONNECT response before TLS.
            assert proxy_connection.response_class is HTTPResponse
            proxy_connection.sock = sock

        monkeypatch.setattr(HTTPSConnection, "connect", establish)
        try:
            connection.connect()
            assert connection.response_class is not HTTPResponse
        finally:
            connection.close()
            owner.release()


def test_download_reader_preserves_idle_timeout():
    reader, peer = socket.socketpair()
    with reader, peer:
        reader.settimeout(0.25)
        with _CancellableSocketReader(reader, reader.makefile("rb"), MediaCancellation()) as source:
            # Peer EOF bounds the test even if the idle deadline stops working.
            watchdog = threading.Timer(3, lambda: peer.shutdown(socket.SHUT_WR))
            watchdog.start()
            try:
                with pytest.raises(TimeoutError):
                    source.readinto(bytearray(1))
            finally:
                watchdog.cancel()
                watchdog.join()


@pytest.mark.parametrize("https", [False, True], ids=["http", "https"])
def test_download_preserves_slow_status_and_body(https, tmp_path, monkeypatch):
    monkeypatch.setattr("open_eos_bridge.ccapi._POLL_DOWNLOAD_READS", True)
    requests = []

    class SlowPeer(BaseHTTPRequestHandler):
        def do_GET(self):
            requests.append(self.path)
            for fragment in (b"HTTP/1.1 200", b" OK\r\nContent-Length: 4\r\n\r\nab", b"cd"):
                self.wfile.write(fragment)
                self.wfile.flush()
                if fragment != b"cd":
                    time.sleep(0.25)

        def log_message(self, *_):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), SlowPeer) as server:
        if https:
            openssl = shutil.which("openssl")
            if not openssl:
                pytest.skip("openssl CLI required to generate an ephemeral loopback certificate")
            cert, key = tmp_path / "cert.pem", tmp_path / "key.pem"
            subprocess.run(
                [openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                 "-subj", "/CN=localhost", "-addext", "subjectAltName=IP:127.0.0.1",
                 "-keyout", str(key), "-out", str(cert)],
                check=True, capture_output=True, timeout=15,
            )
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(cert, key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
            monkeypatch.setenv("SSL_CERT_FILE", str(cert))
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            url = f"{'https' if https else 'http'}://127.0.0.1:{server.server_port}/original"
            transport = UrllibCcapiTransport()
            with closing(transport.open_cancellable_stream("GET", url, cancellation=MediaCancellation(),
                                                           timeout=3)) as response:
                assert response.status == 200
                assert response.body.read() == b"abcd"
            assert requests == ["/original"]
        finally:
            server.shutdown()
            worker.join()
