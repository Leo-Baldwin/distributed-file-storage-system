# Deploying dfs on your machines

This guide sets up a cluster on Linux machines you own (any distribution with systemd: Debian,
Ubuntu, Raspberry Pi OS, Fedora...). Your laptop or desktop can be a client that backs up and
restores; it doesn't have to store anything.

> The install script and systemd units are written for Linux and haven't been run by this repo's
> automated tests (which run on macOS). Everything else they rely on (invites, joining, encrypted
> connections, the settings files) is tested. Check `systemctl status` after each step the first
> time.

## What runs where

- **Coordinators (3 or 5):** keep the catalog, elect a leader, plan repairs. Light: a Raspberry Pi
  is plenty. A majority must be up, so with 3, any 1 can be down.
- **Storage nodes (any number):** hold the encrypted chunks. Give each machine one node, with
  `--failure-domain` set to the machine, so copies land on different machines.
- **Clients:** any machine you back up from or restore to. Only clients hold your **data key**.

A typical home setup is three small servers, each running a coordinator and a node, plus an
off-site machine (a relative's or a friend's) running just a node.

## Secrets: what to keep safe

| Secret | Where it lives | If it's lost |
|---|---|---|
| **Data key** (key file + passphrase, or the recovery key) | Clients only | Your data can't be read by anyone, you included. Keep the recovery key offline. |
| **Cluster token** | Every machine (`/etc/dfs/cluster.token`) | Make a new one and redistribute it; data is unaffected |
| **Coordinator key** | Coordinator machines only (`/etc/dfs/coordinator.key`) | Make a new one and restart the coordinators |
| **Invite files** | A USB stick, briefly | Treat a lost invite as a lost cluster token (see below) |

**What each secret allows.** The **cluster token** makes a machine a member. A member can store and
fetch (encrypted) chunks, add files and snapshots, report what it holds, and ask for garbage
collection, which only ever frees data nothing needs. It can't read anything (that needs the data
key), it can't forget your snapshots (that needs proof of the data key that made them), and it can't
alter the catalog's replicated log (that needs the **coordinator key**). A machine that holds the
token could still misbehave as a member, for example by deleting its own copies, which repair then
recreates elsewhere, so give the token only to machines you trust to that extent.

**Invites** carry the cluster token, sealed with a passphrase of at least 12 characters (only from
the prompt, a passphrase file, or `DFS_INVITE_PASSPHRASE`, never your data-key passphrase). An
invite's expiry stops `dfs join` from accepting it later, but it can't stop someone who copied the
file from trying passphrases offline. If an invite is lost, make a new cluster token and redistribute
it.

The network between machines needs no extra protection: every connection is encrypted and
authenticated, and each one uses fresh keys (forward secrecy).

## 1. Install (on every Linux machine)

Install Java 21 or newer (`sudo apt install openjdk-21-jre-headless`), copy the download
(`dfs-<version>.tar.gz`, built with `scripts/package.sh`) and:

```bash
tar xzf dfs-*.tar.gz && cd dfs-*/
sudo ./install.sh
```

This puts the program in `/opt/dfs` and `dfs` on the PATH, and creates `/etc/dfs` (settings),
`/var/lib/dfs` (data), a `dfs` system user that the services run as, and the systemd units. It
starts nothing.

## 2. Start the first cluster

On **one** machine, make the cluster token and the coordinator key:

```bash
sudo dfs cluster-token --out /etc/dfs/cluster.token
sudo dfs cluster-token --out /etc/dfs/coordinator.key
sudo chown dfs /etc/dfs/cluster.token /etc/dfs/coordinator.key
```

Copy both to the other coordinator machines (same paths, same owner). The coordinator key goes on
coordinators only. On **each coordinator**, write `/etc/dfs/coordinator.env` (its own address on the
`DFS_ADVERTISE` line):

