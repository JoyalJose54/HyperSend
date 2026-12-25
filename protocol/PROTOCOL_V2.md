# HyperSend protocol v2

Used by both apps. The engines are `windows/HyperSend.Core/Session` and `android/.../session`. Integers are big-endian; `str` is a 2-byte length plus UTF-8.

## Discovery (UDP 5001)
The searching device broadcasts `HS2?\n<id>` on every interface, and also to the gateway on Windows. A device with the app open replies to the sender: `HS2!\n<id>\n<name>\n<kind>\n<tcp port>`. If a device answers on several links, USB is preferred over Wi-Fi.

## Pairing (TCP 5000)
1. Sender: `HS_CTL2\0`, then SHA-256(pubS + nonceS)
2. Receiver: pubR (65 bytes, uncompressed P-256), nonceR (16)
3. Sender: pubS, nonceS. The receiver checks them against step 1.

`transcript = SHA-256(commit + pubR + nonceR + pubS + nonceS)`, `prk = HKDF-Extract(salt = nonceS + nonceR, ECDH secret)`, and each key is `HKDF-Expand(prk, label + transcript, 32)`.

The 6-digit code comes from the label `hs2 sas`. Because the sender commits to its key first, an attacker in the middle has one guess in a million. This only protects users who compare the codes.

## Control messages
`length (4) | AES-256-GCM(type (1) + body) | tag (16)`. The length is authenticated. Each direction has its own key and a counter nonce.

| Type | Body |
|---|---|
| 1 Offer | kind (1), streams (1), chunk size (4), transfer id (16), device name, file count (4), then path and size (8) for each |
| 2 Accept | session id (8), bitmap length (4), bitmap of chunks already held |
| 3 Decline / 6 Cancel | reason |
| 4 Ack | count (4), chunk numbers (4 each) |
| 5 Complete | bytes (8), milliseconds (8) |
| 7 End | ends a speed test |
| 8 Ping | sent when otherwise idle; 15 s of silence ends the session |

## Data streams
Up to 16 connections. Each opens with `HS_DAT2\0 | session id (8) | stream id (4) | HMAC (32)`. A stream id is never accepted twice, since it selects the key.

Frames are `chunk (4) | length (4) | ciphertext | tag (16)`, with the first 8 bytes authenticated. All files are treated as one continuous range cut into 1 MiB chunks, so small files share chunks. If a stream fails, its unacknowledged chunks are sent again on a new stream.

## Saving and resuming
Data goes to `.incoming/<transfer id>/` and is moved to its real name only when every chunk has arrived. The chunk bitmap is saved every second. Sending the same unchanged files again continues from there. Unfinished data is removed after a week.
