// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "KiriHost",
    platforms: [
        .macOS(.v15)
    ],
    products: [
        .library(name: "KiriProtocol", targets: ["KiriProtocol"]),
        .executable(name: "KiriHost", targets: ["KiriHost"]),
    ],
    targets: [
        .target(
            name: "KiriProtocol",
            dependencies: [],
            path: "Sources/KiriProtocol"
        ),
        .executableTarget(
            name: "KiriHost",
            dependencies: ["KiriProtocol"],
            path: "Sources/KiriHost",
            linkerSettings: [
                .linkedFramework("AppKit"),
                .linkedFramework("ApplicationServices"),
                .linkedFramework("CoreGraphics"),
                .linkedFramework("CoreImage"),
                .linkedFramework("CoreMedia"),
                .linkedFramework("CoreVideo"),
                .linkedFramework("CryptoKit"),
                .linkedFramework("Network"),
                .linkedFramework("ScreenCaptureKit"),
                .linkedFramework("VideoToolbox"),
                .linkedFramework("AVFoundation"),
                .linkedFramework("CoreAudio"),
            ]
        ),
        .testTarget(
            name: "KiriProtocolTests",
            dependencies: ["KiriProtocol"],
            path: "Tests/KiriProtocolTests"
        ),
    ]
)