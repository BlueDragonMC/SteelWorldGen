# World Generation Provider Wire Protocol

## Transport

The server accepts a single endpoint as its first command-line argument:

- A **Unix socket path**, e.g. `/tmp/steel-provider.sock`.
- A **TCP address**, e.g. `0.0.0.0:4096`.

## Framing

All integers are **big-endian**. The request is fixed-size and is sent without
a length prefix; the response is variable-size and is length-prefixed with a
`u32` payload length.

## Request (client → server)

The request is always exactly 17 bytes:

```
u64 seed            big-endian, world seed
i32 chunk_x         big-endian, chunk coordinate
i32 chunk_z         big-endian, chunk coordinate
u8  dimension       0 = overworld, 1 = nether, 2 = the_end
```

## Response (server → client)

The response is a frame: `u32 payload_length` followed by a payload of exactly
that many bytes.

```
u32 payload_length = 4 + len(data)
u32 status         big-endian; 0 = ok, 1 = error
byte[] data
```

- **status 0 (ok)** — `data` is the generated chunk's sections in Minecraft's
  network chunk-section serialization format (paletted block-state and biome
  sections), starting at the dimension's minimum section.

  See https://minecraft.wiki/w/Java_Edition_protocol/Chunk_format#Data_structure
  for more details. The data array here is the same as the one mentioned on the wiki.

  Block-state IDs, biome IDs, and section layout are emitted for the target
  Minecraft data version of the client. Some servers might generate chunks for
  a lower data version and then translate the block state and biome IDs to those of
  a newer data version. Clients should use registries matching the target data version.

  Biome IDs are normalized to the alphabetical rank of each biome key in the
  target data version's biome set (for example, `minecraft:badlands` is 0), not
  the client's internal registry order. Clients may need to map these ranks to
  their own biome registry IDs.

- **status 1 (error)** — `data` is a UTF-8 error message.

## Connection semantics

- A client should send one request and read one response on a connection before
  sending the next request. Providers support multiple concurrent connections.
- The **SteelMC provider (`steel-provider`)** handles each connection on its own
  thread. Completed chunk requests reuse a `WorldgenContext` per (seed,
  dimension) pair, created on first use and evicted after two minutes idle.
- The **Calcite provider (`calcite-provider`)** uses a single event loop and a
  shared worker pool per (seed, dimension) pair, created on first use and kept
  for the process lifetime. Requests pipelined on one connection may complete
  out of order; the synchronous request/response pattern above avoids this.
- A client can close the connection (or the server closes it) after any
  response; the server returns to accept() when it reads EOF.
