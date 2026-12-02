# Backups

`dfs backup` turns a folder into a **snapshot**: a dated, encrypted record of every file, folder
and link in it, with permissions and modification times. Snapshots are cheap. Only what changed
since the folder's previous snapshot is read and uploaded; everything else is referred to.

> This system backs up the folders you point it at on machines in your cluster (for example a
> Linux server's projects or a PC's working data). It is not a backup of your Mac, iCloud or
> Photos.

## How it works

- **Content-defined chunking.** Files are cut where their content says to (a rolling fingerprint;
  FastCDC), 256 KiB to 4 MiB, about 1 MiB on average. Inserting or deleting a few bytes only
  changes the chunk or two around the edit, so the rest of a large file still de-duplicates. The
  cut points depend on your key, so chunk sizes don't reveal which well-known files you store.
- **Encrypted on your machine.** Chunks, the snapshot's manifest (every path, size, time and
  permission) and its label (host and folder) are encrypted with your data key before they leave.
  Storage hosts and coordinators can't read any of it. Backups are always encrypted.
- **Only new chunks are uploaded.** The client asks the coordinator which chunks the cluster
  already holds. Files whose size and modification time match the previous snapshot aren't even
  read again.
- **Checked on the way back.** A restore checks the snapshot's authentication tag (so a tampered
  record is refused), verifies every chunk by its hash, decrypts it, writes only inside the target
  folder, and checks each file's size.

## Commands

```bash
dfs backup ~/projects                    # prints the snapshot ID
dfs snapshots                            # list: ID, time, host, chunks, folder
dfs ls latest                            # what a snapshot contains (or: dfs ls 3fa2c1 src/)
dfs restore latest --target ~/restored   # everything, into a new or empty folder
dfs restore 3fa2c1 --target /tmp/one --path src/main.rs
dfs forget --keep-daily 7 --keep-weekly 4 --keep-monthly 6 [--dry-run]
dfs gc [--dry-run]                       # free the space forgotten snapshots used
dfs check [--read-data latest]           # is everything readable? (--read-data reads it all back)
```

`dfs backup` exits with code 3 if some files or folders couldn't be read: the snapshot exists, but
those items are not in it (they're listed as it runs). The systemd unit treats that as a failure, so
it shows up in `systemctl status`.

Snapshots are named by their ID, any unique prefix of at least 4 characters, or `latest`. The
client options (`--coordinator`, `--cluster-token-file`, `--key-file`, `--passphrase-file`) are
the same as for `put`/`get`, and can come from `DFS_*` environment variables.

## Keeping and freeing space

`dfs forget` applies keep rules to each **series** (one host's one folder) separately, using the
snapshots your key can read. A snapshot is kept if any rule keeps it: `--keep-last N`, or the
newest snapshot in each of the last N days, ISO weeks, months or years that have one. Without
rules or IDs it does nothing, and a policy that keeps nothing is refused.

Forgetting is permanent: a forgotten snapshot never comes back, even when an older catalog backup
that still lists it is merged during recovery. Forgetting only removes the record. **`dfs gc`** then frees chunks that nothing needs: no
committed file, no snapshot, and no catalog backup a node still points to. It is built to be safe
to run at any time:

- It only considers chunks the coordinator has known about for longer than the **grace period**
  (6 hours by default; `coordinator --gc-grace-seconds`), so uploads in progress are never
  touched. Abandoned uploads are reclaimed after that.
- Each node also refuses to delete a chunk written or re-uploaded within the grace period.
- A chunk a backup was just told is "already stored" can't be collected for a grace period.
- Chunks being deleted count as missing for commits until the delete is done, and a delete not
  delivered within its lifetime (e.g. the node was offline) is dropped, never run late.
- It refuses to run until every node has reported in, while a catalog backup reported by a node
  hasn't been merged yet, and for one grace period after a coordinator becomes leader. Exit code 3
  means "declined for now".
- A commit claims its chunks before checking them, under the same lock garbage collection uses to
  pick and doom chunks, and a backup re-checks every chunk it needs just before committing
  (re-uploading anything that has gone), so even a backup that takes longer than the grace period
  is safe.

## Scheduled backups (Linux, systemd)

`deploy/systemd/` has units for a daily backup of a folder (followed by `forget` with
7 daily / 4 weekly / 6 monthly) and a weekly `gc`. Install with the download's `install.sh` (see [DEPLOYMENT.md](DEPLOYMENT.md)) and put the settings
in `/etc/dfs/dfs.env` (`dfs join --role client` writes the first two lines):

```bash
DFS_COORDINATOR=host-a:9000,host-b:9000,host-c:9000
DFS_CLUSTER_TOKEN_FILE=/etc/dfs/cluster.token
DFS_KEY_FILE=/etc/dfs/key
DFS_PASSPHRASE_FILE=/etc/dfs/passphrase    # chmod 600
```

```bash
sudo cp deploy/systemd/dfs-* /etc/systemd/system/
sudo systemctl enable --now "dfs-backup@$(systemd-escape --path /home/leo/projects).timer"
sudo systemctl enable --now dfs-gc.timer
```

(These units are written for a Linux host. They haven't been run in this repo's tests, which run
on macOS. Check `systemctl status` and `journalctl -u 'dfs-backup@*'` after the first run.)

## Recovering a machine that was destroyed

What you need: the **key file and its passphrase**, or the **recovery key** that `dfs init`
printed, plus the **cluster token** and a coordinator's address. Nothing else from the old
machine.

1. Install Java 21 and copy `dfs.jar` to the new machine.
2. Copy the cluster token to it (from any other machine in the cluster).
3. Restore your key: copy the key file, or recreate it from the recovery key (`dfs init --help`).
4. Find the machine's snapshots: `dfs snapshots` (they're listed by host and folder).
5. Restore each folder: `dfs restore <id> --target /home/leo/projects`.
6. Re-enable its backup timers. The first backup after a restore reads every file once, then
   it's incremental again.

To rehearse this without risk, restore into a scratch folder and compare, or use
`dfs check --read-data latest`, which reads every chunk of a snapshot back without writing
anything.

## Limits

- One snapshot can refer to at most 300,000 distinct chunks (about 300 GB at the 1 MiB average).
  Back up larger trees as several folders.
- Only regular files, folders and symbolic links are backed up. Sockets, devices and other special
  files are skipped with a message. Ownership (user/group) isn't recorded; permissions and
  modification times are.
- `dfs gc` deletes nothing that is protected by the rules above, so space from a just-forgotten
  snapshot comes back after the grace period, not immediately.
