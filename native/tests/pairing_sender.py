"""Verify a Castora receiver on the selected LAN. Uses Python cryptography on the sending side only."""

import argparse
from contextlib import closing
from hashlib import sha512
from http.client import HTTPConnection

from cryptography.hazmat.primitives.asymmetric import ed25519, x25519
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

from airplay_wire import verify_discovery


def verify_pairing(host, port, advertised):
    signing = ed25519.Ed25519PrivateKey.generate()
    sender_identity = signing.public_key().public_bytes_raw()

    def post(conn, path, payload):
        conn.request(
            "POST", path, payload, {"Content-Type": "application/octet-stream"}
        )
        reply = conn.getresponse()
        return reply.status, reply.read()

    def challenge(conn):
        ephemeral = x25519.X25519PrivateKey.generate()
        sender = ephemeral.public_key().public_bytes_raw()
        code, reply = post(
            conn, "/pair-verify", bytes([1, 0, 0, 0]) + sender + sender_identity
        )
        assert code == 200 and len(reply) == 96, (code, len(reply))
        receiver = reply[:32]
        secret = ephemeral.exchange(x25519.X25519PublicKey.from_public_bytes(receiver))
        key = sha512(b"Pair-Verify-AES-Key" + secret).digest()[:16]
        iv = sha512(b"Pair-Verify-AES-IV" + secret).digest()[:16]
        stream = Cipher(algorithms.AES(key), modes.CTR(iv)).encryptor()
        advertised.verify(stream.update(reply[32:]), receiver + sender)
        return bytes(4) + stream.update(signing.sign(sender + receiver))

    with closing(HTTPConnection(host, port, timeout=5)) as first:
        code, key = post(first, "/pair-setup", sender_identity)
        assert code == 200 and key == advertised.public_bytes_raw()
        finish = challenge(first)
        with closing(HTTPConnection(host, port, timeout=5)) as other:
            assert post(other, "/pair-verify", finish)[0] == 403
        assert post(first, "/pair-verify", finish) == (200, b"")
    with closing(HTTPConnection(host, port, timeout=5)) as conn:
        finish = challenge(conn)
        assert (
            post(conn, "/pair-verify", finish[:-1] + bytes([finish[-1] ^ 1]))[0] == 403
        )
    with closing(HTTPConnection(host, port, timeout=5)) as conn:
        assert post(conn, "/pair-verify", challenge(conn)) == (200, b"")
    with closing(HTTPConnection(host, port, timeout=5)) as conn:
        assert post(conn, "/pair-verify", b"") == (200, b"")
        challenge(conn)
        assert post(conn, "/pair-setup", sender_identity) == (
            200,
            advertised.public_bytes_raw(),
        )
        assert post(conn, "/pair-verify", challenge(conn)) == (200, b"")
    with closing(HTTPConnection(host, port, timeout=5)) as conn:
        stale = challenge(conn)
        assert post(conn, "/pair-setup", sender_identity)[0] == 200
        assert post(conn, "/pair-verify", stale)[0] == 403
    with closing(HTTPConnection(host, port, timeout=5)) as conn:
        challenge(conn)
        assert post(conn, "/pair-setup", sender_identity)[0] == 200
        assert post(conn, "/play", b"")[0] == 403
    with closing(HTTPConnection(host, port, timeout=5)) as conn:
        challenge(conn)
        conn.request("POST", "/pair-pin-start", b"", {"X-Apple-HKP": "4"})
        assert conn.getresponse().status == 455
    print(
        "PASS installation signature, mutual verification, cached-key reconnect and new challenge after key fetch; stale proofs and premature media rejected"
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("local")
    parser.add_argument("receiver")
    args = parser.parse_args()
    port, txt = verify_discovery(args.local, args.receiver, True)
    verify_pairing(
        args.receiver,
        port,
        ed25519.Ed25519PublicKey.from_public_bytes(bytes.fromhex(txt["pk"])),
    )
