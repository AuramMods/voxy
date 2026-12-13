# Server Voxy LODs on Forge 1.20.1

Install the same Voxy build on the Forge server and on clients that should receive its terrain. The server runs without OpenGL, Embeddium, Oculus, or a shader pack. It sends compressed voxel sections. The client resolves block and biome names against its registries, bakes resource-pack models, and builds the GPU meshes locally.

The LOD channel is optional. A Voxy client can still ingest terrain from a server without the channel. Clients without Voxy can use the server when its other mods permit them to join. On a connection with the LOD channel, the streamed cache is authoritative. Minecraft draws ordinary chunks and Voxy consumes the server's LOD updates for distant terrain. The singleplayer host reads the world's Voxy database directly. LAN guests use the LOD channel.

## Server configuration

Forge manages `voxy-server.toml` as a server config. By default the live file is `<world>/serverconfig/voxy-server.toml`. With a server-config redirector installed, edit the file in the directory selected by the redirector and restart the server. To keep custom values from 0.4.70, copy them from `config/voxy-server.toml` if the redirected location differs.

In singleplayer, **Video Settings → Voxy Server** updates the running world's settings when you apply changes. It also writes `defaultconfigs/voxy-server.toml` as a template for new configs. Without a template, Forge generates the Auram defaults below.

| Option | Default | Controls |
| --- | --- | --- |
| `distantGeneration` | `true` | Generate missing chunks. Turn this off to stream cached LODs and backfill chunks Minecraft has already saved. |
| `radiusChunks` | `256` | Horizontal radius in Minecraft chunks for server generation and streaming. The client rendering cutoff also defaults to 256 chunks and can be lowered locally. |
| `chunkJobs` | `1` | Maximum concurrent Voxy generation jobs with players online, including the singleplayer host. |
| `idleChunkJobs` | `16` | The corresponding job limit when no players are online. |
| `premeshJobs` | `16` | Maximum in-flight saved-column conversions across all dimensions. Also controls how many workers can compress the resulting LOD sections. `idleChunkJobs` does not change this limit. |
| `playerStreamKiBPerSecond` | `2048` | Voxy LOD bandwidth budget per remote player, in KiB/s at 20 TPS. |
| `serverStreamKiBPerSecond` | `8192` | Combined Voxy LOD bandwidth budget for all remote players, in KiB/s at 20 TPS. |
| `spawnDimensions` | [Default dimension list](../editions/forge-1.20.1-client/src/test/resources/voxy-server.toml) | Ordered list of dimensions with spawn anchors. IDs for missing dimensions can stay in the list. |
| `spawnAnchors` | `[]` | Optional overrides in `dimension=x,z` form using block coordinates. The Overworld uses its saved spawn and other dimensions default to X/Z `0,0`. |

With players online, the generator prioritizes occupied dimensions. Distance bands are two chunks wide. Within the same band, the generator favors terrain in the player's horizontal look direction. Turning changes the priority of pending work. An occupied dimension can also contribute a configured spawn anchor, with a 16-chunk scheduling penalty so nearby player coverage comes first.

Once the configured radius around every player and every spawn anchor in an occupied dimension has full chunks, Voxy can work on the next configured unoccupied dimension using `chunkJobs`. Saved full chunks count toward coverage while their LOD backfills finish. As soon as an occupied dimension needs coverage again, Voxy stops issuing tickets in unoccupied dimensions and lets existing tickets finish.

When nobody is online, Voxy fills the configured spawn areas in order. With Chunky enabled, it starts the next area once Chunky finishes the current one, without waiting for the saved columns to become LODs. The console reports generation and `premesh` rates separately by dimension every 60 seconds. Percentages and chunks left describe LOD coverage, not how much Minecraft terrain exists on disk. Fully covered dimensions move to a `Completed` line that shows their combined chunk count. Sampled coverage stays in the progress list. Start a disposable server with `-Dvoxy.traceServerLodJobs=true` to log individual ticket acquisitions and releases.

With `singleplayerIdleGeneration` enabled, Voxy keeps the same Chunky task and progress bar while the host plays alone. It admits no new positions while player chunks are pending and limits work to one position at a time when the average tick exceeds 50 ms. Otherwise, `idleChunkJobs` caps concurrent positions while the host is online. Chunky's own limit still applies. A LAN guest pauses idle generation.

When Minecraft saves a full chunk in an eligible area, Voxy queues its position for import. This also covers manually started Chunky runs. The queue is bounded; if saves outrun conversion, Voxy revisits the affected area. Chunk saves never wait for LOD compression.

To measure compression scaling independently of Minecraft region reads and tick rate, run `VOXY_BENCH_PREMESH=1 ./gradlew test --tests '*ServerColumnWriterTest' --rerun-tasks` from `editions/forge-1.20.1-client`. The benchmark compares the same adjacent columns with one, four, and eight compression workers, and verifies that each column was committed.

The server switches generation job limits as players join or leave. Previously started work can finish when a limit drops. The generation job limit controls Voxy's outstanding work. Minecraft manages the actual world-generation threads and can load dependency chunks for each Voxy ticket.

Once a Minecraft column is available, Voxy workers convert it to voxels and build its mip levels in parallel with other columns. Each dimension merges and commits one column at a time. Singleplayer combines repeated refreshes of the same section before reading it from the local database.

With the matched Cubism build, the writer pads the cut between planet faces before building mips. A padding voxel can take fluid from under its owning air block, or from a stacked pair of fluid cells beside the cut. The exposed layer keeps its rim. The writer repairs previously cached neighbors after it writes the canonical source column, and retains valid padding where the source data is missing.

