// swift-tools-version:5.9
import PackageDescription

// The core also builds on Linux, so CI can check it without waiting for a Mac.
#if os(Linux)
let package = Package(
    name: "Flash",
    dependencies: [.package(url: "https://github.com/apple/swift-crypto.git", "3.0.0"..<"4.0.0")],
    targets: [
        .target(name: "FlashCore", dependencies: [.product(name: "Crypto", package: "swift-crypto")]),
        .executableTarget(name: "FlashChecks", dependencies: ["FlashCore"]),
    ]
)
#else
let package = Package(
    name: "Flash",
    platforms: [.macOS(.v14)],
    targets: [
        .target(name: "FlashCore"),
        .executableTarget(name: "FlashChecks", dependencies: ["FlashCore"]),
        .executableTarget(name: "Flash", dependencies: ["FlashCore"]),
    ]
)
#endif
