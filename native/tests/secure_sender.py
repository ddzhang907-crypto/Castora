"""Verify both transient pairing proofs and an encrypted RTSP exchange against the selected receiver."""

import argparse
from binascii import unhexlify
from contextlib import closing
from hashlib import sha512
from hmac import compare_digest
from http.client import HTTPConnection
import plistlib

from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
from pyatv.auth.hap_srp import hkdf_expand
from pyatv.auth.hap_tlv8 import read_tlv, write_tlv
from srptools import SRPClientSession, SRPContext, constants

from airplay_wire import verify_discovery


def exchange(conn, path, fields=None):
    body = write_tlv(fields) if fields else b""
    conn.request(
        "POST",
        path,
        body,
        {"X-Apple-HKP": "4", "Content-Type": "application/octet-stream"},
    )
    result = conn.getresponse()
    assert result.status == 200, (path, result.status)
    return read_tlv(result.read())


def read_exact(sock, size):
    data = bytearray()
    while len(data) < size:
        chunk = sock.recv(size - len(data))
        assert chunk, "premature encrypted channel close"
        data.extend(chunk)
    return bytes(data)


def verify(host, port, device_id):
    with closing(HTTPConnection(host, port, timeout=6)) as conn:
        exchange(conn, "/pair-pin-start")
        m2 = exchange(conn, "/pair-setup", {0: b"\0", 6: b"\1", 19: b"\x10"})
        assert m2[6] == b"\2" and len(m2[2]) == 16 and len(m2[3]) == 384
        srp = SRPClientSession(
            SRPContext(
                "Pair-Setup",
                "3939",
                prime=constants.PRIME_3072,
                generator=constants.PRIME_3072_GEN,
                hash_func=sha512,
            )
        )
        srp.process(m2[3].hex(), m2[2].hex())
        m4 = exchange(
            conn,
            "/pair-setup",
            {6: b"\3", 3: unhexlify(srp.public), 4: unhexlify(srp.key_proof)},
        )
        assert m4[6] == b"\4" and compare_digest(
            m4[4], unhexlify(srp.key_proof_hash)
        ), "receiver SRP proof"
        secret = unhexlify(srp.key)

        def cipher(direction):
            return ChaCha20Poly1305(
                hkdf_expand(
                    "Control-Salt", f"Control-{direction}-Encryption-Key", secret
                )
            )

        sock, send, receive = conn.sock, cipher("Write"), cipher("Read")
        query = b"GET /info RTSP/1.0\r\nCSeq: 41\r\n\r\n"
        # Split one RTSP message across two authenticated records and fragment one length field over TCP.
        for i, fragment in enumerate((query[:11], query[11:])):
            header = len(fragment).to_bytes(2, "little")
            record = header + send.encrypt(
                bytes(4) + i.to_bytes(8, "little"), fragment, header
            )
            sock.sendall(record[:1])
            sock.sendall(record[1:])
        response = bytearray()
        counter = 0
        while True:
            header = read_exact(sock, 2)
            size = int.from_bytes(header, "little")
            assert 0 < size <= 1024
            response.extend(
                receive.decrypt(
                    bytes(4) + counter.to_bytes(8, "little"),
                    read_exact(sock, size + 16),
                    header,
                )
            )
            counter += 1
            if b"\r\n\r\n" in response:
                headers, body = response.split(b"\r\n\r\n", 1)
                length = next(
                    int(h.split(b":")[1])
                    for h in headers.splitlines()
                    if h.lower().startswith(b"content-length:")
                )
                if len(body) == length:
                    break
        assert headers.startswith(b"RTSP/1.0 200") and b"CSeq: 41" in headers
        assert plistlib.loads(body)["deviceID"] == device_id
        print(
            "PASS independent SRP mutual proofs and fragmented encrypted RTSP device identity"
        )


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("local")
    p.add_argument("receiver")
    args = p.parse_args()
    port, txt = verify_discovery(args.local, args.receiver, True)
    verify(args.receiver, port, txt["deviceid"])