Folded worlds use a separate cache directory for the fluid padding format. Voxy populates it from the save and keeps earlier cache directories available for rollback. For a matched Cubism and Voxy rollback, restore the corresponding save and keep the cache directory for that build.

In singleplayer, the top-right F3 panel shows the share of Minecraft's background worker capacity executing chunk generation, lighting, or load preparation. The count reflects the local server's Minecraft pool.

## Persistence and reconnects

- The world identity is stored in `<world>/voxy-server/world-id`. Each dimension stores its LODs and coverage in `voxy-server/lod.sqlite` within that dimension's save directory. For example, the Nether uses `<world>/DIM-1/voxy-server/lod.sqlite`.
- In singleplayer, existing LODs are available from that database as soon as the renderer opens it. When only a saved Minecraft chunk exists, the integrated server reads the region data and builds its LODs in the background, even with distant generation disabled. New commits and live edits become visible to the local renderer without waiting for a network offer, request, or send budget.
- Prism clients store downloaded terrain under `minecraft/.voxy/saves/<server-address>/remote-lod/<world-and-dimension>/lod.sqlite`. A warm reconnect checks cached content before downloading tile payloads. The client can keep displaying cached coarse geometry during refinement.
- Include the world ID and LOD databases with vanilla region data in a coordinated backup or restore. If restoring only region files, stop the server and move the corresponding `voxy-server` directories out of the save before starting it. Voxy can backfill the restored regions with generation disabled.
- The optional channel scopes packets by world, dimension, and connection. Portable content fingerprints reconcile caches across server restarts and restores, even when the restored server has lower revision numbers.

The renderer uses the current camera, viewport, and render precision to estimate the section detail it needs. The client prioritizes visible groups with missing data and follows the cached child masks to locate finer geometry. It also includes the coarse ancestors required to draw those groups. Turning, moving, and zooming can change the priority. The server checks every requested tile against the player's actual dimension and position. Fingerprint reconciliation keeps cached payloads reusable when the view priority changes.

Background delivery sends the coarsest level across the entire server radius. Its finer levels reach approximately 12, 24, 48, and 96 chunks for LODs 0 through 3. A visible request can refine terrain farther away when its projected size calls for it. The client keeps coarse geometry available while it receives the finer tiles needed to replace it. Stream payloads and offers share both bandwidth budgets. At very low rates, a large section may wait while enough credit accumulates to send it in one packet.

## Verification

Run `test build` from `editions/forge-1.20.1-client` with Java 17. For a smoke test, use a disposable Forge server with saved terrain beyond three chunks, a 12-chunk Voxy radius, and distant generation disabled. Join with an empty Voxy cache and a three-chunk client view distance. Capture the horizon, then reconnect after the stream finishes to measure the downloaded payload again. To test live edits, force-load a target outside vanilla view distance and add and remove a visible landmark there.

Measured on macOS with Forge 47.4.10, Java 17, GLA, Embeddium, Oculus, and AuramBliss. The test used a pregenerated flat world with structures. Timings start when the client reports that it opened the LOD stream.

| Measurement | Result |
| --- | --- |
| First visible distant terrain | By 2.8 seconds. The eight coarsest tiles were cached by 1.8 seconds. |
| Refinement | The first LOD 0 tile arrived by 15.7 seconds. All 1,722 scoped tiles were confirmed by 104 seconds. |
| Cold tile payload | 232,422 compressed bytes received, including retransmissions. |
| Server tick time | 5.69 ms mean at 20 TPS near the end of the cold run. An overlapping client launch and generation test on the same host produced a 56.43 ms sample at 17.72 TPS. |
| Offline generation throughput | 1.06 newly generated columns per second in one measured 60-second window, with a four-ticket peak. |

The same camera showed only sky in the control run on a Forge client without Voxy. A distant tower added and removed seven chunks from the client appeared and disappeared live. After restoring the regions and Voxy database together, the client accepted the older authoritative revisions. The ticket trace recorded four releases during shutdown. It also recorded four releases followed by retries after a deliberately induced timeout.

In a separate 128-chunk test, a landmark 50 chunks away was cached at LODs 3 and 4 while its LOD 0 tile stayed out of the client cache. After teleporting to within 10 chunks, the fine tile arrived in 15.2 seconds. The vanilla view distance stayed at three chunks. After the cache caught up, reconnecting at the same position received zero compressed tile payload bytes during the 44-second check.

On the macOS singleplayer smoke client, a copy of an existing save started with an empty Voxy database, distant generation disabled, and both stream budgets set to 1 KiB/s. Voxy imported saved columns, drew terrain beyond the three-chunk view distance, and showed a red marker 62 blocks away being placed and removed. The client logged zero streamed terrain bytes and the new database contained zero wire tiles. A separate TCP connection to a local dedicated server with 8 KiB/s per player and 4 KiB/s total received terrain through the network channel.

The 541-jar Auram client connected at three-chunk vanilla distance and rendered a streamed tower with AuramBliss. Both the server and the client recorded block light levels of 15, 14, and 13 at the glowstone and the two voxels above it. The disposable server used the pack's server-side exclusions, retained GuideME for Applied Energistics 2, and used a 240-second startup watchdog threshold to let WorldEdit finish indexing block states. Distant Horizons rendering was disabled on the client. The available Windows VM entries were invalid, so the platform smoke test was on macOS.
