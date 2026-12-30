# SFZ include validation

Android SFZ package validation applies a per-definition/include limit of 32 MiB (33,554,432 bytes).

- Missing referenced include files report `Missing SFZ include: <filename>`.
- Files larger than the limit report `Oversized SFZ include: <filename> (<exact bytes> bytes; <MiB> MiB; limit 32 MiB)`.
- Empty include files have a distinct diagnostic.
- Include paths are canonicalized, must remain inside the installed SFZ package, and reject absolute paths, drive prefixes, control characters, and traversal outside the package.
- Nested include directives are checked recursively with depth, count, cancellation, and aggregate expanded-text limits.
- WAV/FLAC sample payloads are separate assets and are not governed by this SFZ text-file limit.

The Android instrumentation regression suite covers missing includes, oversized files with exact byte counts, valid nested relative includes, and package traversal rejection.
