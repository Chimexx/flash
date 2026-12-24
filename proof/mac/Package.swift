// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "FlashProof",
    platforms: [.macOS(.v14)],
    targets: [.executableTarget(name: "FlashProof", path: "Sources/FlashProof")]
)
