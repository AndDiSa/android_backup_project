# android-backup-project

The android backup project provides a set of scripts and tools to
backup and/or restore applications installed on Android devices.

This is **not** adb backup which didn't work for my requirements as
* it doesn't backup applications if those are requesting not to be backed up
* it does not support restoring to different devices quite well
* Google warns that it might be discontinued in future versions of Android
 

## Motivation

I never was really happy about the possibilities to backup / restore Android
devices. Especially when you are developing with (different) Android devices,
you wish you were able to transfer "configurations" from one device to a
different one. Or you would like to revert to an older version of an app or
...

The same is valid when you change your "main" device. The Google mechanism
to set up a new device from another one or from a backup works quite well,
but has almost the same deficits as adb backup: it doesn't restore all of
your apps and data.

Also TWRP or other custom recovery implementation do not really help to get
out of this situation. It's fine for creating a backup and restoring it
later on the same device but there is no support for switching devices.
In addition Android often changes architecture so that TWRP support for a
specific device is not guaranteed and at the time of writing there is not
even TWRP support for Android 10 yet.

There is another very interesting project related to backup and migration
on XDA (https://forum.xda-developers.com/android/apps-games/app-migrate-custom-rom-migration-tool-t3862763).
Unfortunately it relays on TWRP, too, and has still some issues to be solved.

Last but not least there is Titanium Backup which is available for a very
long time now. It works quite well but the free version is very limited in
functionality and provides only the possibility to store the backup on the
device itself which is a kind of contradiction for a backup.

Some time ago I started already a similar project (https://github.com/AndDiSa/ART)
to manage backup and restore of Android devices remotely. Unfortunately it
never finished and due to architectural changes of Android it would need
a complete workover so that I decided to start over from scratch :-)


## Precondition

* adb installed and in execution path
* Ubuntu Linux (other should work, too)
* package ``pv`` installed: ```sudo apt install -y pv```


## Usage
Theses scripts kind of do that TiBackup is doing, but controlling the
backup- and restore process remotely.

### backup_apps.sh

`./backup_apps.sh [--system-apps] [--external-data] [--user <ID|Name>]`

This script creates a backup of all user (and optionally system) applications and their data:
* APKs (`app_<pkg>.tar.gz`, excluding compiled `oat/` and extracted `lib/` regenerated on install)
* Credential-Encrypted app data (`data_<pkg>.tar.gz` from `/data/data/<pkg>` or `/data/user/<id>/<pkg>`)
* Device-Encrypted app data (`data_de_<pkg>.tar.gz` from `/data/user_de/<id>/<pkg>`, when non-empty)
* External app data (`extdata_<pkg>.tar.gz` from `/sdcard/Android/data/<pkg>`, when `--external-data` is passed)
* Installer attribution (`installers.txt`) and granted runtime permissions (`permissions.txt`)

Compiled ART/OAT artifacts (`*/oat`, `*.odex`, `*.vdex`, `*.art`) and caches (`cache/`, `code_cache/`, `app_pccache*`, WebView caches) are automatically excluded on **both backup and restore** to prevent cross-version crashes (such as CompactDex mismatches when migrating from Android 13 to Android 15+).

The backup files will be stored in a newly created directory named by the device, date, and build ID.

If `--user` is specified, it will backup apps from the given user profile (e.g. a Work Profile).
You can find user IDs and names by running `adb shell pm list users`.
Common values are `0` (Main User) or `Island` (if using the Island app for work profiles).


### restore_apps.sh

`./restore_apps.sh <directory_name> [--user <ID|Name>] [--rate-limit <rate>|--no-rate-limit] [apps...]`

This script restores the apps, CE/DE data, optional external app data (`extdata_*.tar.gz`, if present), installer attribution, and runtime permissions (`permissions.txt`, if present) from a previous backup created by `backup_apps.sh` in `<directory_name>`. By default **all** the apps and data found in the given directory will be restored, or you can specify one or more `app_*.tar.gz` archives to restore selectively. Single-app failures are logged without aborting the rest of the batch, and version downgrades are permitted (`-d`).

The `--user` flag allows restoring into a specific user profile. If not provided,
the script will try to use the user ID/name saved in the backup metadata,
defaulting to User 0 if no metadata is found.

**Important**

Keep in mind that restoring all apps may cause issues as some have unique
IDs that end up causing problems if you use the same unique ID on different
devices.

You also may want to consider only restoring apps that are missing from
google play or apps that sadly decide to prevent backups of their (i.e. your)
data.


### restore_splitted_apps.sh

./restore_splitted_apps.sh <directory_name> [--user <ID|Name>] [apps...]

This script works like restore_apps.sh but uses a different installation method.
Restoring with pm install / pm install-multiple sometimes leads to a hanging
process (especially when there is a multi-apk application ist to be restored).
In those cases the whole restoring is blocked and you can only kill the process
so that restoring fails.

This script uses a transaction based installation method for restoring. It also
supports the `--user` flag for Work Profile restoration and optional `[apps...]`
arguments to restore specific applications.

Example (single app): `./restore_splitted_apps.sh sargo_backup --user Island app_com.example.tar.gz`


### full-backup.sh

./full-backup.sh [--data-backup][--no-data-backup][--media-backup][--no-media-backup][--image-backup][--no-image-backup] [--graceful|--stop-runtime|--no-graceful] [--rate-limit <rate>|--no-rate-limit]

This script does a full backup of (different parts of) the /data partition. There
are several options to control the behaviour.

--data-backup will backup /data without /data/media and /data/mediadrm

--media-backup will backup /data/media and data/mediadrm

--image-backup will backup the whole partition which is mounted as /data as a 1:1 copy

--graceful will not stop the Android framework but instead force-stop all apps.
This is the **default** for file-level backups (tar) to avoid issues with FBE encryption
keys being dropped on modern Android devices.

--stop-runtime (or --no-graceful) stops the Android framework (`stop`/`start`) during
the backup. This is automatically used by default when `--image-backup` is requested
(unless `--graceful` is explicitly passed).

--rate-limit <rate> (e.g. `40m`, `50m`, or `0`/`unlimited`) limits the stream speed.
Backups default to unlimited rate.

As it cannot be guaranteed that during the backup process there will be no single modification
on the /data partition it's quite common to get a checksum validation failure after the
backup is finished.


### Important Note on Encryption (FBE) and System Modules

Modern Android devices use **File-Based Encryption (FBE)** and modular APEX components. This has significant 
implications for backups and restores:

1. **Partition Backups (`--image-backup`)**: These are raw block-level copies 
   (ciphertext). Because encryption keys are tied to the device's hardware (TEE/SE), 
   a partition image of `/data` is **not portable** and can only be restored to the 
   exact same device.
2. **Framework Stop (Android 14/16+)**: Stopping the Android runtime (`stop`) can 
   trigger `vold`/the kernel to purge Credential Encrypted (CE) keys from memory. 
   If this happens, file-level backups and restores (`tar` of `/data` and `/data/media`) 
   will fail because encrypted directories become inaccessible. Therefore, `--graceful` 
   is now the default for file-level operations in both `full-backup.sh` and `full-restore.sh` 
   to keep the framework running while force-stopping apps so encryption keys remain available. 
   Use `--stop-runtime` (or `--no-graceful`) only when you explicitly want to shut down the runtime.
3. **Excluded Directories**: File-level `/data` tar backups and restores automatically exclude 
   critical device-bound security, lockscreen/synthetic password keys across all profiles, 
   and dynamic APEX module directories to prevent bootloops and authentication lockouts:
   - Hardware keys & FBE: `/data/unencrypted`, `/data/misc/vold`, `/data/misc/keystore`
   - Lockscreen credentials across all users: `*/spblob*`, `*gatekeeper*`
   - APEX modules & staging: `/data/apex`, `/data/misc/apexdata`, `/data/app-staging`, `/data/rollback*`
   - Stale ART/package caches: `/data/dalvik-cache`, `/data/system/package_cache`
   - Ephemeral runtime: `/data/vendor/var/run`, `/data/per_boot`, `/data/anr`, `/data/tombstones`, `/data/gsi`
4. **USB Transfer Throttling (`--rate-limit`)**: On fast USB 3.1/3.2 connections, the host can push data 
   faster than the device can decompress and commit dirty pages to flash. This causes kernel memory pressure 
   and triggers `lmkd` (Low Memory Killer Daemon) to kill `adbd`. Restoring now defaults to `--rate-limit 40m` 
   (40 MB/s) to keep transfers smooth and prevent disconnects. Use `--no-rate-limit` to uncap.


### full-restore.sh

./full-restore.sh [--data-backup][--no-data-backup][--media-backup][--no-media-backup][--image-backup][--no-image-backup] [--graceful|--stop-runtime|--no-graceful] [--rate-limit <rate>|--no-rate-limit] <directory_name>

This script is restoring data previously created by full-backup.sh
It accepts the same parameters as full-backup.sh (defaulting to `--graceful` for tar restores
to avoid FBE key eviction on Android 14/16+, `--stop-runtime` for `--image-backup`, and
`--rate-limit 40m` to prevent `lmkd` kills over USB 3) and takes in addition the name of the
directory from where the backup shall be restored.


**Important**

Be **very** careful in using this method, especially when you are restoring /data 
It will overwrite everything on the /data partition and this may cause major issues
up to the point that your device becomes no longer usable. In that case you probably
need to do a full wipe to get it working again.


### Special thanks
Credit goes to Raphael Moll who initiated a similar project some time ago
and Marc Merlin who improved it to work with Android O. I took some ideas
and inspiration from these projects and from my first trial I started
years ago. The current implementation does not have much in common with
neither of those versions.

Especially I would like to thank topjohnwu for his great Magisk project
and osmOsis for his great collection of scripts and tools.

