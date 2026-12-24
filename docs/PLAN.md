# Flash: design and build plan

Status: approved and built. Step 0 passed on the real devices; the 50 minute wake test was skipped.

**Changes since approval**

- Accent colour is electric blue, `#1F5EFF`. Design: https://claude.ai/artifact/264utEB43xa5AGYGpDMmph
- One connection can carry files both ways: the phone's first, then the Mac's.
- No separate SHA-256 per file. Every record is already authenticated and in order, and a fingerprint of the file list guards resume.
- LocalOnlyHotspot fallback left out, because the private network worked in step 0.
- The phone listens through Android itself, with no lasting notification. "Wake up faster" makes that more eager.
- Flash is in Share menus on the Mac through a small add-on, and in the text selection menu on Android.
- "Nearby" on the Mac means the phone was seen in the last 3 minutes, since the phone does not advertise itself.

## 1. Goal

Send files between a Galaxy S21+ (Android 15) and a MacBook Air M2 in one or two actions, with no shared Wi-Fi, router, internet, cable or account.

**Success looks like**

- Setup takes about two minutes, once.
- Daily use is: share, tap the Mac, done. Or: drop on the menu bar icon, done.
- The user never types a password, picks a network or opens the other device's app first.
- The Mac always gets its normal Wi-Fi back, even after a failure.

**Not in version 1**

- Sending to other people's devices. This is for the owner's own paired devices.
- Appearing inside Samsung's own Quick Share, or working with AirDrop.
- Clipboard sync (ClipSync does this), cloud relay, iPhone, Windows.

**What would make it a failure**

- Having to "wake up" the phone app before every transfer.
- The Mac left without internet after a transfer.
- Half-written files that look complete.

## 2. How a transfer works

| Step | What happens | Carried by |
|---|---|---|
| 1. Find | The Mac quietly advertises itself. The phone connects to it. | Bluetooth LE |
| 2. Agree | They prove they are paired, list the files, and choose the fastest route. | Bluetooth LE |
| 3. Connect | Same Wi-Fi: use it. Otherwise the phone opens a private 5 GHz network and the Mac joins. | Wi-Fi |
| 4. Send | Encrypted file data over one direct connection. | Wi-Fi |
| 5. Tidy up | The phone closes the network. The Mac returns to its usual Wi-Fi. | Both |

Links and short text go over Bluetooth alone, so the Mac's Wi-Fi is not touched.

**Route choice.** The phone first tries the Mac's address on the current network, with a one second limit. Guest networks that block devices from each other fail this test and fall through to the private network.

## 3. Approaches considered

| Approach | Verdict |
|---|---|
| **A. Bluetooth plus a private network hosted by the phone (chosen)** | Works with public tools on both systems. Cost: the Mac leaves its Wi-Fi during a direct transfer. |
| B. Imitate Quick Share, no Android app | NearDrop does this but needs one shared network. The router-free part would have to be reverse engineered and could break with any Google update. |
| C. Wi-Fi Aware or Wi-Fi Direct on the Mac | macOS supports neither for apps. Apple staff confirm Wi-Fi Aware is unavailable on Mac. |
| D. The Mac hosts the network | Apple removed the way for apps to do this. |

## 4. Technical decisions

**4.1 Phone network: Wi-Fi Direct group, not LocalOnlyHotspot.**
`WifiP2pManager.createGroup` accepts a chosen name, passphrase and 5 GHz band (Android 10+), and Android documents it for ordinary Wi-Fi clients. LocalOnlyHotspot picks random details each time on Android 15. Name format: `DIRECT-FL-<id>`. The passphrase is random and new for each session, sent over the encrypted Bluetooth channel. LocalOnlyHotspot is the fallback if a group cannot be created.

**4.2 Mac joins with CoreWLAN.**
Scan for the exact name, then `associate(to:password:)`. Expect macOS to need Location permission for this. Retry with a fresh scan up to three times, because CoreWLAN returns a vague -3900 error intermittently.

**4.3 Mac returns to its Wi-Fi.**
On macOS 26 an app cannot rejoin a saved network itself: the password is not readable and the call fails with -3900. So Flash lets macOS do it:

1. The phone closes the network, and macOS auto-joins a known one.
2. If still offline after 5 seconds, turn Wi-Fi off and on, which triggers auto-join.
3. Remove the `DIRECT-FL-` network from the saved list so the Mac never tries it later.
4. A recovery check at app launch repeats this if Flash or the Mac stopped mid-transfer.

