# Flash proof (throwaway)

Two bare apps that measure whether the design in `docs/PLAN.md` works on the real phone and Mac.
They only send random test data and discard it. Messages are not encrypted, and there is no pairing.
Do not keep them installed: any nearby copy of the proof could ask the Mac app to join a test network.

- Android: built by GitHub Actions, published as `Flash-proof.apk` on the `proof` release.
  `proof.keystore` is a throwaway key for this app only. The real app will use a private one.
- Mac: `cd proof/mac && ./build.sh run`. Command Line Tools only.
