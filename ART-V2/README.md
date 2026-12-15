# android-backup-project (Android / AndDiSa / ADB remote Tools V2)

ART-V2 is a Groovy-based implementation of the Android Backup Project, providing robust backup and restore capabilities for Android devices over ADB. It is designed to work with rooted devices (Magisk, etc.) and supports both application data and raw partition images.

## Features

* **Application Backup/Restore**: Back up APKs, CE data (`/data/data` or `/data/user/<id>`), DE data (`/data/user_de/<id>`), optional external app data (`/sdcard/Android/data/<pkg>`), installer attribution (`installers.txt`), and granted runtime permissions (`permissions.txt`) for user and system apps.
* **Cross-Version Safety**: Automatically excludes caches and compiled ART/OAT files (`cache`, `code_cache`, `app_pccache*`, WebView caches, `*/oat`, `*.odex`, `*.vdex`, `*.art`) on both backup and restore to avoid crashes across Android major-version upgrades.
* **Partition Images**: Create and restore raw partition images via `dd`.
* **Multi-User Support**: Robust support for Android users and Work Profiles (e.g., Island).
* **Dynamic Root Detection**: Automatically detects the working `su` variant on the device.
* **Busybox Integration**: Automatically deploys the correct Busybox binary for the device architecture.
* **Metadata Tracking**: Generates `backup_info.txt` with hardware and build details for each backup.

## Preconditions

* `adb` installed and in execution path.
* Root access on the target device either by adb insecure or e.g. Magisk
* Java 11+ to run `ART-V2.jar` (JDK 17+ / 21+ and Gradle to build from source).

## Usage

You can build the executable fat JAR using Gradle:

```bash
gradle shadowJar
```

Then run the tool directly using Java:

```bash
# General help
java -jar build/libs/ART-V2.jar -h

# List devices
java -jar build/libs/ART-V2.jar -d

# Backup all user apps with subfolder creation
java -jar build/libs/ART-V2.jar -b -a -cs

# Backup a specific user/profile by name
java -jar build/libs/ART-V2.jar -b -a -u Island

# Backup all partition images
java -jar build/libs/ART-V2.jar -b -i

# Restore apps from a specific directory
java -jar build/libs/ART-V2.jar -r -a -bd ./backup_dir
```

> [!TIP]
> Running via `java -jar` avoids conflicts with Gradle's own command-line options (like `-u`).

### Options

* `-b, --backup`: Create a backup.
* `-r, --restore`: Restore a backup.
* `-a, --apks`: Process applications (APKs and data).
* `-i, --image`: Process partition images (all if no args).
* `-in, --info`: Dump device and backup info.
* `-t, --tar`: Process tar archives (data, media).
* `-g, --graceful`: Keep the Android framework running (default for tar backups/restores; force-stops apps instead of `stop` to prevent FBE key eviction on Android 14/16+).
* `-sr, --stop-runtime` / `-ng, --no-graceful`: Stop the Android framework (`stop`/`start`) during backup/restore (default for partition image operations).
* `-rl, --rate-limit <rate>`: Rate limit transfer speed (e.g. `40m`, default: `40m` for restore to prevent `lmkd` kills on USB 3.1).
* `-nrl, --no-rate-limit`: Disable transfer rate limit.
* `-u, --user <id|name>`: Specify target user or profile name.
* `-sa, --system-apps`: Include system apps.
* `-ed, --external-data`: Include external app data (`/sdcard/Android/data/<pkg>`) during app backup (restored automatically if present).
* `-bd, --baseDir <dir>`: Base directory for storage.
* `-cs, --createSubfolder`: Auto-generate directory name based on device info.

## Build

```bash
gradle build
```

The compiled JAR will be in `build/libs/`.

### Special thanks
Especially I would like to thank topjohnwu for his great Magisk project
and osmOsis for his great collection of scripts and tools.