**4.4 The Mac only listens; the phone always connects.**
Apple's local network permission covers outgoing connections but not accepting incoming ones. It is also unreliable for apps signed without an Apple account. Listening avoids both the prompt and the problem. The Mac must therefore not use Bonjour; it sends its addresses over Bluetooth instead. If the Mac firewall is on, macOS may ask once to allow incoming connections.

**4.5 Bluetooth roles never swap.**
The Mac is always the peripheral, the phone always the central. This halves the states to handle.

- Phone to Mac: the phone scans when the share sheet opens.
- Mac to phone: the Mac adds a "wake" service to its advertisement. The phone keeps a filtered system scan (`startScan` with a `PendingIntent`), which wakes Flash even when closed. No permanent notification.
- Always use `TRANSPORT_LE`. Macs also offer classic Bluetooth, and Android can otherwise choose it and find no service.
- No system Bluetooth pairing. Flash does its own, so there are no broken bonds to repair.

**4.6 Waking the phone.**
Android 12+ blocks starting a transfer service from the background. A battery optimization exemption is a documented exception and also helps against Samsung's app sleeping. Setup asks for it once. Transfers run in a `connectedDevice` foreground service. If step 0 shows this is unreliable, the fallback is an always-on low-priority service.

**4.7 Security.**

- Pairing: P-256 key exchange over Bluetooth, with commitment. Both screens show the same six digits; the user confirms on both.
- Keys are stored in Android Keystore-protected storage and the Mac Keychain.
- Each session: fresh keys derived with HKDF from the pairing secret plus new random values, mutual proof, then AES-256-GCM for every record, with counters to stop replay.
- Unpaired devices can neither send files nor trigger prompts.

**4.8 Transfer protocol.**

- One TCP connection, length-prefixed encrypted records, 1 MB file chunks, no compression.
- The manifest lists name, size, type, modified time and folder path. Paths are cleaned: no `..`, no absolute paths.
- Files are written to a hidden temporary name, verified with SHA-256, then renamed.
- Resume: an interrupted file continues from the last complete chunk for 24 hours.
- Check free space before accepting. Duplicate names become `photo (2).jpg`.
- Version number in the first message, so mismatched apps say "Update Flash" instead of failing.

**4.9 Tools.**

- Android: Kotlin, Jetpack Compose, min SDK 29, built by GitHub Actions. APK attached to a `latest` release.
- Mac: Swift, SwiftUI plus AppKit, `swift build` with Command Line Tools only, no Xcode. No `@State` or `@Observable` macros, as in the Notes app.
- `mac/build.sh run` creates a local signing certificate on first use. Without a stable certificate, macOS forgets permissions after each rebuild.
- `protocol/` holds the message format and shared test data. Both apps must pass the same tests.
- Original code only. Flying Carpet is GPL and was read for lessons, not copied.

## 5. Experience

### Setup, once

**Mac:** open Flash. One window, three rows with a single button each: Bluetooth, Location (with the reason: "macOS needs this to join your phone's private network"), Open at login. Then "Waiting for your phone".

**Phone:** open Flash. It explains, then asks for nearby devices, notifications and battery exemption, one at a time. It shows the Mac by name. Tap it, compare the six digits, confirm on both. A test file is sent so both routes are proven during setup.

The permission prompts are the only system dialogs; Android and macOS do not let apps restyle them.

### Phone to Mac

- Share from any app. **"MacBook Air" appears as its own target in the share sheet**, so it is one tap after Share. Android decides the order of targets, so its position can vary.
- A small glass panel slides up over the current app:

```
   ( photo stack )
   3 photos to MacBook Air
   ======------  48 MB of 96 MB
   Direct - 2 seconds left      Cancel
```

- It shrinks to a notification if dismissed. Success is a tick, a light vibration, and it closes itself.
- Quick Settings tile opens a file picker for sending without another app.

### Mac to phone

- Drop files on the menu bar icon, or right-click in Finder, then Services, "Send to S21+".
- A shortcut sends the current Finder selection. It is off until chosen, since it needs an extra permission.
- Received photos and videos appear in Gallery under "Flash". Other files go to Downloads/Flash.
- The phone notification has Open, Share and Delete.

### Mac menu bar panel

```
  Flash                          gear
  S21+            Nearby
  [      Drop files here        ]
  Recent
    IMG_2041.jpg   from phone   2 min
    Budget.xlsx    to phone     1 hr
```

- Recent items can be dragged straight out, opened, or shown in Finder.
- The icon fills as a transfer progresses.
- During a direct transfer it says "Wi-Fi paused, back in a few seconds".

