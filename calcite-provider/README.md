# calcite-provider

Calcite's world generation, served over the world generation provider protocol 
(see [../PROTOCOL.md](../PROTOCOL.md)).

## Build

The provider is a Calx program built against a pinned Calcite checkout:

```sh
mise run compile-calcite              # debug
mise run compile-calcite --release    # release
```

Or directly:

```sh
./build.sh --release
```

`build.sh` clones [Calcite](https://github.com/ellipog/calcite) into `.calcite/`
at the commit in [CALCITE_VERSION](CALCITE_VERSION), copies [src/calcite_provider.calx](src/calcite_provider.calx)
into its `src/` tree, and writes the executable to
`target/{debug,release}/calcite-provider`.

Building Calcite requires [Calx](https://calxlang.com/guide/install/) and clang/lld.
You can install the required toolchain with `mise install`.

## Data

Calcite deliberately contains no Mojang code or assets. On first use the
provider reads the 5.6 MB slice of Mojang's client jar that holds the vanilla
data, checked against Calcite's pinned SHA-256, and caches it at:

    ~/.cache/calcite-worldgen/vanilla-[minecraft version].data

Set `CALCITE_DATA` to an existing archive path, or `CALCITE_CACHE` to another cache
directory, to override that.

To download it ahead of time, either run the provider directly:

```sh
calcite-provider --fetch-data /data/vanilla.data
```

or run the Java helper in `steelworldgen-native-calcite`:

```sh
java -cp native-calcite.jar com.bluedragonmc.steelworldgen.CalciteDataPrefetch /data/vanilla.data
```

## License

The provider source in this directory is part of SteelWorldGen and uses the
Apache-2.0 license as described in [../LICENSE.md](../LICENSE.md).

Calcite itself is MIT-licensed (Copyright (c) 2026 Aaen Studios); see
[LICENSE-CALCITE](LICENSE-CALCITE) and [NOTICE](NOTICE).
