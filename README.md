# Distributed File Storage System

A Java-based distributed file storage system built from scratch using raw TCP sockets and a custom binary framing protocol. The system splits files into fixed-size chunks, distributes them across multiple storage nodes with configurable replication, and reconstructs them on download — providing fault tolerance and redundancy without relying on any third-party frameworks.

Developed as a final-year project for **BSc Software Engineering** at Anglia Ruskin University.

---

## Table of Contents

- [Architecture](#architecture)
- [How It Works](#how-it-works)
- [Wire Protocol](#wire-protocol)
- [Replication](#replication)
- [Project Structure](#project-structure)
- [Getting Started](#getting-started)
- [Running Tests](#running-tests)
- [Configuration](#configuration)
- [Limitations & Future Work](#limitations--future-work)

---

## Architecture

The system follows a **control-plane / data-plane separation** pattern inspired by systems like Hadoop HDFS and the Google File System. Three distinct component types interact over TCP:

```
┌────────────────────────────────────────────────────────────────┐
│                          Client                                │
│    (UploadOrchestratorClient / DownloadOrchestratorClient)     │
└──────────┬──────────────────────────────────┬──────────────────┘
           │  metadata (control-plane)        │  chunks (data-plane)
           ▼                                  ▼
┌──────────────────────┐         ┌──────────────────────┐
│   Coordinator        │         │   Node Server(s)     │
│   Server             │         │                      │
│                      │         │  - Chunks stored by  │
│  - Files + chunk     │         │    SHA-256 hash      │
│    lists (SQLite)    │         │  - Verifies hashes   │
│  - Node registry     │         │    on upload         │
│  - Chunk locations   │◀────────│  - Reports what it   │
│    (from node        │inventory│    holds             │
│    reports)          │         │                      │
│  - Placement         │         │  Stores NO metadata  │
└──────────────────────┘         └──────────────────────┘
```

**Coordinator Server** — Central control-plane that keeps the durable metadata (files, the ordered chunk hashes that make up each file, and known nodes) in SQLite. It tracks node health via heartbeats, enforces the file lifecycle (UPLOADING → COMPLETE) and decides placement. It never handles or stores file content. It also doesn't persist which node holds which chunk: nodes report that themselves, so the index is rebuilt automatically after a restart.

**Node Server(s)** — Data-plane storage units that store and serve chunks, addressed by the SHA-256 of their content. Each Node keeps a background connection to the Coordinator, over which it registers, sends heartbeats, and reports its full chunk inventory followed by each new chunk as it arrives. Nodes know nothing about files: they simply store and return chunks.

**Client Applications** — Orchestrate file operations by first contacting the Coordinator for metadata and upload/download plans, then communicating directly with Node servers for chunk transfer. The client handles file chunking, multi-node replication during upload, and file reconstruction during download.

---

## How It Works

### Upload Workflow

1. Client sends `FILES_INIT_REQUEST` to the Coordinator with the file's name, size and chunk size.
2. Coordinator creates a file record (`UPLOADING`), chooses target Nodes (see [Replication](#replication)) and returns the upload plan.
3. Client splits the file into fixed-size chunks (default 4 MiB) and hashes each one (SHA-256).
4. Each chunk is uploaded with `CHUNK_UPLOAD` to **all** targets in parallel, over one reused connection per Node. Every target must acknowledge (strict consistency). Nodes recompute the hash and reject mismatched data, and a chunk a Node already holds isn't stored twice.
5. Client sends `FILES_COMMIT` with the ordered chunk hashes. The Coordinator checks that every chunk is held by at least one Node, then marks the file `COMPLETE`. If a Node hasn't reported a just-stored chunk yet, the reply is `MISSING_CHUNKS` and the client retries shortly.

### Download Workflow

1. Client sends `FILES_GET_REQUEST` with the file ID.
2. Coordinator returns the file's metadata and, for every chunk, which `UP` Nodes hold it.
3. Client fetches each chunk from one of its holders and **verifies it against its hash**:
   - If a Node is unreachable, it's skipped for the rest of the download.
   - If a Node returns a missing or corrupted chunk, only that copy is skipped, and the next holder is tried.
4. Chunks are written in order to a temporary file, which is moved into place only once the whole file has arrived and its size matches.

### Node Health Monitoring

- Each Node sends periodic heartbeats to the Coordinator (every 5 seconds).
- A background sweeper thread on the Coordinator marks Nodes as `DOWN` if no heartbeat is received within 15 seconds.
- Only Nodes with `UP` status are selected for new file uploads.
- Each Node keeps a persistent ID in `<dataDir>/node-id`. If the Coordinator restarts, it remembers known Nodes as `DOWN` until each one reconnects, registers again and re-sends its chunk inventory.

---

## Wire Protocol

The system uses a custom binary framing protocol over TCP. Every message follows this structure:

```
┌──────────────┬──────────────────────────┬─────────────────────┐
│  4 bytes     │  N bytes                 │  M bytes            │
│  Header Len  │  JSON Header (UTF-8)     │  Binary Body        │
│              │  {type, data, bodyLen}   │  (chunk bytes)      │
└──────────────┴──────────────────────────┴─────────────────────┘
```

The JSON header contains a `type` field (message discriminator), a `data` field (serialised request/response payload), and a `bodyLength` field declaring the size of the optional binary body. This design separates control metadata from raw file data, enabling efficient binary transfer without encoding overhead.

### Protocol Messages

| Message Type | Direction | Purpose |
|---|---|---|
| `FILES_INIT_REQUEST` | Client → Coordinator | Initiate file upload |
| `FILES_INIT_RESPONSE` | Coordinator → Client | Return upload plan with Node targets |
| `CHUNK_UPLOAD` | Client → Node | Store a chunk under its hash (body: chunk bytes) |
| `CHUNK_UPLOAD_ACK` | Node → Client | Acknowledge chunk persistence |
| `FILES_COMMIT` | Client → Coordinator | Commit a file (body: ordered chunk hashes, 32 bytes each) |
| `FILES_COMMIT_ACK` | Coordinator → Client | `OK`, `MISSING_CHUNKS` (retry) or `ERROR` |
| `FILES_GET_REQUEST` | Client → Coordinator | Request a file for download |
| `FILES_GET_RESPONSE` | Coordinator → Client | Metadata, plus per chunk its hash and holders (binary body) |
| `CHUNK_DOWNLOAD` | Client → Node | Request a chunk by hash |
| `CHUNK_DOWNLOAD_RESPONSE` | Node → Client | Return chunk (body: chunk bytes) |
| `NODE_REGISTER` | Node → Coordinator | Register a storage node |
| `NODE_REGISTER_ACK` | Coordinator → Node | Confirm registration |
| `NODE_HEARTBEAT` | Node → Coordinator | Periodic liveness signal |
| `NODE_HEARTBEAT_ACK` | Coordinator → Node | Acknowledge heartbeat, carrying any tasks for the Node (`REPLICATE` a chunk to another Node, or `DELETE` a surplus copy) |
| `NODE_CHUNKS_ADDED` | Node → Coordinator | Chunks this Node holds (body: hashes); full inventory after registering, then new chunks |
| `NODE_CHUNKS_REMOVED` | Node → Coordinator | Chunks this Node no longer holds (body: hashes), e.g. deleted by scrubbing |
| `NODE_CHUNKS_ACK` | Coordinator → Node | Acknowledge a chunk report |
| `STATUS_REQUEST` / `STATUS_RESPONSE` | Client ↔ Coordinator | Hosts and replication health, for `dfs status` |

---

## Replication

The system implements **client-driven synchronous replication**:

- When an upload starts, the Coordinator chooses up to the replication factor (default 3) of `UP` Nodes:
  - **never two in the same failure domain**, because copies on one machine fail together
  - the Node with the most free space within each domain
  - the domains with the most free space first
- Each file can ask for its own number of copies (`dfs put --copies N`); otherwise the cluster's replication factor applies. A chunk shared by several files keeps the highest count any of them asks for.
- If there are fewer domains than a file needs, it starts with fewer copies and the client prints a warning. The rest are added automatically when more hosts join.
- During upload, the client sends each chunk to **all** targets and requires an OK ACK from every Node before proceeding (strict acknowledgement policy).
- The Coordinator tracks replication **per chunk**, from what Nodes report, not per file. Downloads use any Node holding a chunk and fail over transparently.

### The Replication Engine (self-healing)

After upload, the Coordinator's replication engine keeps every chunk at its required number of copies by itself. Every few seconds it runs four steps, in priority order:

1. **Settle.** A copy task is done once the target Node reports holding the chunk, and a delete once the Node stops reporting it. Anything older than 60 s is abandoned and retried.
2. **Repair.** Chunks with fewer copies than required get a new copy, most endangered first. A Node holding the chunk pushes it directly to a Node in a failure domain that doesn't have one yet, so data never passes through the Coordinator. If no such domain exists, the chunk waits, rather than ever doubling up on one machine.
3. **Remove surplus.** Chunks with more copies than required, for example after a lost host comes back, lose one copy: from a domain holding two if there is one, otherwise from the fullest Node. This only happens when every holder is `UP`, so a copy is never removed on the strength of one that might not come back.
4. **Rebalance,** only when nothing else is in flight. If the fullest Node is more than 10 percentage points fuller than the emptiest, a few of its chunks are copied to the emptiest, and step 3 then removes the old copies. Copy first, delete after, so a chunk never drops below its count mid-move.

The Coordinator hands out this work in its replies to Node heartbeats, so it never needs to open connections to Nodes. Work is rate-limited per Node and overall.

**Lost hosts and the grace period.** A Node that stops sending heartbeats is `DOWN` after 15 s, but its copies keep counting until it has been down for `--lost-after-minutes` (default 10). Only then is it `LOST` and its copies recreated elsewhere, so a reboot or a brief network blip doesn't trigger a flood of copying. If a lost Node later returns, its now-surplus copies are cleaned up.

**Scrubbing.** Every Node re-verifies all its chunks against their hashes in the background: every 6 hours by default, at most 20 MiB/s. Corrupt copies (bit rot, a failing disk) are deleted and reported, and the repair loop restores them from a healthy copy. A Node also verifies a chunk before pushing it to another Node, so corruption is never spread.

**Quotas.** `dfs node --quota-gb N` caps how much data a Node stores, so the cluster never fills a disk you also use for other things. A Node at its quota refuses new chunks, and placement and rebalancing use the quota to judge how full each Node is.

**Watching it.** `dfs status` lists every host (`UP`, `DOWN` or `LOST`, with its chunk count and free space), counts chunks as healthy, under-replicated or unavailable, and shows repairs, rebalancing moves and surplus copies removed. It exits with code 2 if any chunk has no readable copy, so scripts can alert on it.

**The dashboard.** `dfs dashboard` shows the same as a web page that refreshes itself every 2 seconds: which coordinator leads, every storage node and its space, copy health and repairs, snapshots, and a running list of what happened ("127.0.0.1:19203 stopped answering", "127.0.0.1:19202 is now the leader", "4 missing copies recreated"). It runs on the machine you look from, and only that machine can open it, through the address it prints (`http://127.0.0.1:9800/?key=…`: the random key keeps other users and programs on the machine out too). It talks to the cluster over the usual encrypted connections, so it follows the leader through a failover. `scripts/demo.sh` starts a cluster on one machine, backs up a folder of generated files, unplugs the leader and a storage node while you watch, and restores every file byte-identical.

### Erasure Coding

As an alternative to full copies, a file can be stored with **Reed–Solomon erasure coding**: `dfs put --erasure 4+2`.

- Each chunk is split into **k data shards plus m parity shards**, every shard on a **different machine**. Any k of the k + m shards rebuild the chunk, so **m machines can be lost**.
- `4+2` survives 2 lost machines at **1.5×** storage. Full copies need 3× to survive the same.
- **Reads** fetch the data shards first, and if they all arrive no decoding is needed. Otherwise parity shards are fetched until k good ones are in hand, and the chunk is decoded. Every shard is verified against its hash, and the decoded chunk against the chunk's own hash.
- **Self-healing:** when a machine is lost, the replication engine asks a node on a machine holding no other shard of that stripe to fetch any k surviving shards, rebuild the missing one, verify it and store it. Stripes missing the most shards are rebuilt first.
- The arithmetic is implemented from scratch (`common/ReedSolomon.java`): GF(2⁸) with polynomial 0x11D, and a systematic Vandermonde construction so data shards are stored as-is.
- An erasure-coded upload needs k + m machines (failure domains) to be up, and is refused with a clear error otherwise.

## Security

Two separate secrets protect the cluster:

| Secret | Who holds it | What it protects |
|---|---|---|
| **Data key** (in your key file) | Only the machines you upload and download from | File contents and names. Storage hosts and the Coordinator never see it. |
| **Cluster token** | Every machine in the cluster | Membership. Without it, nothing can talk to the Coordinator or any node. |

**Encryption (client side).**
- Each chunk is encrypted with **AES-256-GCM** before it leaves your machine, and file names are encrypted too. Hosts only ever store ciphertext.
- Chunk encryption is deterministic: the nonce is derived from the content. The same content under the same key therefore encrypts identically, and **deduplication still works**. The trade-off is that someone with access to the stored data can see that two chunks are identical, never what they contain.
- Downloads verify every chunk's hash, then decrypt. GCM authentication rejects a wrong key or modified data.
- **Each file carries an authenticated record.** The uploading client computes a keyed checksum (an HMAC, under a fourth derived key) over the file's ID, encrypted name, size, layout and ordered chunk hashes. The downloading client checks it before writing anything, so a tampering Coordinator can't reorder chunks, splice in chunks from another file or swap names, even though each chunk would still decrypt.
- A client holding keys refuses unencrypted files unless given `--allow-unencrypted`, so a planted plaintext file can't stand in for one of yours.
- The tests prove the claim by uploading a file with a recognisable name and contents, then scanning every byte the cluster stored: node chunk stores and the Coordinator's SQLite database and WAL. No plaintext appears.

**Keys.**
- `dfs init` creates a random 256-bit master key. Separate keys for chunks, nonces and names are derived from it with HKDF.
- The master key is stored in a key file (`~/.config/dfs/key` by default, readable only by you), encrypted under a key derived from your passphrase with **Argon2id** (64 MiB of memory, 3 passes).
- `dfs init` also prints a **recovery key** once: the master key in Base32, with a checksum. `dfs init --recover` rebuilds the key file from it.
- **If you lose both the passphrase and the recovery key, the data cannot be recovered by anyone.**

**Authentication (every connection).** Every connection starts with a mutual challenge-response:
- Each side proves with HMAC-SHA256 that it holds the cluster token, without sending it.
- Fresh random challenges make a recorded exchange useless.
- Clients check the server's proof as well, so an impostor server is rejected.
- Unauthenticated peers get an error and are disconnected. Before authenticating, a peer may send only one small message, must finish within one overall 10-second deadline, and at most 64 such peers may be pending, so tokenless peers can't exhaust memory or threads.
- **Every later message is authenticated too.** Both sides derive per-direction session keys from the token and the handshake's challenges, and every message carries an HMAC over its sequence number, header and body. Someone on the network path can't inject, alter, replay or reorder messages after the handshake, and relaying a handshake gains them nothing.

`dfs cluster-token --out FILE` creates the token. The Coordinator and Nodes refuse to start without one unless given `--insecure-no-auth`.

**Catalog backup and recovery.** The Coordinator's catalog (which chunks make up which file) is backed up into the cluster itself:
- **Backup:** whenever files have changed (every 60 s by default), the catalog is compressed, encrypted with AES-256-GCM under a key derived from the cluster token, and stored as ordinary chunks. The replication engine keeps those chunks at 3 copies.
- **Pointers:** every node keeps authenticated pointers to the 3 newest backups, checking each pointer's tag with the cluster token.
- **Merging, not choosing:** whenever a node registers, it reports its pointers, and the Coordinator **merges** any valid backup it hasn't seen yet. Merging only adds files, so restoring several backups, in any order, never loses anything:
  - a node holding a newer backup that comes back late is still merged in;
  - a replacement Coordinator started *without* the flag adopts the cluster's catalog instead of overwriting it;
  - no backup is written while a reported one is still unmerged, and new backups are always numbered above anything seen.
- **Recovery:** if the Coordinator's machine is lost, start a replacement with an empty data directory. `--recover-catalog` makes it wait for the nodes' reports to settle before merging, and warn clearly if no backup turns up within 5 minutes.
- **Proof:** a test and a real-process drill delete the Coordinator's data completely and read every file back.
- **What it reveals:** machines holding the token could read the catalog (sizes, which chunks belong together). Encrypted files' names stay encrypted under your data key, and each encrypted file's authenticated record is still checked on download.

**Not covered yet:**
- **Every connection is encrypted** (AES-256-GCM) after a mutual handshake proving both ends hold the cluster token. Each connection makes one-time X25519 keys, so traffic recorded today stays unreadable even if the cluster token leaks later (forward secrecy). Altered, injected, replayed or reordered messages are rejected. Only message sizes and timing are visible on the network. Built in: nothing like a VPN is needed between your machines at home.
- Recovery is manual: losing the Coordinator stops uploads and downloads until a replacement is started. Automatic failover between several Coordinators comes in Phase 5.

### On-Disk Storage Layout

Each Node stores chunks under their SHA-256 hash, two directory levels deep so no single directory grows too large:

```
<dataDir>/node-id
<dataDir>/chunks/ab/cd/abcd…(64 hex characters)
```

Chunks are written to a temporary file and renamed into place, so a crash never leaves a partial chunk under a valid name. The Coordinator keeps its metadata in `<coordinator data dir>/metadata.db`.

---

## Project Structure

```
src/main/java/com/leo/dfss/
├── cli/
│   └── Dfs.java                           # The `dfs` command (coordinator | node | put | get | status)
├── client/
│   ├── UploadOrchestratorClient.java      # Client-side upload orchestration
│   ├── DownloadOrchestratorClient.java    # Client-side download orchestration
│   ├── CoordinatorClient.java             # One request/response connection to the Coordinator
│   ├── StatusClient.java                  # Fetches cluster status
│   └── NodeSession.java                   # One reusable connection to a Node (also used Node-to-Node)
├── common/
│   ├── ChunkHashes.java                   # SHA-256 chunk addresses and binary hash lists
│   └── ReedSolomon.java                   # Erasure coding over GF(2^8), from scratch
├── config/
│   ├── CoordinatorConfig.java             # Coordinator settings
│   ├── NodeConfig.java                    # Node settings
│   └── ClientConfig.java                  # Client settings
├── coordinator/
│   ├── CoordinatorServer.java             # Central control-plane server
│   ├── CoordinatorConnection.java         # Per-connection protocol handler
│   ├── ChunkLocations.java                # Which node holds which chunk (from node reports)
│   ├── FileMetadata.java                  # File record, lifecycle and copy count
│   ├── NodeInfo.java                      # Node health/status record (UP / DOWN / LOST)
│   └── RepairPlanner.java                 # The replication engine: repair, surplus removal, rebalancing
├── meta/
│   └── MetadataStore.java                 # SQLite persistence for files, chunk lists, nodes
├── node/
│   ├── NodeServer.java                    # Data-plane storage server
│   ├── NodeConnection.java                # Per-connection chunk handler
│   └── ChunkStore.java                    # Content-addressed chunk storage on disk
├── protocol/
│   ├── Message.java                       # Wire protocol header envelope
│   ├── FilesInitRequest.java              # Upload initiation request
│   ├── FilesInitResponse.java             # Upload plan response (with targets)
│   ├── FilesCommitRequest.java            # File commit request
│   ├── FilesCommitAck.java                # Commit acknowledgement
│   ├── FilesGetRequest.java               # Download metadata request
│   ├── FilesGetResponse.java              # Download metadata response (with sources)
│   ├── ChunkUploadRequest.java            # Chunk upload header
│   ├── ChunkUploadAck.java                # Chunk upload acknowledgement
│   ├── ChunkDownloadRequest.java          # Chunk download request
│   ├── ChunkDownloadResponse.java         # Chunk download response
│   ├── NodeRegisterRequest.java           # Node registration request
│   ├── NodeRegisterAck.java               # Node registration acknowledgement
│   ├── NodeHeartbeat.java                 # Node heartbeat message
│   ├── NodeHeartbeatAck.java              # Heartbeat acknowledgement
│   ├── NodeChunksAdded.java               # Node chunk inventory report
│   ├── NodeChunksRemoved.java             # Node reports chunks it no longer holds
│   ├── NodeTask.java                      # REPLICATE / DELETE work handed to a Node
│   ├── StatusResponse.java                # Cluster status for `dfs status`
│   ├── NodeEndpoint.java                  # Where a node can be reached
│   └── ChunkPlacements.java               # Binary per-chunk holder lists
└── transport/
    ├── TcpMessageReader.java              # Framed message deserialiser
    ├── TcpMessageWriter.java              # Framed message serialiser
    └── ReceivedMessage.java               # Header + body container

src/test/java/com/leo/dfss/
├── client/
│   └── SafeFileNameTest.java              # Server-supplied file names can't choose a path
├── common/
│   ├── ChunkHashesTest.java               # Hashing (known vector) and hash list packing
│   └── ReedSolomonTest.java               # Field arithmetic, a hand-computed vector, every erasure pattern
├── coordinator/
│   ├── CommitTest.java                    # A file is never COMPLETE unless every chunk is held
│   ├── FileMetadataTest.java              # Chunk count calculation
│   ├── PlacementTest.java                 # Failure-domain and free-space aware placement
│   └── SurplusRemovalTest.java            # Safety rules for removing extra copies
├── meta/
│   └── MetadataStoreTest.java             # Metadata survives reopening; commit-once
├── node/
│   └── ChunkStoreTest.java                # Content addressing, dedup, integrity, path safety
├── protocol/
│   └── ChunkPlacementsTest.java           # Placement encoding
├── transport/
│   └── TcpMessageReaderTest.java          # Framing and message size limits
├── testsupport/
│   └── HangDumpExtension.java             # Thread dump if any test runs over 20 s
└── integration/
    ├── TestCluster.java                   # Starts a Coordinator + N Nodes on free ports
    ├── UploadDownloadRoundTripTest.java   # End-to-end uploads, downloads and failover
    ├── ContentAddressingTest.java         # Dedup, corrupted copies, Coordinator restart, empty files
    ├── NodeLifecycleTest.java             # Node IDs, registration and re-registration
    ├── ReplicationEngineTest.java         # Self-healing, scrubbing, rebalancing, quotas
    ├── ErasureCodingTest.java             # k+m storage, losing machines, shard rebuilds, corruption
    └── DfsCliTest.java                    # The `dfs` command end to end
```

---

## Getting Started

### Prerequisites

- **Java 21** or later
- **Apache Maven** 3.8+

### Build

```bash
mvn package
```

This runs the tests and builds `target/dfs.jar`, a single runnable jar.

### Run

Start each component in its own terminal:

**0. One-time setup:** create the cluster token (copy it to every machine) and your encryption key:
```bash
java -jar target/dfs.jar cluster-token --out ~/.config/dfs/cluster-token
java -jar target/dfs.jar init        # asks for a passphrase; prints your recovery key - keep it safe
export DFS_CLUSTER_TOKEN_FILE=~/.config/dfs/cluster-token
```

**1. Start the Coordinator (port 9000, metadata in `coordinator-data/`):**
```bash
java -jar target/dfs.jar coordinator
```

**2. Start Node Server(s):**
```bash
java -jar target/dfs.jar node --port 9101 --data-dir data/node1 --failure-domain test1
java -jar target/dfs.jar node --port 9102 --data-dir data/node2 --failure-domain test2
java -jar target/dfs.jar node --port 9103 --data-dir data/node3 --failure-domain test3
```

Copies are never placed twice in the same failure domain, which defaults to the machine's host name. On real hosts, leave it unset. When testing several Nodes on one machine, give each Node its own domain as above, or every file gets a single copy.

For nodes on other machines, add `--coordinator <host>:9000`. If clients should reach a node at a different address than the one it uses to connect to the Coordinator, add `--advertise-host`.

**Installing on your machines.** `scripts/package.sh` builds `target/dfs-<version>.tar.gz` (the program, a `dfs` command, systemd services and an installer). On a Linux machine with systemd: `sudo ./install.sh`, then `dfs join <invite>`. Make the invite on any machine already in the cluster with `dfs invite`: a passphrase-sealed file carrying the cluster token and coordinator addresses (never your data key), which expires after 7 days. **[docs/DEPLOYMENT.md](docs/DEPLOYMENT.md)** walks through a first cluster. `scripts/join-drill.sh` runs that path with real processes from the package.

**Several coordinators (automatic failover).** Run a coordinator on three (or five) machines. Each keeps a full copy of the catalog, kept identical by Raft (a from-scratch implementation in `raft/`). One is elected leader, and if it fails another takes over within about a second, without manual action. A majority must be up, so with three coordinators one can fail at any time:
```bash
# on each of host-a, host-b, host-c (with its own --advertise)
java -jar target/dfs.jar coordinator --cluster-token-file cluster.token \
  --coordinators host-a:9000,host-b:9000,host-c:9000 --advertise host-a:9000
```
Give nodes and clients the whole list, and they follow whichever coordinator leads: `--coordinator host-a:9000,host-b:9000,host-c:9000`. If a coordinator's disk is lost, start its replacement with an empty `--data-dir` and `--rejoin`. It is refilled from the others, and it holds back its vote until it has caught up, so it can't help elect a leader that is missing confirmed changes. Until then it doesn't count towards the majority: with three coordinators, don't let a second one go down while a replacement is catching up (normally a few seconds). If only a coordinator's `raft/` folder is lost and its catalog survives, it notices and behaves as if started with `--rejoin`. If a coordinator's disk fails while it is running, it shuts itself down rather than carry on with a catalog that might lag the others. `scripts/failover-drill.sh` runs three coordinators and three nodes locally and kills the leader with `kill -9` in the middle of an upload.

**Backing up folders.** `dfs backup <folder>` stores an encrypted snapshot of a folder. Only what changed since the last snapshot is read and uploaded, using content-defined chunking. Use `dfs snapshots`, `dfs ls`, `dfs restore`, `dfs forget --keep-daily 7 …`, `dfs gc` and `dfs check` to manage them. See **[docs/BACKUPS.md](docs/BACKUPS.md)** for how it works, scheduling with systemd, and recovering a destroyed machine. `scripts/backup-drill.sh` runs the whole cycle with real processes.

**3. Upload a file** (prints the file ID):
```bash
java -jar target/dfs.jar put path/to/file.txt
```

**4. Download a file:**
```bash
java -jar target/dfs.jar get <fileId> -o output/
```

**5. Check the cluster's health:**
```bash
java -jar target/dfs.jar status
```

Run `java -jar target/dfs.jar <command> --help` for all options.

---

## Running Tests

```bash
mvn test
```

The test suite includes:

- **TcpMessageReaderTest**: framing round trip, and rejection of oversized or malformed messages before any large allocation.
- **ChunkHashesTest**, **ChunkPlacementsTest**: hashing against a known test vector, and the binary encodings.
- **ChunkStoreTest**: content-addressed storage, deduplication, rejection of data that doesn't match its hash, and rejection of invalid hashes (path safety).
- **MetadataStoreTest**: files, chunk lists and nodes survive reopening the database; a file can be committed only once.
- **PlacementTest**: never two copies in one failure domain, emptiest nodes first, `DOWN` nodes skipped, and a warning when there are too few domains.
- **SafeFileNameTest**: a file name sent by the server can't make the client write outside the output directory.
- **FileMetadataTest**: chunk count calculation, including empty files.
- **UploadDownloadRoundTripTest**: round trips for a 120 KB file split into many chunks and a 50 MiB file; a download after two of three Nodes are stopped; a clear error with no Nodes.
- **ContentAddressingTest**: identical data is stored once; corrupted copies are detected and a good copy is used; files survive a Coordinator restart (state rebuilt from SQLite plus node reports); empty files round trip.
- **NodeLifecycleTest**: Node IDs survive restarts, Nodes register their real port and failure domain, and Nodes come back `UP` after a Coordinator restart.
- **CommitTest**: commits are refused while any chunk is unheld; reports from a stale registration are rejected.
- **ReplicationEngineTest**:
  - a lost host's copies are recreated, including after two hosts are lost one after another
  - a new host receives copies that couldn't be placed before
  - a corrupt copy found by scrubbing is replaced
  - per-file copy counts are respected
  - a brief outage within the grace period triggers no repairs
  - repairs never put two copies on one machine
  - a returning host's surplus copies are removed
  - a new empty host takes over data until storage is balanced
  - a Node at its quota refuses data
- **ReedSolomonTest**:
  - the field reduces by 0x11D, and 2 generates every non-zero element
  - inverses and distributivity
  - a hand-computed 2+1 parity vector
  - every possible loss of up to m shards for 4+2 and 6+3
  - random losses for 10+4
  - too many losses is an error, never wrong data
- **ErasureCodingTest**:
  - one shard per machine, at 1.5× storage
  - a file is readable with 2 machines down
  - lost shards are rebuilt on spare machines, proven by then losing two more originals and still reading the file
  - corrupt shards are caught and decoded around
  - too few machines is a clear error
  - stripes survive a Coordinator restart
  - `dfs put --erasure` works
- **SurplusRemovalTest**: extra copies are removed from a duplicated domain first, otherwise from the fullest Node, and never while any holder is down.
- **DfsCliTest**: `dfs put`, `dfs get` and `dfs status` end to end, and non-zero exit codes on bad input.

Key behaviours are **mutation-checked**: each was deliberately broken to confirm a test fails. For example, disabling repairs, the grace period, surplus-removal safety, rebalancing, quotas or failure-domain rules each makes the suite fail.

---

## Configuration

Every setting can be passed as a flag or as an environment variable. A flag wins over an environment variable, which wins over the default.

| Setting | Flag | Environment variable | Default |
|---|---|---|---|
| Coordinator listen port | `coordinator --port` | `DFS_PORT` | `9000` |
| Coordinator data directory | `coordinator --data-dir` | `DFS_DATA_DIR` | `coordinator-data` |
| Default copies per file | `coordinator --replication-factor` | `DFS_REPLICATION_FACTOR` | `3` |
| Grace period before a down host is lost | `coordinator --lost-after-minutes` | `DFS_LOST_AFTER_MINUTES` | `10` |
| Catalog backup interval | `coordinator --catalog-interval-seconds` | `DFS_CATALOG_INTERVAL_SECONDS` | `60` |
| Restore the catalog from the cluster | `coordinator --recover-catalog` | | off |
| Node listen port | `node --port` | `DFS_PORT` | `9100` |
| Node data directory | `node --data-dir` | `DFS_DATA_DIR` | `node-data` |
| Coordinator address(es), comma-separated | `--coordinator` (node, put, get, status) | `DFS_COORDINATOR` | `localhost:9000` |
| Every coordinator in the group | `coordinator --coordinators` | `DFS_COORDINATORS` | (one coordinator) |
| This coordinator's address in that list | `coordinator --advertise` | `DFS_ADVERTISE` | |
| Replacing a coordinator whose data was lost | `coordinator --rejoin` | | off |
| Garbage collection grace period | `coordinator --gc-grace-seconds` | `DFS_GC_GRACE_SECONDS` | `21600` (6 h) |
| Settings file (any `DFS_*` above) | | `DFS_CONFIG_FILE` | `~/.config/dfs/dfs.env`, then `/etc/dfs/dfs.env` |
| Address clients use to reach a node | `node --advertise-host` | `DFS_ADVERTISE_HOST` | the address the node connects from |
| Failure domain | `node --failure-domain` | `DFS_FAILURE_DOMAIN` | the machine's host name |
| Storage quota | `node --quota-gb` | `DFS_QUOTA_GB` | `0` (the whole disk) |
| Hours between integrity scans | `node --scrub-interval-hours` | `DFS_SCRUB_INTERVAL_HOURS` | `6` (`0` disables) |
| Upload chunk size | `put --chunk-size-kib` | `DFS_CHUNK_SIZE_KIB` | `4096` (4 MiB) |
| Copies of an uploaded file | `put --copies` | | the cluster default |
| Cluster token | `--cluster-token-file` (all commands) | `DFS_CLUSTER_TOKEN_FILE` | none: servers refuse to start |
| Run a server without authentication | `--insecure-no-auth` (coordinator, node) | | off |
| Encryption key file | `--key-file` (init, put, get) | `DFS_KEY_FILE` | `~/.config/dfs/key` |
| Passphrase | `--passphrase-file` (init, put, get) | `DFS_PASSPHRASE_FILE`, or `DFS_PASSPHRASE` | asked in the terminal |
| Upload without encryption | `put --no-encryption` | | off |
| Download a file stored without encryption | `get --allow-unencrypted` | | off |
| Erasure coding instead of copies | `put --erasure K+M` | | off |

Fixed limits:

| Limit | Value |
|---|---|
| Heartbeat interval / timeout / sweep | 5 s / 15 s / 5 s |
| Replication engine cycle / task timeout | 5 s / 60 s |
| Rebalancing threshold | 10 percentage points |
| Scrub read rate | 20 MiB/s |
| Maximum message header | 64 KiB |
| Maximum message body (and so chunk size) | 16 MiB |

---

## Limitations & Future Work

### Current Limitations

- **Coordinator membership is fixed** — The coordinators are listed when they start. To add or remove one, restart them all with the new list; there are no online membership changes yet. A majority must be up. If every coordinator is lost, the catalog can still be restored from its backup in the cluster (`--recover-catalog`), minus files committed after the last backup (60 s by default).
- **A cut-off leader may answer briefly** — A leader cut off from the others steps down within about a second (check quorum). Until then it can answer lookups from its own, possibly slightly stale, catalog. It can't commit anything.
- **Message sizes are visible on the network** — Contents are encrypted, but someone watching can see how big messages are and when they are sent. For machines on other networks (e.g. an off-site host), you still need a way to reach them, such as port forwarding or your own VPN.
- **Planning scales with the number of chunks** — Each repair cycle re-examines every chunk and stripe. That's fine for a home cluster, but it will need an incremental index at around a million chunks.
- **Clients are trusted** — The Coordinator doesn't check that an erasure-coded stripe really encodes its chunk. Any client holding the cluster token can commit, so a buggy client could commit a stripe that can't be decoded. Downloads would still never return wrong data (every decoded chunk is verified), but rebuilds of that stripe would keep failing.
- **Extra shard copies aren't cleaned up** — If a lost machine returns after its shards were rebuilt elsewhere, both copies are kept. That costs storage, not safety.
- **Snapshots are limited to 300,000 chunks** — About 300 GB at the 1 MiB average chunk size. Back up larger trees as several folders.
- **Sequential chunk downloads** — Chunks are downloaded one at a time rather than in parallel across replicas.

### Roadmap

This project is being developed into a self-hosted, encrypted, decentralised backup and storage system. See [docs/ROADMAP.md](docs/ROADMAP.md) for the phases and their status.

---

## Technology Stack

- **Java 21** — Platform and language
- **TCP Sockets** (`java.net`) — Transport layer communication
- **Gson 2.11** — JSON serialisation/deserialisation
- **picocli 4.7** — Command-line interface
- **javax.crypto** — AES-256-GCM and HMAC-SHA256; HKDF implemented per RFC 5869
- **Bouncy Castle 1.78** — Argon2id passphrase hashing
- **Apache Maven** — Build and dependency management
- **JUnit 5** — Unit and integration testing

---

## Author

**Leo Baldwin**
BSc Software Engineering, Anglia Ruskin University  
Module: MOD002691 — Final Project (2025/26)
