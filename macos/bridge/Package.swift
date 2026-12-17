// swift-tools-version: 5.9
import PackageDescription
let package = Package(name: "FolioMicBridge", platforms: [.macOS(.v13)], targets: [
    .target(name: "KiriProtocol"),
    .executableTarget(name: "FolioMicBridge", dependencies: ["KiriProtocol"])
])
