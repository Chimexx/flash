# Flash protocol, version 1

The Mac is always the Bluetooth LE peripheral and the TCP listener. The phone is always the central and always dials.

**Adverts.** The Mac advertises the 16 bit id `F1A5` when it is there and `F1A6` when it has something to send.
Short ids fit beside other apps' adverts. The GATT service is `F1A50011-5C0E-4B7A-9E55-0F1A5B000002`.

**Bluetooth messages.** Split into chunks: one byte (1 = last chunk, 0 = more follow), then data. A joined message is
`P` + JSON (plain, only for pairing and hello), or `E` + 8 byte counter + AES-256-GCM ciphertext and tag.
GCM nonce = 4 zero bytes + the counter. Counters start at 0 and must go up by one.

**Pairing.** Phone sends `commit = SHA256(pkP || nP)`. Mac sends `pkM, nM`. Phone reveals `pkP, nP`.
Code = first 4 bytes of `SHA256("flash code" || pkP || pkM || nP || nM)`, top bit cleared, mod 1,000,000.
Secret = HKDF-SHA256(ECDH P-256, salt `nP || nM`, info `flash pair v1`). Each side sends
`HMAC(secret, "phone ok" | "mac ok")` after its user confirms. Keys are 65 byte uncompressed points, nonces 16 bytes.

**Session.** Phone: `hello {id, n}`. Mac: `hello {n, mac = HMAC(secret, "mac" || nP || nM)}`.
Phone: `auth {mac = HMAC(secret, "phone" || nP || nM)}`. Keys = HKDF(secret, salt `nP || nM`, info) with info
`ble p2m`, `ble m2p`, `tcp p2m`, `tcp m2p`. Id = first 8 bytes of `SHA256("flash id" || secret)`, hex.

**TCP.** Records: 4 byte big endian length, then AES-256-GCM of (type byte + data). Types: `J` JSON, `D` file data.
Sender `begin {x, n, bytes, fp}`; receiver `from {i, off}`; for each file `f {i, p, s, m, k, a}` (index, path, size, modified ms, type, total bytes sent before it) and its data; `end`; receiver `ok`.
The phone's files go first, then the Mac's.

**More in one session.** The Mac's `state` carries `hold: 1` when it can stay connected. After a round the phone sends
`idle` and waits (20 s). A new file on the phone starts with another `hi`; the Mac
sends `more` and the phone answers with `hi`. `go` carries `k`, the number of the round. From the second round on, the TCP
key names end in a space and `k` (`tcp p2m 1`), so no key is ever used with the same counter twice.
If a receiver is offered a transfer id it has already finished, it answers `from {i: n}` and nothing is sent again.
`hi` and `state` carry `build`, the version of each app.

**Small files over Bluetooth.** `state` carries `psm`, the number of an L2CAP channel on the Mac, or 0. When no Wi-Fi is
shared and everything together fits in about ten seconds of Bluetooth (1 MB until the speed is known), the phone sends `go`
and opens that channel instead of a TCP connection. The same encrypted records run over it, with the same keys, in 8 KB pieces.
If the channel cannot be opened, the phone goes on with its own network as usual.

**Previews.** `hi` and `state` carry `ask` when that side asks before receiving. The Mac then puts a small JPEG in
`down.pic` (base64). The phone sends `{op: pic, jpg}` while the question is on the Mac's screen.

**Long sends.** `state` carries `wifi` (the Mac has a network it would lose) and `net` (a short hash of its name, so the phone
can remember how fast that network is). `join` carries `secs`, the expected time. From 60 s on, the side that is sending
shows a warning, and goes on by itself after 15 s.
