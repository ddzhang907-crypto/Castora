"""Synthetic public-transform vectors plus independently implemented pairing and AES media encryption."""

from hashlib import sha512

from cryptography.hazmat.primitives.asymmetric import ed25519, x25519
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes


def negotiate(control, receiver_key):
    signing = ed25519.Ed25519PrivateKey.generate()
    identity = signing.public_key().public_bytes_raw()
    ephemeral = x25519.X25519PrivateKey.generate()
    client = ephemeral.public_key().public_bytes_raw()
    _, public = control.request("POST", identity, path="/pair-setup")
    assert public == receiver_key
    _, response = control.request(
        "POST", b"\x01\0\0\0" + client + identity, path="/pair-verify"
    )
    assert len(response) == 96
    server = response[:32]
    shared = ephemeral.exchange(x25519.X25519PublicKey.from_public_bytes(server))
    key = sha512(b"Pair-Verify-AES-Key" + shared).digest()[:16]
    iv = sha512(b"Pair-Verify-AES-IV" + shared).digest()[:16]
    cipher = Cipher(algorithms.AES(key), modes.CTR(iv)).encryptor()
    ed25519.Ed25519PublicKey.from_public_bytes(public).verify(
        cipher.update(response[32:]), server + client
    )
    control.request(
        "POST",
        bytes(4) + cipher.update(signing.sign(client + server)),
        path="/pair-verify",
    )
    first = bytearray(b"FPLY\x03\x01\x01\0\0\0\0\x04\x02\0\x02\0")
    invalid = first.copy()
    invalid[14] = 4
    control.request("POST", invalid, expected=400, path="/fp-setup")
    _, response = control.request("POST", first, path="/fp-setup")
    assert (
        len(response) == 142
        and response[:7] == b"FPLY\x03\x01\x02"
        and response[13] == 2
    )
    message = bytearray((i * 23 + 11) % 256 for i in range(164))
    message[:12] = b"FPLY\x03\x01\x03\0\0\0\0\x98"
    message[12] = 2
    _, response = control.request("POST", message, path="/fp-setup")
    assert response == b"FPLY\x03\x01\x04\0\0\0\0\x14" + message[144:]
    wrapped = bytes((i * 17 + 29) % 256 for i in range(72))
    # Independently evaluated with the pinned original PlayFair transform.
    unwrapped = bytes.fromhex("9c2ff164a645d1c2c897bf0b15b96741")
    media_key = sha512(unwrapped + shared).digest()[:16]
    audio_iv = bytes(range(16))
    video_key = sha512(b"AirPlayStreamKey12345" + media_key).digest()[:16]
    video_iv = sha512(b"AirPlayStreamIV12345" + media_key).digest()[:16]
    video = Cipher(algorithms.AES(video_key), modes.CTR(video_iv)).encryptor()

    def audio(data):
        encrypted = len(data) // 16 * 16
        cipher = Cipher(algorithms.AES(media_key), modes.CBC(audio_iv)).encryptor()
        return cipher.update(data[:encrypted]) + cipher.finalize() + data[encrypted:]

    return {"ekey": wrapped, "eiv": audio_iv, "et": 32}, video.update, audio
