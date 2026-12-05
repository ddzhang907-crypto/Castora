# PlayFair media-key transform

Approved on 2026-12-05 for Castora receiver interoperability. Sources come from
UxPlay revision `df67c212a433cf6dda3676dd40c097900d24e645`, matching XCast's pinned
reference. `SOURCE.json` records upstream URLs and original download SHA-256
checksums. Imported trailing whitespace is normalized for version control.

The seven C implementation/header files and algorithm tables are under the
included GPL-3.0 license. The response constants in `responses.h` retain
Juho Vähä-Herttua's LGPL-2.1-or-later notice from `fairplay_playfair.c`.
`LGPL-2.1.txt` is the license text from https://www.gnu.org/licenses/old-licenses/lgpl-2.1.txt.
This integration carries GPL obligations when distributed.

Castora implements the connection state, input validation, transport, media
key derivation and rendering. This directory contains public upstream code
and constants. Receiver identity and ephemeral session keys are generated
at runtime.

Local changes on 2026-12-05 replace two signed arithmetic operations in
`modified_md5.c` and `hand_garble.c` with defined unsigned operations.
Independent baseline vectors retain identical output. The sources are covered
by the Host ASan/UBSan checks.
