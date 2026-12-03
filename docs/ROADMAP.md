# Roadmap

Where this project is going: from a final-year university prototype to a **self-hosted, encrypted, decentralised backup and storage system** that spreads itself across the hosts connected to it.

**The core promise:** if any host is lost, both the data and the system itself can be recovered from the hosts that remain.

The dissertation version is preserved at the tag [`v1.0-dissertation`](https://github.com/Leo-Baldwin/distributed-file-storage-system/tree/v1.0-dissertation).

## Design principles

- **Self-hosted.** It runs on hardware you own. No cloud provider is required, and every host is a peer you control.
- **Encrypted.** Hosts only ever store ciphertext, so a stolen disk or host reveals nothing.
- **Decentralised.** No single host is critical. Copies are restored automatically, and the coordinator's own metadata is replicated across the cluster.
- **Organic.** The cluster continuously monitors itself, then repairs, rebalances and redistributes data as hosts join, leave or fail.
- **Built in the open.** Each phase is its own pull request, with tests added for each new behaviour.

## Status

| Phase | Theme | Status |
|---|---|---|
| 0 | Housekeeping: CI, tags | ✅ Done |
| 1 | Hardening: limits, path safety, configuration, `dfs` CLI | ✅ Done |
| 2 | Chunks named by hash, persistent metadata, placement | ✅ Done |
| 3 | Replication engine and erasure coding | ✅ Done |
| 4 | Encryption and access control | ✅ Done |
| 5 | Decentralised coordinator (recovery, then Raft) | ✅ Manual recovery (with Phase 4); automatic failover on a from-scratch Raft |
| 6 | Backup workflow | ✅ Snapshots with content-defined chunking, restore, retention, garbage collection, check, systemd units ([guide](BACKUPS.md)) |
| 7 | Deployment and joining new hosts | ✅ Built-in encryption of every connection (forward secrecy), `dfs invite`/`join`, packaged download with installer and systemd units ([guide](DEPLOYMENT.md)). Not yet run on Linux hardware |
| 8 | Dashboard and demo | ✅ `dfs dashboard`: a read-only web page on the machine you look from (loopback only), following the leader through failovers; `scripts/demo.sh` unplugs the leader and a storage node and restores every file. The demo video is yet to be recorded |
| 9 | Optional: distributed processing, S3 API | Optional |

---

## Phase 2: Chunks named by hash, persistent metadata, placement
- **Chunk address = SHA-256 of the stored bytes.** Use the layout `chunks/ab/cd/<hash>`. Nodes verify the hash on upload, and identical chunks are stored only once, so repeat uploads of unchanged data cost no extra storage.
- **Durable writes:** each chunk is forced to disk before it's acknowledged, and a damaged existing copy is detected and rewritten.
- **Persistent metadata in SQLite:** files, each committed file's ordered chunk hashes, and known nodes.
- **Chunk locations come from the nodes, not the database:** nodes report their full inventory on registering, then each new chunk as it arrives. The Coordinator rebuilds this index in memory, so it can never go stale on disk. Registration sessions ensure a node always re-sends its inventory if its registration is replaced.
- **Placement:** never two copies in the same failure domain (host); the node with the most free space in each domain; fewer copies, with a warning, when there aren't enough domains.
- **Commit check:** a file only becomes downloadable once every chunk is held by at least one node.
- **End-to-end integrity:** clients verify every downloaded chunk against its hash and fall back to another copy if one is corrupt.
- *Moved to Phase 6:* snapshots, which arrive together with the `dfs backup` command that creates them.

## Phase 3: The replication engine
This builds on the dissertation's replication: writes go to several copies, heartbeats monitor health, and reads fail over. It adds what that version lacked: restoring copies, balancing, and per-path policy.
- **Repair loop:** continuously finds chunks with fewer healthy copies than their target and has nodes copy them to each other directly (`REPLICATE_CHUNK`), so file data never passes through the coordinator.
  - Repairs are prioritised: chunks closest to being lost are repaired first.
  - Repairs are rate-limited so they don't saturate the network.
- **Host loss:** hosts that stay down past a grace period are marked as lost and their copies are recreated elsewhere. A host that comes back has its surplus copies cleaned up.
- **Rebalancing:** when a host joins or the cluster is unevenly filled, chunks gradually move towards balanced usage. The safety rule is copy first, delete after, so the copy count never drops.
- **Per-file replication policy** (`dfs put --copies N`), with a cluster-wide default. This becomes per-path policy once paths exist (Phase 6).
- **Node quotas** (`dfs node --quota-gb`), so the cluster never fills a disk used for other things.
- **Scrubbing:** nodes regularly re-hash stored chunks in the background. Corrupt copies are reported, deleted and repaired from a healthy copy.
- **Visibility:** `dfs status` shows healthy, under-replicated and lost chunk counts and repair progress.
- **Erasure coding (Reed–Solomon):**
  - An alternative redundancy policy per path, for example `rs(6,3)`: data is split into 6 pieces plus 3 parity pieces, spread across 9 hosts.
  - Any 3 hosts can be lost and the data recovered, at 1.5× the storage instead of 3–4× for full copies.
  - The repair loop rebuilds a missing piece from any 6 survivors.
  - The Galois-field arithmetic is implemented in-house and tested against known vectors.
  - Placement keeps every piece of a stripe on a different host.

## Phase 4: Encryption and access control
- **Keys:** a passphrase goes through Argon2id to make a master key, and HKDF derives separate keys from it. Recovery phrase.
- **Chunk encryption:** AES-256-GCM with a deterministic nonce, so deduplication still works. Hosts only ever see ciphertext.
- **Encrypted manifests, snapshots and file names.**
- **Metadata copies in the cluster:** after each snapshot, the metadata is encrypted and stored in the cluster as ordinary replicated chunks, and the root hash is recorded on every node. With just the key, the full catalogue can be rebuilt from any surviving hosts.
- **Machine authentication:** a cluster token or mutual TLS. Unauthenticated peers can't read, write or delete anything.

## Phase 5: Decentralised: no single host is critical
- **Step 1, manual recovery:** `dfs recover` on any surviving host starts a new coordinator. It loads the latest encrypted metadata copy, then rebuilds chunk locations from the nodes' inventories.
- **Step 2, automatic failover (done):**
  - The coordinator runs on 3 or 5 hosts, with its metadata replicated by **Raft** (leader election plus a replicated log), written from scratch in `raft/` and tested in a deterministic chaos simulator.
  - Clients and nodes follow whichever host is currently the leader.
  - Losing any minority of hosts, including the leader, needs no manual action. A real-process drill kills the leader during an upload (`scripts/failover-drill.sh`).
  - Not yet: online membership changes (adding or removing coordinators without a restart).

## Phase 6: The backup workflow
- **Snapshots:** a backup of a folder is a snapshot made of a timestamp, the source host, and the folder's paths, each mapped to a manifest (size, mode, modified time, ordered chunk hashes).
- **Commands:**
  - `dfs backup <dir>` (only changed chunks are uploaded)
  - `dfs snapshots`
  - `dfs ls`
  - `dfs restore`
  - `dfs forget --keep-daily 7 --keep-weekly 4 --keep-monthly 6`
  - `dfs gc`
  - `dfs check`
- Not yet: downloads using several copies in parallel, for large files (moved to later).
- Scheduled backups through systemd timers.
- **Whole-host recovery guide:** if a machine is destroyed, install `dfs`, join the cluster with the key, and restore its last snapshot.

## Phase 7: Deployment and joining
- systemd units for real Linux hosts. Every connection encrypted with forward secrecy, built in (instead of Tailscale or WireGuard, to avoid relying on outside companies or software).
- **Join from a USB stick:**
  - a self-contained build per platform
  - `dfs invite` prints a single-use code
  - `dfs join <code>` asks for a role (storage, backup source, coordinator candidate) and installs a service that starts on boot
  - no permanent secrets on the stick

## Phase 8: Dashboard and demo
- A read-only web dashboard, showing:
  - hosts and their roles
  - copy health and repairs
  - storage use
  - snapshots
- **Demo:** unplug a host, including the coordinator leader, and watch failover and self-healing keep every file readable.
- **Built:** the dashboard runs on the machine you look from (`dfs dashboard`), not on a coordinator. It
  reads the cluster over the usual encrypted connections, so no coordinator opens anything new to the
  network, and it keeps working when the leader it was reading from dies. It is served on 127.0.0.1 only,
  refuses requests addressed to any other name (DNS rebinding), and needs a random key from the address
  it prints. While a new leader's nodes reconnect it keeps the previous figures rather than raising
  false alarms. `scripts/demo.sh` is the demo.

## Phase 9: Optional extensions
- **Distributed processing:** hosts report CPU, RAM and GPU, and a small job runner spreads work across them. For AI workloads, integrate existing tools such as llama.cpp RPC or exo.
- **S3-compatible API,** so self-hosted apps can keep their data in the cluster.
