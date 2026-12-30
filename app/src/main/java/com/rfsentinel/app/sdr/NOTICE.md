# P25 and NXDN voice: sources and licenses

- `P25Voice.kt` takes a P25 Phase 1 voice frame (LDU1 / LDU2) apart into its nine IMBE codewords and corrects them (Golay 23,12, Hamming 15,11, the PN descrambling, the hex-word algorithm ID), with the frame layout and interleave tables of DSD.
- `ImbeDecoder.kt` is the IMBE 4400 vocoder: a Kotlin port of mbelib's IMBE parameter decoding, spectral enhancement and speech synthesis, with its tables (`B2`, `BA`, `HOBA`, `BO_M` / `BO_B`, generated from `imbe7200x4400_const.h`; the synthesis window and block lengths computed).

| Part | Origin | License |
|---|---|---|
| LDU layout, IMBE interleave tables, Golay / PN decoding | [DSD](https://github.com/szechyjs/dsd) (Copyright (C) 2010 DSD Author) and [mbelib](https://github.com/szechyjs/mbelib) | ISC |
| IMBE 7200x4400 parameter decoding, spectral amplitude enhancement, speech synthesis and tables | [mbelib](https://github.com/szechyjs/mbelib) (Copyright (C) 2010 mbelib Author) | ISC |
| AMBE 3600x2450 (AMBE+2 half rate) error correction, parameter decoding and tables (`AmbeDecoder.kt`, `AmbeTables.kt` generated from `ambe3600x2450_const.h`; synthesis shared with IMBE in `MbeSynth.kt`) | [mbelib](https://github.com/szechyjs/mbelib) (Copyright (C) 2010 mbelib Author) | ISC |
| AMBE+2 frame handling after DVSI's decoder (`AmbeDecoder.kt`): the pitch law and harmonic count, the u3 field layout, C0/C1 error counts and the repeat rule, the V/UV half-band rule and row 17, silence frames, tone frames (Table 9 frequencies and levels), lost frames, mutes, fades and 16-bit rounding; `MbeSynth.kt`'s replay and rounding helpers | [mbelib-neo](https://github.com/arancormonk/mbelib-neo) (Copyright (C) 2025-2026 arancormonk), `docs/dvsi-parity.md` and `ambe3600x2450.c`, `mbe_tone.h`; written anew in Kotlin | GPL-2.0-or-later |
| P25 talker names of L3Harris radios and call termination (`P25Follow.kt`): block numbers, how the blocks join, whose name it is, which addresses release a channel | [dsd-neo](https://github.com/arancormonk/dsd-neo) `dsd_alias.c`, `p25_lcw.c` (ISC) and `p25_l3h_alias_talker.c` (GPL-3.0-or-later) at commits b6f23e44 and e3666974, Copyright (C) 2025-2026 arancormonk; written anew in Kotlin | ISC, GPL-3.0-or-later |
| NXDN48 frames (`Nxdn.kt`): frame sync, LICH, PN9 scrambler, SACCH / FACCH1 interleave, puncturing, K=5 code and CRCs, VCALL cipher field, AMBE dibit map | [DSD-FME](https://github.com/lwvmobile/dsd-fme) (DSD: Copyright (C) 2010 DSD Author; LWVMOBILE), its NXDN code reworked from [OP25](https://github.com/osmocom/op25) `rx_sync.cc` (C) 2019 Max H. Parke KA1RBI; written anew in Kotlin (hard-decision Viterbi) | ISC; OP25 parts GPL-3.0-or-later |
| DMR voice (`Dmr.kt`): burst layout, voice syncs, AMBE dibit map, EMB / embedded link control assembly (BPTC(128,72), CRC-5), the polarity rule | [dsd-neo](https://github.com/arancormonk/dsd-neo) (Copyright (C) 2025-2026 arancormonk; from DSD-FME, LWVMOBILE, and DSD, Copyright (C) 2010 DSD Author); written anew in Kotlin | ISC |
| DMR headers and terminators (`Dmr.kt`): slot type Golay(20,8), BPTC(196,96), Reed-Solomon (12,9), PI header CRC | Written from the ETSI TS 102 361-1 / -2 formats; code tables checked against [MMDVMHost](https://github.com/g4klx/MMDVMHost) (Jonathan Naylor G4KLX, GPL-2.0-or-later) and dsd-neo, no code taken | |
| Hamming(16,11,4) and QR(16,7,6) parity-check matrices (`Dmr.kt`; the Hamming matrix's last row corrected to ETSI TS 102 361-1) | dsd-neo `fec.c`, Copyright (C) 2016 Edouard Griffiths, F4EXB | GPL-3.0-or-later |

The ISC license of DSD and mbelib:

> Permission to use, copy, modify, and/or distribute this software for any
> purpose with or without fee is hereby granted, provided that the above
> copyright notice and this permission notice appear in all copies.
>
> THE SOFTWARE IS PROVIDED "AS IS" AND ISC DISCLAIMS ALL WARRANTIES WITH
> REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF MERCHANTABILITY
> AND FITNESS. IN NO EVENT SHALL ISC BE LIABLE FOR ANY SPECIAL, DIRECT,
> INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES WHATSOEVER RESULTING FROM
> LOSS OF USE, DATA OR PROFITS, WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE
> OR OTHER TORTIOUS ACTION, ARISING OUT OF OR IN CONNECTION WITH THE USE OR
> PERFORMANCE OF THIS SOFTWARE.

IMBE is a voice coding method of Digital Voice Systems, Inc. (DVSI); the P25 standard (TIA-102.BABA) describes it. AMBE+2 is also DVSI's; mbelib notes that it may be covered by DVSI patents in some countries.

# Pager messages: sources and licenses

- `Flex.kt` is a Kotlin port of multimon-ng's FLEX decoder: symbol recovery, frame state machine, phase, address and message parsing.
- `Pocsag.kt` follows multimon-ng's POCSAG decoder and its BCH(31,21) error correction, rewritten for one table shared with FLEX.

| Part | Origin | License |
|---|---|---|
| FLEX decoder (`demod_flex.c`) | [multimon-ng](https://github.com/EliasOenal/multimon-ng), adapted from GNU Radio: Copyright 2004, 2006, 2010 Free Software Foundation, Inc.; (C) 2015 Craig Shelley; (C) 2024 Jason Lingohr | GPL-3.0-or-later |
| POCSAG decoder (`pocsag.c`) | [multimon-ng](https://github.com/EliasOenal/multimon-ng): (C) 1996 Thomas Sailer; (C) 2012-2014 Elias Oenal and others | GPL-2.0-or-later |
| BCH(31,21) correction (`bch.c`) | [multimon-ng](https://github.com/EliasOenal/multimon-ng) | Public domain (Unlicense) |

# SDR driver and receiver: other sources

| Part | Origin | License |
|---|---|---|
| Automatic frequency correction (`FreqCorrection.kt`): correct the tuner by the error a decoder measures on a channel of known frequency | Idea from [SDRTrunk](https://github.com/DSheirer/sdrtrunk) `TunerFrequencyErrorManager` (C) 2014-2026 Dennis Sheirer; written anew | GPL-3.0-or-later |
| SmartNet control channel (`SmartNet.kt`): framing, interleave, error correction, CRC, message meanings and band plans | Port of [OP25](https://github.com/boatbod/op25) `rx_smartnet.cc` and `tk_smartnet.py`, Copyright 2020 Graham J. Norbury; sync word from the OP25 code in [trunk-recorder](https://github.com/robotastic/trunk-recorder) | GPL-3.0-or-later |
| Weather radio SAME alerts (`Same.kt`) | Written from 47 CFR 11.31 and NWS Instruction 10-1712 | GPL-3.0-or-later |
| APRS positions (`Aprs.kt`) | Written from the AX.25 2.2 and APRS 1.0.1 specifications | GPL-3.0-or-later |
| ACARS aircraft messages (`Acars.kt`) | Written from ARINC 618; its framing constants compared with [acarsdec](https://github.com/TLeconte/acarsdec), no code taken | GPL-3.0-or-later |
| UAT 978 MHz aircraft (`Uat.kt`): demodulator and message fields | Port of [dump978](https://github.com/mutability/dump978), Copyright 2015 Oliver Jowett | GPL-2.0-or-later |
| Bias-tee on GPIO 0 (`RtlSdr.setBiasTee`) | [rtl-sdr-blog](https://github.com/rtlsdrblog/rtl-sdr-blog) librtlsdr `rtlsdr_set_bias_tee` | GPL-2.0-or-later |
| ADS-B demodulator at 2.4 MS/s (`ModeS.Demod`): preamble match at five sample phases, phase-aware bit slicing, best-scoring phase kept | Port of [dump1090-fa](https://github.com/flightaware/dump1090) `demod_2400.c`, Copyright (c) 2014, 2015 Oliver Jowett | GPL-2.0-or-later |
| ADS-B automatic gain (`AdsbGain.kt`): dynamic-range mode, gain steered by the noise floor's 40th percentile | Port of [dump1090-fa](https://github.com/flightaware/dump1090) `adaptive.c`, Copyright (c) 2021 FlightAware, LLC | GPL-2.0-or-later |
| Listening from the waterfall (`AudioDemod.kt`): channel mix and filter, FM as the phase step between samples, AM as the envelope | Follows [RFAnalyzer](https://github.com/demantz/RFAnalyzer) `Demodulator.kt`, Copyright (C) 2025 Dennis Mantz; written anew | GPL-2.0-or-later |
