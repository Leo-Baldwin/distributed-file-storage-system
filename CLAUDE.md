# CLAUDE.md

Guidance for Claude Code sessions (and agents) working in this repo.

## What this is

A distributed, replicated file storage system in Java 21, which began as Leo Baldwin's final-year project and is tagged `v1.0-dissertation`. It is being grown into a **self-hosted, encrypted, decentralised backup and storage system**: if any host is lost, the data *and* the system can be recovered from the others.

**`docs/ROADMAP.md` is the plan and the source of truth for scope and phase order.** Update its status table when a phase lands.

## Hard rules

- **Never read, back up or test against the user's personal data.** That means `~/Documents`, `~/Desktop`, `~/Pictures`, Photos, iCloud Drive and anything under `~/Library`. This system is not a backup of Apple or iCloud data. Tests and manual runs use generated data in temporary directories only.
- **Workflow: commit to local `main`, never push.** Commit regularly as work progresses, with the full test suite passing at every commit. Leo reviews and pushes to GitHub when they choose; don't run `git push` or open pull requests. (Phases 0–2 used PRs; that has stopped.)
- **CI must stay green.** `.github/workflows/ci.yml` runs `mvn -B test` on every push to `main`, so a broken commit shows up as soon as Leo pushes it.
- **Every behaviour change comes with tests.** The project's credibility rests on the test suite.
- AI and distributed processing are optional extensions (Phase 9). Don't let them drive core design.

## Commands

```bash
mvn test                       # all tests (about 5 s)
mvn package                    # tests + target/dfs.jar
java -jar target/dfs.jar --help
java -jar target/dfs.jar coordinator
java -jar target/dfs.jar node --port 9101 --data-dir /tmp/dfs/n1
java -jar target/dfs.jar put FILE
java -jar target/dfs.jar get FILE_ID -o DIR
```

For a manual multi-process run, use non-default ports (for example 19000 and 1910x) and a `mktemp -d` directory, and kill the processes afterwards.

## Architecture

- **Coordinator** (`coordinator/`): the control plane. It never handles file bytes. **Every catalog write is a Raft proposal:** `CoordinatorServer.propose(CatalogCommand)` waits until it is applied, and `MetadataStore.apply` writes the change and the log index in one transaction. Never call the store's write methods from coordinator code. In-memory views (required copies, stripes) update in `onCatalogApplied`. A lone coordinator is a 1-member group; with `--coordinators`/`--advertise`, several replicate the catalog (`PeerLinks`). Only the leader serves clients and nodes (others reply `NOT_LEADER` with the leader's address, and `LEADER_CHECK` says who leads), and leader-only loops check `isLeader()`. Every leadership change resets the live view (nodes DOWN until they register, chunk locations forgotten, fresh planner and backup state). A new leader answers `RETRY_LATER` while recently seen nodes reconnect. Clients go through `CoordinatorClient.call`, and nodes and clients find the leader with `LeaderLocator`. `--rejoin` marks a replacement for a coordinator that lost its data: it is persisted, and the member doesn't vote until caught up. It must stay explicit, because automatic detection would stop a brand-new group electing its first leader. One thread per connection (`CoordinatorConnection`), which dispatches on message type. It holds:
  - durable metadata in SQLite (`meta/MetadataStore`: files, ordered chunk hashes per file, known nodes)
  - `ChunkLocations`, the in-memory index of which node holds which chunk, built **only** from node reports and deliberately not persisted
  - the heartbeat sweeper and placement: one copy per failure domain, most free space first
  - registration sessions: each `NODE_REGISTER` gets a session ID that heartbeats and chunk reports must echo
  - the replication engine (`RepairPlanner`, own thread): each cycle it settles in-flight tasks, repairs, removes surplus copies, then rebalances. Copies count **per failure domain**; nodes DOWN within `lostAfterMs` still count. Tasks (`protocol/NodeTask`: REPLICATE / DELETE, each with a TTL) go out in `NODE_HEARTBEAT_ACK`. It does nothing until it has a complete view: every UP node has finished its inventory, and every node restored from disk has re-registered or been lost.
  - **Deletion rules, which are safety-critical:**
    - only when every holder is UP and the live copies already span the required number of domains
    - at most one DELETE per chunk per `2 x taskTtlMs`
    - no DELETEs for one cooldown after startup
    
    Nodes run DELETEs immediately and discard any task older than its TTL.
  - **Erasure-coded files** (`dataShards`/`parityShards` on the file; stripes in the `file_shards` table and the in-memory `stripes()`):
    - Each chunk becomes k + m shard blobs on distinct domains.
    - The commit body holds, per chunk, the chunk hash and then the k + m shard hashes.
    - The planner's `scheduleShardRebuilds` issues `RECONSTRUCT` tasks to a node, which fetches k shards, decodes, verifies and stores.
    - Shards are excluded from surplus removal and rebalancing (`isShard`).
