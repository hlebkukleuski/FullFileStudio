# Dual Licensing Policy — FullFileStudio

**Copyright (C) 2026 Hleb Kukleuski (<hlebkukleuskiprojectssupport@gmail.com>)**

## 1. Public Open-Source License (`GPL-3.0-or-later`)

The complete **FullFileStudio** application and all modules in this repository are publicly licensed under the **GNU General Public License, Version 3.0 or later (`GPL-3.0-or-later`)**. See [LICENSE](LICENSE) for the full text.

Under `GPL-3.0-or-later`, anyone may use, study, modify, and redistribute FullFileStudio or any of its modules freely, provided that any distributed derivative work or combined application is also licensed under `GPL-3.0-or-later` with complete Corresponding Source code.

---

## 2. Alternative (Non-Copyleft) Licensing for First-Party Code in Non-GPL Modules

In addition to `GPL-3.0-or-later`, the copyright holder (**Hleb Kukleuski**) offers separate, written **alternative (non-copyleft) licenses** covering **solely the original first-party copyrightable code authored by Hleb Kukleuski** in the non-GPL modules listed in Section 3, allowing licensees to integrate those modules (excluding `:features:gpl-engines`) into closed-source or non-GPL applications without copyleft disclosure of the licensee's own application code.

**Important Distinction Between First-Party Code and Permissive Upstream Ports:**
Several format parsers inside the non-GPL modules are ports or adaptations of permissively licensed upstream open-source projects (`Apache-2.0`, `MIT`, `BSD-2-Clause`, `BSD-3-Clause`, `0BSD`, `TOST-1.0`, Public Domain — such as `OpenUSD`, `Google Draco`, `meshoptimizer`, `libarchive`, `Apache POI`, `DuckDB`, and `Realm Core`) or file-level weak-copyleft `MPL-2.0` (`resvg` in `core/engine-document/.../svg/*.kt`). Those ported components are **not** claimed as clean-room works; under any alternative license, they remain governed directly by their respective upstream permissive or `MPL-2.0` licenses and mandatory copyright/NOTICE attributions documented in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). None of the non-GPL modules contain third-party `GPL` or `LGPL` code.

Alternative licenses are granted **exclusively in writing** by the copyright holder, on a case-by-case basis and at the copyright holder's sole discretion:

- **Charitable & Humanitarian Organizations:** Custom or royalty-free non-copyleft licenses for verified registered charities and non-profit humanitarian initiatives.
- **Healthcare & Medical Organizations:** Custom non-copyleft licenses for hospitals, clinics, medical research institutions, and healthcare software providers.
- **Commercial Agreements:** Standard commercial licenses for companies and independent developers integrating non-GPL modules into proprietary products.

No implied alternative license is granted by this document. Until a separate written license agreement is signed by the copyright holder, your use of this repository is governed strictly by `GPL-3.0-or-later`.

To request an alternative license, contact **Hleb Kukleuski** at [hlebkukleuskiprojectssupport@gmail.com](mailto:hlebkukleuskiprojectssupport@gmail.com).

---

## 3. Module Licensing Matrix

FullFileStudio physically separates third-party GPL/LGPL-derived engines (`:features:gpl-engines`) from modules containing only first-party and permissively-licensed code at the Gradle module boundary:

