# SPEC-015 Pixel Fold verification, 27 December 2026

Offline debug assembly succeeded after isolating incomplete temporary Gradle transforms. APK SHA-256 03D0F4B00BE9078C5E71E8412EB6AB2EF28DF887BDD32F5AD0DFA78959BFA6B1. Signing certificate matched the installed package. In-place installation of 0.1.0 (1) retained the original install date. No uninstall or app-data reset.

The physical Android 17 Pixel Fold stayed folded. Android device_state temporarily requested OPENED and reset to CLOSED. Observed editor position and file pane visibility confirmed the layout changes. This checks real display transitions driven by an override. Hinge movement, sensor events and manual folding were not tested.

A disposable SAF workspace contained Main.kt with abc then defghi on line two. Inserting X at offset 7 produced defXghi. Android accessibility reported these selection endpoints before and after each transition.

| Transition | Before | After |
| --- | --- | --- |
| Closed to open | 8,8 | 8,8 |
| Open to closed | 4,11 | 4,11 |
| Closed to open | 4,11 | 4,11 |
| Open to closed | 7,7 | 7,7 |

The editor retained the unsaved X throughout. The underlying file still had defghi. Focus and keyboard continuity were outside the acceptance criteria. Removed the test workspace, file and folder. Verified the posture override was inactive and restored the original plugged-in wake setting of 0. No personal file was used.