- **Node** (`node/`): the data plane. `ChunkStore` is content-addressed: `chunks/ab/cd/<sha256>`, verified on write, fsynced before it's acknowledged, deduplicated, and damaged copies are rewritten. It tracks `usedBytes` for quotas, reserving space atomically. `deleteIfCorrupt` deletes only on a successful read with a hash mismatch, **never on a read error**. Scrubbing (`scrubNow`) runs in the background. `NodeServer` registers, sends its full inventory (`NODE_CHUNKS_ADDED`), then reports new chunks and heartbeats; it re-registers if the connection is lost or its session goes stale. Its persistent ID is in `<dataDir>/node-id`.
- **Client** (`client/`): `UploadOrchestratorClient` and `DownloadOrchestratorClient`, plus `CoordinatorClient` and `NodeSession` (one reusable connection each). Uploads hash chunks, write to all targets in parallel, then commit the hash list (retrying on `MISSING_CHUNKS`). Downloads verify every chunk's hash. An unreachable node is skipped for the whole download; a bad copy is only skipped for that chunk.
- **Protocol** (`protocol/`, `transport/`): a 4-byte header length, then a JSON header (`Message`: type, data, bodyLength), then an optional binary body. Limits: 64 KiB header and 16 MiB body, enforced on both read and write. Newer messages are Java records. Lists of hashes always travel in the binary body (`common/ChunkHashes.pack`, `protocol/ChunkPlacements`), never in the JSON header.
- **Raft** (`raft/`, Phase 5): a from-scratch consensus core that the coordinator's catalog runs on. `RaftNode` is pure logic with no threads, clock or sockets: the owner calls `tick()`, `receive()` and `propose()` and sends whatever `drainOutbox()` returns. It includes pre-vote with leader stickiness, check-quorum, the §5.4.2 own-term commit rule, pipelined replication, and chunked snapshots. Storage is `MemoryRaftStorage` (simulator) or `FileRaftStorage` (fsync, CRC'd log records, and a log header tied to the snapshot). **Any change here must keep `RaftSimulationTest` green.** It is a seeded simulator covering drops, duplicates, reordering, partitions, crashes and crashes mid-write, and it checks safety after every step. Mutation-check new rules against it. `RaftNodeTest` pins exact message sequences found by review.
- **Config** (`config/`): records `CoordinatorConfig`, `NodeConfig` and `ClientConfig`. No hard-coded hosts or ports elsewhere.
- **CLI** (`cli/Dfs.java`): picocli. Every option has a `DFS_*` environment variable, and flags win over environment variables, which win over defaults.

## Conventions