| Module | Public License | Eligible for Alternative License? | Provenance & Upstream Obligations |
| :--- | :--- | :--- | :--- |
| `:core:engine-api` | `GPL-3.0-or-later` | **Yes** | First-party AIDL contracts, `DocumentSession`, `FileSignatureDetector`, `LegalLicensePolicy`, `AdaptiveRingBitmapPool`, `ScratchFiles`, and optional SPI bridges. |
| `:core:security` | `GPL-3.0-or-later` | **Yes** | First-party C++20 `seccomp-bpf` / `posix_fadvise` / NEON helper, `ZeroCacheReadableSource`, `MaliciousHeaderSanitizer`, `XmlSecurity`, and permissive (`BSD`) Snappy/LZ4/Zstd codecs. |
| `:core:engine-media` | `GPL-3.0-or-later` | **Yes** | First-party audio/video playback controller, PCM resampler, ADPCM WAV decoder, AVI demuxer, and MKV/MP4 subtitle demuxers. |
| `:core:engine-database` | `GPL-3.0-or-later` | **Yes** *(with `MIT`/`Apache-2.0` notices)* | First-party DBF/JSONL/BSON/Hex inspectors plus ports/adaptations of SQLite 3 (Public Domain), DuckDB (`MIT`), Realm Core (`Apache-2.0`), and Apache Parquet (`Apache-2.0`). |
| `:core:engine-document` *(excluding `svg/*.kt`)* | `GPL-3.0-or-later` | **Yes** *(with `Apache-2.0`/`MIT` notices)* | First-party PDF, `[MS-ONESTORE]` OneNote, RTF, e-book (`EPUB`/`FB2`/`MHTML`), OpenGL ES 3.0 mesh renderer, TIFF, and OpenType specimen engines, plus adaptations of Apache POI (`Apache-2.0`), AOSP Minikin (`Apache-2.0`), and Google `woff2` (`MIT`). |
| `:features:office` | `GPL-3.0-or-later` | **Yes** | First-party OOXML/ODF spreadsheet (`XLSX`/`XLSB`/`ODS`), presentation (`PPTX`/`ODP`), and streaming `CSV`/`TSV` engines. |
| `:features:archives` | `GPL-3.0-or-later` | **Yes** *(with `BSD-2-Clause` notice)* | Archive & disk image parsers (`ZIP`, `JAR`, `7Z`, `TAR`, `GZ`, `BZ2`, `XZ`, `ISO`), plus RAR4/RAR5 derived from `libarchive` (`BSD-2-Clause`) and Public Domain `PPMd7`. |
| `:features:cadvector` | `GPL-3.0-or-later` | **Yes** *(with `Apache-2.0`/`MIT`/`TOST-1.0` notices)* | First-party `STEP`, `IGES`, `DXF`, `STL`, `OBJ`, `3MF`, `COLLADA`, `PLY`, `OFF`, and `3DS` parsers, plus ports of Pixar `OpenUSD` (`TOST-1.0`), `Google Draco` (`Apache-2.0`), and `meshoptimizer` (`MIT`). |
| `:core:engine-document` (`.../document/svg/*.kt`) | `GPL-3.0-or-later` / `MPL-2.0` | **File-level `MPL-2.0` only** | Ported from `resvg` (`MPL-2.0`). Under `MPL-2.0`, these files may be combined with proprietary code in a larger work provided `svg/*.kt` (and any modifications to them) remain open-source under `MPL-2.0`. |
| `:features:gpl-engines` | **`GPL-3.0-or-later` ONLY** | **No** | **Strictly excluded from alternative licensing.** Contains third-party `GPL`/`LGPL` ports (see Section 4). |
| `:app` | `GPL-3.0-or-later` | **Case-by-case** *(only without `:features:gpl-engines`)* | Application UI & `IsolatedRenderService`. Any build linking `:features:gpl-engines` is strictly `GPL-3.0-or-later`. |

---

## 4. Strict Copyleft Exclusions (`:features:gpl-engines`)

The `:features:gpl-engines` module contains engines ported from or derived from upstream third-party GPL/LGPL projects:

- **Blender** (`blend/Blend*.kt`) — upstream `GPL-2.0-or-later`
- **Blender FBX I/O** (`fbx/FbxLoader.kt`) — upstream `GPL-2.0-or-later` (with `Assimp` BSD-3-Clause / `ufbx` MIT)
- **DjVuLibre** (`djvu/DjvuDecoder.kt`) — upstream `GPL-2.0-or-later`
- **GNU LibreDWG / FreeCAD InventorLoader** (`dwg/DwgContainer.kt`, `dwg/DwgReader.kt`, `dwg/AcisGeometryParser.kt`) — upstream `GPL-3.0-or-later` / `LGPL-2.1-or-later`
- **Calibre** (`mobi/MobiParser.kt`) — upstream `GPL-3.0-or-later`
- **MDB Tools** (`access/AccessDatabaseReader.kt`) — upstream `GPL-2.0-or-later` / `LGPL-2.0-or-later`

Because third-party copyright holders own those upstream works, **`:features:gpl-engines` is NOT available under any non-GPL license**. Licensees operating under an alternative license **must exclude `:features:gpl-engines`** from their build (all other modules discover `:features:gpl-engines` exclusively at runtime via optional SPI bridges and compile and run cleanly without it).

---

## 5. Third-Party Permissive Notices & Bundled Assets

An alternative license from the copyright holder covers only the first-party copyrightable code owned by Hleb Kukleuski. All third-party runtime libraries, ported permissive components (`Apache-2.0`, `MIT`, `BSD-2-Clause`, `BSD-3-Clause`, `0BSD`, `TOST-1.0`), `MPL-2.0` files, pre-trained PaddleOCR models (`Apache-2.0`), ONNX Runtime (`MIT` + statically linked `MPL-2.0` Eigen), and bundled free fonts (`SIL OFL 1.1`, `GFL-1.0` / `LPPL-1.3c`, `DejaVu`) remain subject to their respective upstream licenses and attribution/NOTICE obligations. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

---

## 6. External Contributions

To preserve the copyright holder's ability to maintain dual licensing across first-party code, all external contributions to FullFileStudio require agreement to the Individual Contributor License Agreement in [CLA.md](CLA.md).