```bash
DFS_DATA_DIR=/var/lib/dfs/coordinator
DFS_CLUSTER_TOKEN_FILE=/etc/dfs/cluster.token
DFS_COORDINATOR_KEY_FILE=/etc/dfs/coordinator.key
DFS_COORDINATORS=host-a:9000,host-b:9000,host-c:9000
DFS_ADVERTISE=host-a:9000
```

and start it: `sudo systemctl enable --now dfs-coordinator`. Once a majority is running, one
becomes leader within a second or two (`journalctl -u dfs-coordinator` says "now the leader").

## 3. Add storage nodes and clients

On a machine that's already set up (a coordinator), make an invite. It asks for a passphrase, which
you'll type on the new machine:

```bash
sudo dfs invite --cluster-token-file /etc/dfs/cluster.token \
  --coordinator host-a:9000,host-b:9000,host-c:9000 --out /media/usb/invite.dfs
```

On the new machine (after step 1):

```bash
sudo dfs join /media/usb/invite.dfs --role node --failure-domain "$(hostname)" --install-service
```

That checks the cluster is reachable, writes `/etc/dfs/cluster.token` (or keeps the identical one a
coordinator on the same machine already has), `/etc/dfs/dfs.env` and `/etc/dfs/node.env` (data in
`/var/lib/dfs/node`), then installs and starts the node service. If anything fails partway, what it
wrote is removed, so you can simply run it again. `dfs status` shows the new node. Use the same invite for every new machine until it expires.

For a **client** (a machine you back up from), join with `--role client`. Without root, settings
go to `~/.config/dfs/`, and the `dfs` command reads them from there automatically. Then copy your
key file to it (or recreate it from the recovery key), and see [BACKUPS.md](BACKUPS.md).

## Network

| Port | Who listens | Who connects |
|---|---|---|
| 9000 | coordinators | everyone |
| 9100 | storage nodes | clients and other nodes |

Open these between your machines only. Everything sent is encrypted; only message sizes and
timing are visible to someone watching the network. A machine on another network (an off-site
node) must be able to reach the coordinators, and they its node port: forward the ports on the routers, or use a
VPN you run yourself. The traffic is encrypted either way.

## Day to day

- `dfs status`: machines, copies, repairs, and catalog backup warnings.
- `dfs dashboard`: the same as a live web page, on the machine you run it on (it needs the cluster
  token, so run it on a machine that joined). Open the address it prints
  (`http://127.0.0.1:9800/?key=…`; the key changes each run). To watch from a machine that hasn't
  joined, run `dfs dashboard` on host-a, forward the port with `ssh -L 9800:127.0.0.1:9800 host-a`,
  and open the printed address on your machine.
- `dfs check`: every file and snapshot readable? (non-zero exit if not)
- Logs: `journalctl -u dfs-node`, `journalctl -u dfs-coordinator`.
- A machine that goes down is waited for (10 minutes by default), then its copies are recreated
  elsewhere. Bringing it back is just starting it again.

## Upgrading

Stop the services everywhere, install the new download on every machine (`sudo ./install.sh`), and
start them again: coordinators first, then nodes. Mixed versions aren't supported (the connection
handshake can change between versions). Data and settings are kept.

## Replacing a machine

- **A node** whose disk died: join the new machine with an invite. The lost copies are recreated
  elsewhere automatically.
- **A coordinator** whose disk died: install, put back its `coordinator.env`, the cluster token and the coordinator key,
  add `DFS_REJOIN=true` to `coordinator.env`, and start the service. It is refilled from the other
  coordinators, and doesn't vote until it has caught up. The line is harmless afterwards (it's
  ignored once the coordinator has its data back), but you can remove it.
- **Every coordinator lost:** start new ones with `--recover-catalog`; the catalog is rebuilt from
  the encrypted backup the nodes hold.
- **A client destroyed:** see "Recovering a machine that was destroyed" in [BACKUPS.md](BACKUPS.md).