### Behaviour rules

- Files from the paired device are accepted automatically. A setting can ask first.
- If the Mac has an active call or a VPN, Flash asks before leaving Wi-Fi. "Active call" means the microphone is in use.
- Every error says what happened and offers one button. Example: "Wi-Fi is off on your phone. Turn on".
- Multiple sends queue. Cancel works from either side.

### Look

- Light and dark, following the system. Liquid Glass on the Mac using native materials; matching blur on Android.
- One accent colour, large file thumbnails, short text, no settings on the main screens.
- Motion is limited to three moments: device found, progress, finished. Reduced motion is respected.
- All panels, pickers and confirmations are custom designed, apart from the required permission prompts.

## 6. Build steps

Each step ends with checks by Claude. The user is only asked to test at the milestones marked **Test**.

| Step | Work | Done when |
|---|---|---|
| 0. Proof | Bare apps: Bluetooth wake, private network, Mac join, 500 MB send, Wi-Fi return. | **Test 1**, about 10 minutes. Gate: see section 7. |
| 1. Design | Clickable prototypes of every screen in light and dark, plus the icon. | User approves the look. |
| 2. Protocol | Messages, encryption, resume, path safety, written test-first on both sides. | Same test data passes in Kotlin and Swift on CI. |
| 3. Pairing | Setup on both apps, six digit check, stored keys, unpair. | Wrong code, cancel and repeat pairing covered. |
| 4. Phone to Mac | Share target, panel, routes, saving, Wi-Fi recovery. | **Test 2.** |
| 5. Mac to phone | Drop, Finder service, wake, Gallery saving, notifications. | **Test 3.** |
| 6. Polish | History, queue, cancel, resume, settings, tile, animations, compare every screen with the design. | **Test 4**, a few days of real use. |

What Claude can check without the devices: builds, protocol tests, screenshots against the design. Bluetooth, Wi-Fi joining, speed and battery can only be proven on the real phone and Mac, which is why step 0 comes first.

## 7. Risks and the step 0 gate

| Risk | Pass mark in step 0 | If it fails |
|---|---|---|
| Mac cannot join automatically | 9 of 10 joins, no typing | Try LocalOnlyHotspot, then 2.4 GHz |
| Joining is slow | Transfer starts within 10 seconds | Keep the network up 60 seconds for follow-up sends |
| Wi-Fi does not come back | 10 of 10 returns within 20 seconds | Rejoin through the Wi-Fi menu, needs Accessibility permission |
| Phone does not wake | 9 of 10 with the screen off for 30 minutes | Always-on service with a quiet notification |
| Slow transfers | 20 MB/s or better on 5 GHz | Tune sockets and chunks, check the band |
| Phone loses its own Wi-Fi | Stays connected, or returns by itself | Tell the user in the panel |

These marks are targets, not measurements. If the first or third risk fails with every fallback, stop and rethink before building the rest.

## 8. Edge cases to cover

- Bluetooth or Wi-Fi off on either side; airplane mode.
- Mac asleep: Flash cannot wake it. The phone says "Open your Mac" and sends when it appears, for 10 minutes.
- Lid closed or app quit mid-transfer; phone out of range; phone hotspot already in use.
- Mac on Ethernet: no Wi-Fi interruption to warn about.
- Storage full; files over 4 GB; thousands of small files; empty files; folders; names with emoji or characters macOS and Android treat differently.
- Google Photos or Drive items that have to download first, and shared items with no known size.
- Phone replaced, app reinstalled, or keys missing on one side: offer to pair again.
- Two sends started at once from both sides.

## 9. Repository

```
flash/
  android/          Kotlin app
  mac/              Swift app and build.sh
  protocol/         message format and shared test data
  design/           approved prototypes
  docs/PLAN.md      this file
  .github/workflows android.yml, mac-check.yml
```

`master` stays installable. Work happens on branches and merges when CI passes.

## 10. Sources

- Apple staff on Wi-Fi Aware and Android: https://developer.apple.com/forums/thread/853064
- Apple on local network permission: https://developer.apple.com/documentation/technotes/tn3179-understanding-local-network-privacy
- Android Wi-Fi Direct group settings: https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pConfig.Builder
- Android background Bluetooth: https://developer.android.com/develop/connectivity/bluetooth/ble/background
- Android background start rules: https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- Rejoining Wi-Fi on macOS 26: https://github.com/philippjahn/sleepModeSwitcher
- Prior art: https://github.com/spieglt/FlyingCarpet and https://github.com/grishka/NearDrop
