# Flash

Send files between your own Android phone and Mac. No shared Wi-Fi, internet, cable or account.

The two find each other over Bluetooth. If they are on the same Wi-Fi, files go over it. If not, the phone opens a
private network, the Mac joins by itself, and then returns to its usual Wi-Fi. Everything is encrypted, and only paired
devices can connect.

## Install

**Phone:** download `Flash.apk` from the `latest` release.

**Mac** (macOS 14 or later, Command Line Tools only, no Xcode):

```
git clone https://github.com/Chimexx/flash.git
cd flash/mac && ./build.sh run
```

This builds Flash, installs it in Applications and opens it. To update: `git pull && ./build.sh run`.
The first build makes a signing certificate in its own keychain, so macOS remembers permissions between builds.

## Use

- **Phone to Mac:** Share, then your Mac. Or select text and choose Flash.
- **Mac to phone:** drop files on the bolt in the menu bar, right-click and choose Send with Flash, or use a Share menu.

If Flash is missing from Share menus on the Mac: System Settings, General, Login Items & Extensions, Sharing.
If the right-click entry is missing: System Settings, Keyboard, Keyboard Shortcuts, Services, Files and Folders.

## Build

- `android/` is built by GitHub Actions. It needs one repository secret, `FLASH_SIGNING`.
- `mac/` is built locally. `swift run FlashChecks ../protocol/vectors.json` runs the checks.
- `protocol/` describes the messages and holds the test data that both apps must pass.
- `docs/PLAN.md` explains the design and why.
