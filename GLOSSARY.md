# Glossary

Terms as used across clonetheapp docs and code. Implementation-free on purpose.

- **Clone**: a rebuilt, re-signed copy of a source app under a new package identity. Not a copy of app data.
- **Source**: the user-chosen origin of a clone: a file (APK/XAPK/APKM/.apks) or an installed app.
- **ApkSet**: one install-ready unit: exactly one base member plus zero or more split members, plus container metadata. Every input normalizes to an ApkSet before any processing.
- **Member**: one APK inside an ApkSet (base or split). A member is always processed and signed as an ordinary APK; splits are never merged into the base.
- **Base**: the member whose manifest has no split declaration. An ApkSet without a base is invalid.
- **Split**: a member declared with a split name (`config.*` or feature split). Identified from its manifest, not its file name.
- **Container**: the physical wrapper of a source (plain APK zip, XAPK, APKM, flat .apks, bundletool .apks, directory, installed-app snapshot).
- **Clone identity**: the (clone package name, clone label) pair the user confirms in the clone form.
- **Patch**: the allowlisted rewrite of one member manifest under a clone identity. Anything not on the allowlist is preserved byte-for-byte.
- **Rebuild**: writing a fresh zip for one member with aligned, re-compressed entries and no old signatures. Always followed by sign, then verify.
- **.apks**: clonetheapp's keep/export archive: a flat zip of one signed install-ready set plus provenance metadata. Distinct from bundletool's targeting-aware .apks archives, which are only an INPUT format.
- **Preflight**: device-side checks run before an install session is created (OS install floors, storage, update signer/version checks). Preflight failures never create a session or an artifact.
- **Typed rejection**: a stable error code plus a user-facing message; the only failure vocabulary of the pipeline.
