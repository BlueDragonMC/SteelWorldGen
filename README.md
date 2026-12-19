# SteelWorldGen

![GitHub License](https://img.shields.io/badge/license-Apache--2.0-green)\*
![GitHub last commit](https://img.shields.io/github/last-commit/BlueDragonMC/SteelWorldGen)
![Minestom version](https://img.shields.io/badge/dynamic/toml?url=https%3A%2F%2Fraw.githubusercontent.com%2FBlueDragonMC%2FSteelWorldGen%2Fmain%2Fjava-client%2Fgradle%2Flibs.versions.toml&query=%24.versions.minestom&label=Minestom%20Version)

Implements vanilla Minecraft world generation in a Minestom world generator using a third-party Minecraft server implementation.

Two interchangeable providers are available: [SteelMC](https://github.com/Steel-Foundation/SteelMC/) (Rust, AGPLv3 license) and [Calcite](https://github.com/ellipog/calcite/) (Calx, MIT license).

<small>

_\* Licensing note: the Java libraries in this repo are Apache-2.0, but SteelMC and the SteelMC provider are provided under the AGPLv3 license. See [LICENSE.md](./LICENSE.md) for more details._

</small>

## How it works

SteelWorldGen is a bundle of three things:
1. A native library (SteelMC or Calcite) wrapped in a socket server that receives requests, generates chunks, and responds with them
2. A Java client library that sets up one of these generator servers and makes it easy to communicate with them
3. A Minestom world generator that uses the Java client to request chunks and then convert them into Minestom chunks

The native server wrappers respond with the same format that a Minecraft client would expect from a chunk packet, so it's easy to build your own client libraries.
See [PROTOCOL.md](./PROTOCOL.md) for more details.

The Java side is split into modules in `java-client`:

1. `steelworldgen-bridge` — standalone Apache-2.0 protocol client and process management for a world generation provider.
2. `steelworldgen-minestom` — adapts the protocol to a Minestom world generator through the `WorldGenProvider` API.
3. `steelworldgen-native-steel` — packages the AGPL-3.0 SteelMC `steel-provider` executable.
4. `steelworldgen-native-calcite` — packages the Apache-2.0 `calcite-provider` executable (Calcite itself is MIT).

When the first chunk is requested, `steelworldgen-bridge` extracts and runs the native executable and talks to it over a Unix socket.

## Installation

![Latest version](https://img.shields.io/badge/dynamic/xml?url=https%3A%2F%2Freposilite.bluedragonmc.com%2Freleases%2Fcom%2Fbluedragonmc%2Fsteelworldgen-minestom%2Fmaven-metadata.xml&query=%2Fmetadata%2Fversioning%2Flatest&label=Latest%20Version)

Depend on the shared Minestom adapter plus exactly one native provider:

```kotlin
repositories {
   maven(url = "https://reposilite.bluedragonmc.com/releases")
}

dependencies {
   implementation("com.bluedragonmc:steelworldgen-minestom:$VERSION")

   // Pick exactly one provider:
   runtimeOnly("com.bluedragonmc:steelworldgen-native-steel:$VERSION")   // SteelMC (AGPL-3.0)
   runtimeOnly("com.bluedragonmc:steelworldgen-native-calcite:$VERSION") // Calcite (Apache-2.0; Calcite itself is MIT)
}
```

The artifacts are independent:

- `com.bluedragonmc:steelworldgen-minestom` — shared Minestom adapter.
- `com.bluedragonmc:steelworldgen-bridge` — protocol client without Minestom, if you don't need the world-generator adapter.
- `com.bluedragonmc:steelworldgen-native-steel` — SteelMC provider (AGPL-3.0).
- `com.bluedragonmc:steelworldgen-native-calcite` — Calcite provider (Apache-2.0; bundles MIT Calcite).

### Binary compatibility

The prebuilt SteelMC and Calcite provider executables are compiled for Linux with the x86-64-v3 CPU architecture, and they're dynamically linked with glibc.

glibc 2.38 or newer is required. Supported Linux distributions include Ubuntu 24.04+, Debian 13+, Fedora 39+, and RHEL/Rocky Linux/AlmaLinux 10+. Alpine Linux isn't supported, so if you're running SteelWorldGen in a container, make sure to use a base image that uses glibc, like Ubuntu.

There aren't any Windows, macOS, or ARM binaries available at this time.

## Usage

```java
long seed = 42L;

Instance overworld = MinecraftServer.getInstanceManager().createInstanceContainer();
overworld.setGenerator(WorldGenProvider.getGenerator(seed));
overworld.setChunkSupplier(LightingChunk::new);

Instance nether = MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.THE_NETHER);
nether.setGenerator(WorldGenProvider.getGenerator(seed, Dimension.NETHER));
nether.setChunkSupplier(LightingChunk::new);

Instance theEnd = MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.THE_END);
theEnd.setGenerator(WorldGenProvider.getGenerator(seed, Dimension.THE_END));
theEnd.setChunkSupplier(LightingChunk::new);
```

### Calcite data

The Calcite provider downloads the Minecraft data it needs at runtime (unlike SteelMC, which bundles it into its executable).

The data is downloaded when it's first used, and it is cached in `~/.cache/calcite-worldgen/vanilla-<minecraft version>.data`.
To bake it into an image, run the prefetch class from `steelworldgen-native-calcite` in a build step. For example, with Docker:

```dockerfile
ENV CALCITE_DATA=/data/vanilla.data
RUN java -cp "/app/lib/*" com.bluedragonmc.steelworldgen.CalciteDataPrefetch
```

See [calcite-provider/README.md](./calcite-provider/README.md) for more details.

## Demo

For a full example, see `java-client/demo`. Run it locally with:

- SteelMC demo: `mise run demo --release`
- Calcite demo: `mise run demo-calcite --release`

It will start up a server on `localhost:25565` that you can join and fly around in.

## Building from Source

Prerequisite: install [`mise`](https://mise.jdx.dev/).

We use `mise` to manage tools (like Java, Gradle, Rust and Calx) and to define tasks like you would in a Makefile. It is configured in `mise.toml`.

### Shared Java build

```sh
mise run build
mise run build --release
```

The Java library is built to `java-client/minestom/build/libs/minestom-dev.jar`. To publish to a Maven repository, modify the repository hostname in [java-client/buildSrc/src/main/kotlin/publishing-conventions.gradle.kts](java-client/buildSrc/src/main/kotlin/publishing-conventions.gradle.kts) and run `mise run publish` (or `mise run publishToMavenLocal`).

### Provider-specific builds and tests

**SteelMC**

```sh
mise run compile-steel --release
mise run test-steel
```

**Calcite**

```sh
mise run compile-calcite --release
mise run test-calcite
```

## Performance

This project generates chunks much faster than vanilla Minecraft, but slower than a regular SteelMC server. `steel-provider` itself (the Rust side of this project) reaches almost the same throughput as standalone SteelMC when given enough concurrent requests. However, using it from Minestom adds the networking and conversion penalty.

Here are some benchmarks from my ThinkPad P1 Gen 6 laptop with an Intel Core i7-13800H (20 logical CPU cores), generating a 101×101 chunk area (10,201 chunks):

| Profile | Chunks/s (median, min–max) | Chunks/s per CPU-sec | Avg CPU cores (% of 20) | Avg RSS | Peak RSS |
|---------|----------------------------|----------------------|-------------------------|---------|----------|
| Steel | 1353.3 (1262.3–1363.7) | 76.1 | 17.7 (89%) | 0.93 GiB | 1.37 GiB |
| Fabric (vanilla baseline) | 91.2 (90.1–93.8) | 20.3 | 4.5 (22%) | 2.14 GiB | 3.47 GiB |
| Calcite server | 1189.9 (1149.7–1201.1) | 125.7 | 9.4 (47%) | 0.53 GiB | 0.63 GiB |
| steel-provider (native) | 1295.2 (1255.2–1298.9) | 68.0 | 19.0 (95%) | 0.45 GiB | 0.82 GiB |
| calcite-provider (native) | 1913.4 (1886.2–1924.4) | 112.3 | 17.1 (86%) | 0.49 GiB | 0.62 GiB |
| Minestom interop (Steel) | 701.1 (672.3–736.8) | 45.9 | 15.3 (76%) | 2.20 GiB | 4.15 GiB |
| Minestom interop (Calcite) | 833.8 (826.1–885.1) | 61.6 | 13.4 (67%) | 2.41 GiB | 4.24 GiB |

Reproduce the benchmarks yourself using `mise run bench`. It takes me about 10 minutes to run all 3 trials.

### AI Disclosure

The SteelMC and Calcite providers were written with a lot of AI assistance.
Those two downstream projects also appear to be heavily AI-assisted in their own development.
