// swift-tools-version: 6.2
import PackageDescription

#if os(macOS)
let dependencies: [Package.Dependency] = [
    .package(url: "https://github.com/iamwavecut/MLX-DLSS.git",
             revision: "e6e030caabe5f023bf367dd8328718f7ef8fcf3e"),
    .package(url: "https://github.com/ml-explore/mlx-swift", exact: "0.33.0")
]
let server: [Target] = [
    .executableTarget(name: "HongguoMac", dependencies: [
        "HongguoWire",
        .product(name: "DLSSMLX", package: "mlx-dlss"),
        .product(name: "MLX", package: "mlx-swift"),
        .product(name: "MLXNN", package: "mlx-swift")
    ], swiftSettings: [.swiftLanguageMode(.v5)])
]
#else
let dependencies: [Package.Dependency] = []
let server: [Target] = []
#endif

let package = Package(
    name: "HongguoMac",
    platforms: [.macOS(.v26)],
    dependencies: dependencies,
    targets: [
        .target(name: "HongguoWire"),
        .testTarget(name: "HongguoWireTests", dependencies: ["HongguoWire"])
    ] + server
)
