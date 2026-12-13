# Large-content responsiveness audit

This audit follows the conversation diff drawer fix. The initial inventory covered
127 scroll sites and 92 potentially expensive parsing, line-splitting, or file-read
sites. Static forms and already bounded previews were reviewed rather than
mechanically converted into nested lazy lists.

## Changes

- Conversation diff and artifact inspection opens immediately, publishes each
  historical page, cancels on dismissal, and reuses successful pages on retry.
  History caches retain extracted results instead of complete conversation pages.
- Multi-file previews in chat, approval requests, and the workspace Git panel
  use bounded lazy views or the searchable file directory. Their statistics and
  turn grouping run on workers.
- Long code uses primitive source offsets and visible rows. Individual rows are
  bounded to 2048 UTF-16 units without splitting surrogate pairs; long minified
  diff lines use the same renderer. Expanding does not truncate the underlying
  source, and the existing copy action still copies the full source.
- Markdown parsing, syntax highlighting, CSV parsing/sorting, and conversation
  filtering/grouping run off the UI thread. Streaming views retain their last
  complete frame until the next result is ready. Parsers are thread-local.
  Markdown block/list/table rendering uses finite lazy viewports for large data.
- Markdown and artifact caches use exact source keys and character budgets,
  preventing stale results on hash collisions and excessive retained text.
- Archived sessions, slash commands, directory/configuration lists, SSH known
  hosts/snippets, environment variables, task/transcript lists, and plugin SDUI
  list items use lazy viewports. SDUI's existing 240-node / 10-level validation
  remains in place; list entries were not included in that node budget.
- Editor comparison, conflict diff, outline, search, and replace-all computation
  run on workers. Outline scanning actually stops after 150 symbols. Regex
  search checks cancellation and a time budget during character access;
  expensive expressions are reported. Replace-all aborts atomically on timeout
  and cannot overwrite edits made while it was computing.
- JSON tree filtering uses iterative traversal, cancellation, bounded output,
  depth protection, and unambiguous paths. Search walks beyond unrelated branches
  and the old 400-element array preview limit to find later matches.
- Terminal image decoding runs in the frame worker, not Canvas drawing. Decode
  size and cache memory are bounded; invisible/disposed animations are stopped.
  Agent image previews decode on a worker with sampling; EXIF reads use IO.

## Automated validation

`LargeContentTest`, `ArtifactInspectionTest`, and `DiffInspectionTest` cover:

- 1500 changed files and 600,000 changed lines;
- a 100,000-line diff and a 2,088,895-character text with a million-character line;
- Unicode boundaries, CRLF/CR/empty lines, and cancellation;
- a 50,000-entry JSON array, a late nested search match, 10,000 nested containers,
  colliding-looking JSON paths, and a real traversal/output budget;
- pathological regex cancellation/timeouts and replacement capture groups;
- progressive history publication, ordering, overlapping pages, version numbering,
  retry after failure/cancellation, cursor cycles, and equal-hash source strings.

The original responsiveness audit passed 139 Android unit tests. Its stress
run reported 5 ms for grouping 1500 files, 151 ms for uncached statistics over
600,000 lines, 1 ms for cached statistics, 34 ms for indexing a 100,000-line
patch, and 61 ms for indexing the mixed large-text sample. These are worker
computation timings, not UI frame measurements.

## APK build times

Local ARM64 measurements on 2026-12-12 used one ABI, a 4 GiB Gradle heap,
three workers and downloaded dependencies. The timer covers the build script
through signing, package verification and SHA-256 calculation. Both variants
passed the same 929 unit tests. Unchanged tasks may reuse verified outputs.

| Build | Change | Elapsed |
| --- | --- | ---: |
| Fast Debug | Fresh checkout, fresh JVM, all 56 tasks forced to run | 428.4 s |
| Fast Debug | One Kotlin UI string per run, build script | 49.0 s and 46.8 s |
| Fast Debug | One Kotlin UI string, local build API | 102.3 s |
| Fast Debug | Build configuration, settings, UI and scripts | 92.4 s |
| Fast Debug | No changes | 1.7 s |
| Standard Debug | R8 reran with compiled Kotlin available | 164.2 s |
| Release | Runtime script only | 31.3 s |
| Release | No changes | 3.2 s |
| Release | Full Kotlin compilation and R8 | 424.8 s |

All runs above kept the offline tools compressed. Standard Debug and Release
produced 520 MiB APKs. Fast Debug produced a 553 MiB APK. The 60-second
target was reached in some incremental runs and missed in others.