- **New protocol messages:** add a POJO in `protocol/`, send it as `new Message("TYPE", gson.toJson(pojo))` with an optional body, add a `case` to the receiving connection's switch, and reply with an `ERROR` message (never an uncaught exception) on bad input.
- **Security model (Phase 4):**
  - **The data key** (`crypto/DataKeys`, unlocked from the key file by `crypto/KeyFile`) is used only by clients: `ClientConfig.keys`. Chunks are encrypted with `crypto/ChunkCipher` *before* hashing.
  - **The cluster token** (`crypto/ClusterToken`) is held by every machine. The handshake (`transport/Handshake`) mutually authenticates with it and runs a one-time X25519 exchange (`KeyExchange`). Every later message is sealed with AES-256-GCM per direction (`FrameCipher`, the sequence number as nonce). Proofs and keys are bound to the whole transcript, including both ephemerals. `transport/Handshake` runs on every connection: `server` in `CoordinatorConnection` / `NodeConnection`, `client` in `CoordinatorClient` / `NodeSession` / `NodeServer`.
  - **The coordinator key** (`--coordinator-key-file`, required with several coordinators) is held by coordinators only. A peer link proves it with `RAFT_HELLO` (an HMAC over the connection's `sessionBinding()`), and a connection that sends `RAFT` without that proof is closed. A cluster-token holder must never be able to write to the Raft log.
  - **Forgetting a snapshot needs the data key.** Each snapshot stores `forgetVerifier` = SHA-256 of `ChunkCipher.forgetProof(id)`, and `SNAPSHOTS_FORGET` must present the matching proofs. The verifier is carried in `CommitSnapshot` and in the catalog backup's `SnapshotTable` (format v2; v1 tables still load, without locks).
  - Pre-auth connections are capped per source address (`PreAuthSlots`) and globally. Invites need a passphrase of at least 12 characters, read from `DFS_INVITE_PASSPHRASE` (never `DFS_PASSPHRASE`).
  - **Never** give storage nodes or the Coordinator the data key.
  - `TestCluster` runs authenticated. The CLI tests pass `--cluster-token-file cluster.tokenFile` and use `--key-file` / `--passphrase-file` in temp directories. Never touch the real `~/.config/dfs`.
- **Catalog backup** (`coordinator/CatalogBackup`):
  - The Coordinator exports committed files (`MetadataStore.exportCatalog`), then gzips them and encrypts them with a token-derived key.
  - It stores the result as chunks (in `requiredCopies` at 3 copies) and hands each node a MAC'd pointer (`STORE_CATALOG_POINTER` task, saved as `<dataDir>/catalog-pointer.json`, never going backwards).
  - **Merge semantics:** every `NODE_REGISTER` carries the node's pointers (`common/CatalogPointer`, last 3, MAC-checked by nodes too). Any valid pointer not yet merged is fetched and *merged* (`importCatalog` is INSERT OR IGNORE, validated, all-or-nothing).
  - No backup is taken while a pointer is pending, and new generations are numbered above the highest seen.
  - `--recover-catalog` only adds a settle wait and a give-up warning (60 sweeps).
  - Never reintroduce "pick one pointer" or "only listen while recovering": both lose files.
- **Gzip hides plaintext from byte searches.** A "scan for the name" test proves nothing about compressed data. Check that it can't be decompressed or decrypted instead (see `CatalogBackupTest`).
- **zsh doesn't split unquoted variables.** In manual runs, use `${=VAR}` for option lists.
- **Mutation checks with Maven:** separate several test classes with **commas** (`-Dtest=A,B`). `+` only separates methods within one class (`A#m1+m2`). With `-Dsurefire.failIfNoSpecifiedTests=false`, a wrong pattern silently runs nothing and "passes".
- **Validate untrusted input at the edge.** Anything from the network is untrusted: hashes, IDs, file names, lengths. Chunk hashes must pass `ChunkHashes.isValid`; file names must be plain names with no separators.
- **Output:** client progress goes to stderr, and stdout carries results only (for example, file IDs), so `dfs` can be scripted. Failures exit non-zero.
- **Integration tests use `TestCluster`** (`src/test/.../integration/`). It starts a coordinator and N nodes in-process on port 0, each node with its own failure domain and fast heartbeats, and waits for registration. It also supports `addNode` and `restartCoordinator`. Don't use fixed ports or `Thread.sleep` to wait for startup.
- **Check that a test can actually fail.** For an important fix, remove it temporarily and confirm a test goes red. Phase 2 had three tests that couldn't fail until this was done.
- **Listen with `transport/VerifiedListener`, never a bare `new ServerSocket(port)`** (servers and test fixtures alike). On macOS another program can listen on `127.0.0.1:P` while we listen on all addresses at P. The OS allows it and even hands P out for port 0, and local connections then silently reach that program. Local developer tools on Leo's Mac do this, which caused the long-standing "no WELCOME / Read timed out" test hangs. `VerifiedListener` connects to itself after binding: for port 0 it picks another port, and for a fixed port it refuses to start. Clients use `Handshake.client(socket, …)`, which waits at most 10 s for a greeting and says why if none comes. To reproduce, trap thousands of ports with localhost-only listeners in a helper process. Linux (CI) forbids the overlap, so it never showed there.
- **Backups (Phase 6):** client side is in `client/BackupClient` and `SnapshotClient`, with `backup/SnapshotManifest` and `backup/RetentionPolicy`. Chunking is `common/ContentChunker` (FastCDC, seeded from the data key; its known-answer test must never change). Snapshot records are a replicated catalog command (`CommitSnapshot` / `ForgetSnapshots`), and their chunks count as required copies. Backups are always encrypted.
- **Garbage collection rules are safety-critical** (`CoordinatorServer.collectGarbage`). Keep all of them:
  - keep every chunk of committed files, snapshots, required copies and catalog backups nodes still point to
  - only collect chunks known for longer than `gcGraceMs`
  - honour claims from `CHUNKS_PRESENT`
  - doomed chunks are absent to commits and presence checks
  - `GC_DELETE` carries `minAgeMs`, which the node checks against file mtime; a de-duplicated re-upload touches the file
  - undelivered GC deletes expire in `RepairPlanner.drainTasks`
  - refuse without a complete view or within one grace period of becoming leader

  Mutation-check any change against `GarbageCollectionTest`.
- **Deployment (Phase 7):** `crypto/InviteFile` (a passphrase-sealed token and coordinator list, with expiry) and `deploy/Joiner` (writes `cluster.token`, `dfs.env` shared settings, and for a node `node.env` plus a service file). `cli/ConfigFileDefaults` lets every command read `DFS_*` settings from a file (flags, then env, then file, then defaults). Surefire sets the system property `dfs.config.file=none` for every test, so a settings file on the developer's machine can't leak in (`DfsCliTest` also sets it). An explicitly named settings file that is missing is an error. `Joiner` rolls back what it wrote on failure, reuses an identical existing `cluster.token`, escapes values, and refuses unit paths systemd can't take. Packaging: `scripts/package.sh`, `deploy/` (launcher, `install.sh`, systemd units). systemd and `install.sh` can't run on macOS: don't claim they're tested.
- **Dashboard (Phase 8):** `dashboard/Dashboard` (JDK `HttpServer`, loopback only, Host header must be `127.0.0.1`/`localhost`/`[::1]` with the port, a per-run key from the printed URL becomes a `dfs_dashboard_<port>` cookie that every request needs, GET/HEAD only, strict CSP), `ClusterWatcher` (probes every coordinator in parallel, each round capped at 4.5 s; when two claim to lead, the one the followers name wins; then STATUS and SNAPSHOTS_LIST from the leader on the same connection; keeps the last figures when no leader answers or while `StatusResponse.settling`, i.e. a new leader's nodes are reconnecting) and `EventLog` (what changed between readings; never compares figures from different leaders or settling ones, which would raise false alarms). The page (`src/main/resources/dashboard/`) inserts cluster data as text only, never HTML. It must stay read-only. `scripts/demo.sh` (`DEMO_AUTO=1` to run unattended) is the demo.
- **Capturing stdout in tests:** in-process nodes print from their own threads, so capture by thread (see `DfsCliTest.captureStdout`), not with a bare `System.setOut`.
- **Every phase gets an independent review** (a fresh agent reading the phase's commits) before the phase is called done; fix its findings in follow-up commits. It found a real durability bug in Phase 2.
- Keep the existing code style: Javadoc on public classes and methods, comments that explain *why*.
