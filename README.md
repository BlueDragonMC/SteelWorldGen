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
1. A native library (SteelMC or Calcite) wrapped in a TCP server that receives requests, generates chunks, and responds with them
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

The data is downloaded when it's first used, and it is cached in `~/.cache/calcite-worldgen`.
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

We use `mise` to manage tools (like Java, Gradle, Rust, Calx and Zig) and to define tasks like you would in a Makefile. It is configured in `mise.toml`.

### Shared Java build

```sh
mise run build
mise run build --release
```

By default, the SteelMC provider is built natively with `cargo build`. To instead cross-compile a completely static musl binary using [`cargo-zigbuild`](https://github.com/rust-cross/cargo-zigbuild), pass `--static` (`mise run build --release --static`).

The Java library is built to `java-client/minestom/build/libs/minestom-dev.jar`. To publish to a Maven repository, modify the hostname in [java-client/minestom/build.gradle.kts](java-client/minestom/build.gradle.kts) and run `mise run publish` (or `mise run publishToMavenLocal`).

### Provider-specific builds and tests

**SteelMC**

```sh
mise run compile-steel --release
mise run compile-steel --release --static # Compile with musl instead of glibc for better portability across Linux systems
mise run test-steel
```

**Calcite**

```sh
mise run compile-calcite --release
mise run test-calcite
```

## Performance

This project generates chunks much faster than vanilla Minecraft, but slower than a regular SteelMC server. `steel-provider` itself (the Rust side of this project) reaches almost the same throughput as standalone SteelMC when given enough concurrent requests. However, using it from Minestom adds the networking and conversion penalty.

On my ThinkPad P1 Gen 6 laptop with an Intel Core i7-13800H (20 logical CPU cores), I can generate:

- Steel: 1144 chunks/second
- Fabric: 90 chunks/second
- steel-provider (my Steel wrapper): 1132 chunks/second
- steel-provider + Minestom world generator wrapper: 575 chunks/second

Reproduce the benchmarks yourself using `mise run bench`. It takes me about 10 minutes to run all 3 trials.

### AI Disclosure

The SteelMC and Calcite providers were written with a lot of AI assistance.
Those two downstream projects also appear to be heavily AI-assisted in their own development.
