# Smart S Launcher 3.30.245 verification

Baseline is the exact public v3.30.244 source archive (Git commit 3d35ed91be3f89ea2130c5274ab93415550ab3b8) and signed APK SHA-256 2af67732a00c4503380e95f4c2d5e456d3ddac860a848b95ae942593b4d61572.

## Root cause and host comparison

Previously the saved-history and merged/deep match paths repeatedly split an unchanged query and padded the same label with new strings per candidate. The 3.30.245 prepared matcher keeps normalized query tokens for the duration of one query and checks word boundaries without building padded strings. Existing name-first, phrase, prefix, candidate/tag/package and partial-token tiers are unchanged, including exact-name suppression behavior in the preview merger.

Standalone test (scripts/tests/SearchMatchPreparedBenchmark.java) compares the original 3.30.244 ranking implementation against the new prepared matcher with 800,000 deterministic comparisons. The same host and same warmed corpus produced median per-key lexical-pass times of 0.273 to 0.094 ms for 1,000 saved rows and 12.965 to 5.208 ms for 50,000 saved rows. These are computation-only estimates on a host JVM, not Android panel timings. The five-second deep-search delay, both result limits, history privacy/exclusions and launch target ranking contracts are unchanged.

## Floating sidebar lifecycle

Visible rows initially use the existing Android default app icon while PackageManager activity icon resolution runs in one cancellable batch on the existing worker pool. Cache entries are capped to 96 and the attached row is rechecked using its current AppPojo identity before applying completed icons. Closing the panel invalidates the generation, removes the pending callback, cancels the FutureTask and clears the cache. A missing disabled/unavailable activity icon shows the generic fallback without retrying repeatedly. No new permission, persistent worker or polling is introduced.

## Release gates

The dedicated stage-245 Actions workflow checks the existing minified release build, lint, unit tests, host oracle, Android 15/16 real history-first search and update settings, and actual rooted emulator sidebar launch/frozen-app reactivation with visible-icon and cleanup assertions. The original certificate hash and package/version are enforced during signing, and actual signed upgrades from the current public v3.30.244 APK are tested. Publication is managed separately after the verified files are delivered. No physical OEM hardware or radio behavior is implied by emulator verification.