To repeat the test, warm up [Fast Debug](building.md#快速构建),
edit a visible string in a Kotlin source file and rebuild with the same flags.
Check that Kotlin compilation, unit tests, packaging and verification ran.
Record unchanged builds separately. Use the [Release command](building.md#正式签名与构建)
to share one compilation between testing and packaging. For the full Release
build, Kotlin took 181.5 s and R8 took 206.2 s. The independent fresh Debug
run spent 281.1 s compiling Kotlin. Machine load varied between runs.

## Device checks

After installing the release, verify startup health and use the UI to:

1. Open the conversation diff drawer, scroll/search the file directory, open a
   patch, return to the directory, dismiss, and reopen while history is loading.
2. Open artifacts before history finishes, inspect available items, and dismiss.
3. Open a large code/JSON file, expand/scroll/search it, then close immediately
   while analysis is running. Check that the latest file/query owns the results.
4. Open archived conversations, configuration lists, workspace Git, and SSH
   lists with enough entries to require scrolling.
5. Display a large inline terminal image/animation while typing and scrolling;
   switch panes and leave the terminal to check animation cleanup.

Repeat on a slower device and with large real histories. Unit benchmarks do not
measure Android frame timing, GPU decoding, or every third-party plugin. Existing
file-editor paging, preview limits, and native media format support still apply.

Device interaction status: reading the current app tree succeeded, but the
subsequent diff-drawer click and tree requests returned a cancelled control
request. The interactive checklist above has not been certified in this run.
No screenshot or shell input workaround was used.

## Optional Agents, project mounts and image previews

These checks used the [isolated acceptance APK](device-testing.md#optional-agents-external-workspaces-and-tool-images)
on an ARM64 Android 16 phone with PRoot. They cover the paths below. The earlier
diff drawer and terminal checklist remains separate.

| Priority | Risk | Verification |
| --- | --- | --- |
| P0 | A missing Agent or a disconnected channel takes down the workspace | A fresh install reported zero Agents. File, command, search and Git checks passed. Simulating a Claude disconnect left Codex and workspace commands available. Claude reconnected independently. |
| P0 | Project access extends outside the selected directory or survives removal | A test directory and its sibling were isolated. DocumentsUI granted access to the test folder. An edit changed the original. Detaching removed the grant and guest access, and preserved the file. |
| P1 | An install starts without consent or adds another Agent | Opening and cancelling all four confirmations left the installation empty. Separate downloads installed Codex 0.177.3, Antigravity 1.5.29, Pi 0.74.2 and Claude Code 2.1.346 in sequence. After each step the installer test checked the complete installed set. After restarting it matched all four command versions to the app records. |
| P1 | A stale path shows the wrong image or exposes an internal file path | The test opened a full preview, zoomed, deleted the original, checked the missing-file message and retried after restoring it. Replacing the PNG at the same path and restoring its timestamp invalidated the thumbnail. |
| P2 | Expanding a tool record repeatedly decodes the same image or lays out the entire list | The 250-record trace composed 21 rows at the sampling point. Repeated reads of the same small PNG reused the decoded bitmap. The three timing samples below still include slow frames. |

The instrumented Debug target used ART speed compilation, a secondary display
and a generated 1080 × 2376 PNG. The test paced the Compose clock during six
collapse and expand cycles per run. FrameMetrics reports the window's total
frame duration. The first thumbnail and reopen measurements include time in
the instrumentation harness.

| Run | First thumbnail | Median reopen | Frames | Median frame | P95 frame | Over 50 ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 168 ms | 117 ms | 368 | 6.54 ms | 14.92 ms | 0 |
| 2 | 165 ms | 134 ms | 372 | 7.22 ms | 21.34 ms | 4 |
| 3 | 165 ms | 148 ms | 372 | 7.23 ms | 23.68 ms | 0 |

Two decodes may run concurrently. Local thumbnails for files up to 2 MiB
share a 24 MiB bitmap cache with immutable message images. Each lookup opens
the file and hashes its contents on a worker. Larger files use sampled decoding
from a file descriptor. Full previews reopen the local source and sample images
above 4096 pixels per side or 8 megapixels. The local file limit is 48 MiB.

Two samples exceeded the 16.67 ms frame budget at P95. Check scrolling on a
physical display with a production build before drawing frame rate conclusions.
Root mode, removable media, cloud providers and authenticated model turns
remain outside this device run.
