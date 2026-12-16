package de.anddisa.adb

import java.util.concurrent.TimeUnit

import javax.imageio.stream.FileImageInputStream

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.utils.IOUtils

import com.android.ddmlib.AndroidDebugBridge
import com.android.ddmlib.IShellOutputReceiver
import com.android.tradefed.device.DeviceManager
import com.android.tradefed.device.DeviceMonitorMultiplexer
import com.android.tradefed.device.NativeDevice
import com.android.tradefed.device.NativeDeviceStateMonitor

import de.anddisa.adb.entities.BackupPackage

/**
 * RestoreHandler implements the restoration logic for APKs, images, and tar archives.
 * It matches local backup files to the device state, handles APK installation,
 * and restores data directories with proper ownership and SELinux contexts.
 */
class RestoreHandler extends BackupRestoreHandler {

    /** Local temporary directory for extracting APKs before installation */
    String tempDir = "/tmp/"

    public RestoreHandler(ADBCommander commander) {
        super(commander)
    }

    String getRootWrappedCommand(String cmd) {
        if (commander.rootCommand) {
            return "${commander.rootCommand} \"${cmd}\""
        } else {
            return cmd
        }
    }

    /**
     * Reads backup_info.txt metadata from localBackupDirectory to determine target userId
     * if --user was not explicitly specified on the command line.
     */
    void readBackupMetadata() {
        File metaFile = new File(localBackupDirectory, "backup_info.txt")
        if (metaFile.exists()) {
            println "Reading metadata from ${metaFile.absolutePath}"
            String savedName = null
            String savedId = null
            metaFile.eachLine { line ->
                line = line.trim()
                if (line.startsWith("USER_NAME=")) {
                    savedName = line.substring("USER_NAME=".length()).trim()
                } else if (line.startsWith("BACKUP_USER_ID=")) {
                    savedId = line.substring("BACKUP_USER_ID=".length()).trim()
                }
            }
            if (savedName && savedName != "Owner") {
                println "Backup was for user name: ${savedName}"
                int resolved = commander.resolveUserId(savedName)
                if (resolved >= 0) {
                    userId = resolved
                }
            } else if (savedId && savedId.isInteger()) {
                println "Backup was for user ID: ${savedId}"
                userId = savedId.toInteger()
            }
        } else {
            println "No metadata file found, defaulting to User ID ${userId}"
        }
    }

    /**
     * Scans the local backup directory for files matching 'app_*.tar.gz'
     * and populates the internal 'packages' list.
     */
    void getLocalPackages() {
        packages = []
        def allPackages = []
        new File(localBackupDirectory).eachFileMatch(~/app_.*.tar.gz/) { file -> allPackages.add(file.getName()) }

        // Read installers.txt if available
        Map<String, String> installers = [:]
        File installersFile = new File(localBackupDirectory, "installers.txt")
        if (installersFile.exists()) {
            installersFile.eachLine { line ->
                line = line.trim()
                if (line.startsWith("package:")) {
                    def parts = line.replace("package:", "").split("\\s+installer=")
                    if (parts.length == 2) {
                        installers[parts[0].trim()] = parts[1].trim()
                    }
                }
            }
        }

        // Read permissions.txt if available
        Map<String, List<String>> permissionsMap = [:].withDefault { [] }
        File permsFile = new File(localBackupDirectory, "permissions.txt")
        if (permsFile.exists()) {
            permsFile.eachLine { line ->
                line = line.trim()
                if (line.startsWith("package:")) {
                    def parts = line.substring("package:".length()).split("\\s+permission:")
                    if (parts.length == 2) {
                        permissionsMap[parts[0].trim()].add(parts[1].trim())
                    }
                }
            }
        }

        for (String p : allPackages) {
            BackupPackage bp = new BackupPackage()
            bp.packageName = p.replaceFirst("^app_", "").replaceFirst("\\.tar\\.gz\$", "")
            bp.localAppPath = new File(localBackupDirectory, p).path
            bp.localDataPath = new File(localBackupDirectory, "data_${bp.packageName}.tar.gz").path
            bp.localDeDataPath = new File(localBackupDirectory, "data_de_${bp.packageName}.tar.gz").path
            bp.localExtDataPath = new File(localBackupDirectory, "extdata_${bp.packageName}.tar.gz").path
            bp.selected = false
            bp.successful = false
            bp.installer = installers[bp.packageName]
            bp.runtimePermissions = permissionsMap[bp.packageName] ?: []
            packages.add(bp)
        }
    }

    /**
     * Orchestrates restoration of multiple partition images.
     * Stops/starts runtime only once across the whole batch.
     */
    void doImageRestore(String[] blockDeviceConfigs) {
        if (blockDeviceConfigs == null || blockDeviceConfigs.length == 0) {
            println "No partition image configurations specified."
            return
        }
        println "caution: this may fail and leave your device unbootable and may even brick your device ... continue on your own risk"
        Thread.sleep(10000)
        if (graceful) {
            remoteUtils.stopAllApps()
            println "WARNING: Partition image restore requested with --graceful."
            println "Flashing a live mounted filesystem may result in severe corruption!"
        } else {
            stopRuntime()
        }
        try {
            blockDeviceConfigs.each { doImageRestore(it, false) }
        } finally {
            if (!graceful) {
                startRuntime()
            }
        }
    }

    /**
     * Restores a single partition image from a file to a block device using 'dd'.
     * @param blockDevice Format: "/dev/block/partition=filename.img"
     */
    void doImageRestore(String blockDevice, boolean manageRuntime = true) {
        String[] parts = blockDevice.split("=")
        if (parts.length != 2 || !parts[0].startsWith("/dev/block") || !(parts[1].endsWith(".img") || parts[1].endsWith(".img.gz"))) {
            println "Error: Invalid image restore specification '${blockDevice}'. Expected '/dev/block/...=file.img[.gz]'."
            return
        }
        File f = new File(parts[1])
        if (!f.exists()) {
            f = new File(localBackupDirectory, parts[1])
        }
        if (!f.exists()) {
            println "Error: Image file '${parts[1]}' not found (checked direct path and ${localBackupDirectory})."
            return
        }
        if (manageRuntime) {
            println "caution: this may fail and leave your device unbootable and may even brick your device ... continue on your own risk"
            Thread.sleep(10000)
            if (graceful) {
                remoteUtils.stopAllApps()
                println "WARNING: Partition image restore requested with --graceful."
                println "Flashing a live mounted filesystem may result in severe corruption!"
            } else {
                stopRuntime()
            }
        }
        println "flashing ${f.getAbsolutePath()} to ${parts[0]}"
        ByteArrayOutputStream baos = new ByteArrayOutputStream()
        try {
            // Use Tradefed's DeviceManager and NativeDevice for robust file streaming to shell
            DeviceManager mgr = new DeviceManager()
            DeviceMonitorMultiplexer allocationMonitor = new DeviceMonitorMultiplexer()
            NativeDeviceStateMonitor stateMonitor = new NativeDeviceStateMonitor(mgr, commander.device, false)
            NativeDevice nd = new NativeDevice(commander.device, stateMonitor, allocationMonitor)
            String ddCmd = parts[1].endsWith(".gz")
                    ? "${ADBCommander.BB} zcat | ${ADBCommander.BB} dd of=${parts[0]} bs=4096 2>/dev/null"
                    : "${ADBCommander.BB} dd of=${parts[0]} bs=4096 2>/dev/null"
            // Stream local file contents into 'dd' on the device
            nd.executeShellV2Command(getRootWrappedCommand(ddCmd).toString(), f, baos, 30, TimeUnit.MINUTES, 1)
            baos.flush()
            commander.execAsRoot("sync 2>/dev/null || true")
            println "... finished"
        } finally {
            baos.close()
            if (manageRuntime && !graceful) {
                startRuntime()
            }
        }
    }

    /**
     * Restores all selected application packages.
     * Runs 'restorecon' globally after processing all apps to fix SELinux contexts.
     */
    void doPackageRestore() {
        for (BackupPackage bp : packages) {
            if (bp.selected) {
                println "restoring ${bp.packageName} ..."
                doPackageRestore(bp)
            }
        }
        // Fix SELinux labels for all restored app data (both CE and DE)
        String dataDir = (userId == 0) ? "/data/data" : "/data/user/${userId}"
        String deDataDir = "/data/user_de/${userId}"
        commander.execAsRoot("restorecon -FRDv ${dataDir} ${deDataDir}")
    }

    /**
     * Queries the device to find the current APK path and data directory for a package.
     * This is necessary after installation as paths may change.
     */
    void updatePackageWithDataFromDevice(BackupPackage bp) {
        String[] allPackages = commander.execForResult("pm list packages --user ${userId} -f").split("\\r?\\n")
        for (String p : allPackages) {
            p = p.trim()
            if (!p.startsWith("package:")) continue
            def pathConfig = p.replace("package:", "")
            def index = pathConfig.lastIndexOf("=")
            def appPath = pathConfig.substring(0, index)
            if (bp.packageName.equals(pathConfig.substring(index + 1))) {
                bp.appDirectoryOnDevice = appPath.substring(0, appPath.lastIndexOf("/"))
                if (userId == 0) {
                    bp.dataDirectoryOnDevice = "/data/data/" + bp.packageName
                } else {
                    bp.dataDirectoryOnDevice = "/data/user/${userId}/" + bp.packageName
                }
                bp.deDataDirectoryOnDevice = "/data/user_de/${userId}/" + bp.packageName
                bp.extDataDirectoryOnDevice = "/data/media/${userId}/Android/data/" + bp.packageName
                break
            }
        }
    }

    /**
     * Restores a single package: installs APK, clears data, restores CE/DE/external archives,
     * and reapplies granted runtime permissions.
     */
    void doPackageRestore(BackupPackage p) {
        println "restoring apk ${p.packageName} ..."
        File baseTmp = new File(tempDir)
        baseTmp.mkdirs()
        File appTmpDir = new File(baseTmp, "apkinstaller_${p.packageName}_${System.nanoTime()}")
        appTmpDir.mkdirs()
        try {
            // Extract APKs from the backup tarball to an isolated per-app temporary directory
            List<String> extractedApks = decompress(p.localAppPath, appTmpDir, ".*\\.apk")
            List<File> apks = new ArrayList<File>()
            for (String apk : extractedApks) {
                apks.add(new File(appTmpDir, apk))
            }
            if (apks.isEmpty()) {
                println "No APK found in ${p.localAppPath}"
                return
            }
            // Install the extracted APKs (-d allows version downgrade)
            List<String> installOptions = ["-t", "-d", "--user", "${userId}"]
            if (p.installer && p.installer != "null") {
                installOptions.add("-i")
                installOptions.add(p.installer)
            }
            try {
                commander.installApks(apks, true, installOptions)
            } catch (Exception e) {
                println "ERROR: Failed to install ${p.packageName}: ${e.message}"
                p.successful = false
                return
            }
        } finally {
            appTmpDir.deleteDir()
        }

        updatePackageWithDataFromDevice(p)
        if (!p.dataDirectoryOnDevice) {
            p.dataDirectoryOnDevice = (userId == 0) ? "/data/data/${p.packageName}" : "/data/user/${userId}/${p.packageName}"
        }
        if (!p.deDataDirectoryOnDevice) {
            p.deDataDirectoryOnDevice = "/data/user_de/${userId}/${p.packageName}"
        }
        if (!p.extDataDirectoryOnDevice) {
            p.extDataDirectoryOnDevice = "/data/media/${userId}/Android/data/${p.packageName}"
        }

        // Explicitly set installer package if provided (sometimes -i flag during install is ignored)
        if (p.installer && p.installer != "null") {
            println "Setting installer attribution to ${p.installer} ..."
            commander.execAsRoot("pm set-installer-package ${p.packageName} ${p.installer} 2>/dev/null || true")
        }

        // Clear initial data created during installation (with fallback for Managed/Work Profiles)
        String clearOut = commander.execAsRootForResult("pm clear --user ${userId} ${p.packageName}")
        if (!clearOut || !clearOut.contains("Success")) {
            println "WARNING: pm clear failed for ${p.packageName} (likely Profile Owner protection). Attempting manual purge..."
            commander.execAsRoot("am force-stop --user ${userId} ${p.packageName}")
            commander.execAsRoot("find ${p.dataDirectoryOnDevice} -mindepth 1 -maxdepth 1 -exec rm -rf {} +")
        }
        Thread.sleep(1000)

        // Find the UID/username of the newly installed app
        String id = null
        try {
            String result = commander.execAsRootForResult("ls -d -l ${p.dataDirectoryOnDevice} 2>/dev/null").trim()
            if (result) {
                id = result.split("\\s+")[2]
            }
        } catch (Exception e) {
        }

        if (!id) {
            println "${p.packageName} is still not installed or data dir ${p.dataDirectoryOnDevice} not created"
            p.successful = false
            return
        }

        String cacheId = "${id}_cache"
        boolean hasCacheGid = (commander.execAsRootForResult("id ${cacheId} >/dev/null 2>&1 && echo exists || true").trim() == "exists")
        String dataExcludes = APP_DATA_EXCLUDES.join(" ")
        String extExcludes = EXT_DATA_EXCLUDES.join(" ")

        DeviceManager mgr = new DeviceManager()
        DeviceMonitorMultiplexer allocationMonitor = new DeviceMonitorMultiplexer()
        NativeDeviceStateMonitor stateMonitor = new NativeDeviceStateMonitor(mgr, commander.device, false)
        NativeDevice nd = new NativeDevice(commander.device, stateMonitor, allocationMonitor)

        File f = new File(p.localDataPath)
        if (f.exists()) {
            println "restoring CE data to ${p.dataDirectoryOnDevice} (APP User id is ${id}) ..."
            commander.execAsRoot("am force-stop --user ${userId} ${p.packageName}")
            ByteArrayOutputStream baos = new ByteArrayOutputStream()
            try {
                // Stream local CE data archive into 'tar' on the device (excluding ./lib, caches, and OAT/CompactDex)
                nd.executeShellV2Command(getRootWrappedCommand("${ADBCommander.BB} tar -xzpf - -C ${p.dataDirectoryOnDevice} ${dataExcludes} 2>&1 || true").toString(), f, baos, 5, TimeUnit.MINUTES, 1)
                baos.flush()
                String tarOut = baos.toString().trim()
                if (tarOut) println tarOut
                println "... finished"
            } finally {
                baos.close()
            }

            // Surgical chown: Main User/Group
            commander.execAsRoot("chown -R ${id}:${id} ${p.dataDirectoryOnDevice}")

            // Surgical chown: Cache Group (if exists)
            if (hasCacheGid) {
                println "Applying cache group ${cacheId} to cache directories"
                commander.execAsRoot("chown -R ${id}:${cacheId} ${p.dataDirectoryOnDevice}/cache 2>/dev/null || true")
                commander.execAsRoot("chown -R ${id}:${cacheId} ${p.dataDirectoryOnDevice}/code_cache 2>/dev/null || true")
            }

            // Force restorecon to update SELinux labels (including MCS categories for Work Profiles)
            commander.execAsRoot("restorecon -FRDv ${p.dataDirectoryOnDevice}")
        } else {
            println "No CE data package found for ${p.packageName}"
        }

        // Restore DE data (/data/user_de/<userId>/<pkg>) if present
        File fDe = p.localDeDataPath ? new File(p.localDeDataPath) : null
        if (fDe != null && fDe.exists()) {
            println "restoring DE data to ${p.deDataDirectoryOnDevice} ..."
            commander.execAsRoot("mkdir -p ${p.deDataDirectoryOnDevice} 2>/dev/null || true")
            ByteArrayOutputStream baosDe = new ByteArrayOutputStream()
            try {
                nd.executeShellV2Command(getRootWrappedCommand("${ADBCommander.BB} tar -xzpf - -C ${p.deDataDirectoryOnDevice} ${dataExcludes} 2>&1 || true").toString(), fDe, baosDe, 5, TimeUnit.MINUTES, 1)
                baosDe.flush()
                String tarOut = baosDe.toString().trim()
                if (tarOut) println tarOut
            } finally {
                baosDe.close()
            }
            commander.execAsRoot("chown -R ${id}:${id} ${p.deDataDirectoryOnDevice}")
            if (hasCacheGid) {
                commander.execAsRoot("chown -R ${id}:${cacheId} ${p.deDataDirectoryOnDevice}/cache 2>/dev/null || true")
                commander.execAsRoot("chown -R ${id}:${cacheId} ${p.deDataDirectoryOnDevice}/code_cache 2>/dev/null || true")
            }
            commander.execAsRoot("restorecon -FRDv ${p.deDataDirectoryOnDevice}")
        }

        // Restore external app data (/data/media/<userId>/Android/data/<pkg>) if present
        File fExt = p.localExtDataPath ? new File(p.localExtDataPath) : null
        if (fExt != null && fExt.exists()) {
            println "restoring external data to ${p.extDataDirectoryOnDevice} ..."
            commander.execAsRoot("mkdir -p ${p.extDataDirectoryOnDevice} 2>/dev/null || true")
            ByteArrayOutputStream baosExt = new ByteArrayOutputStream()
            try {
                nd.executeShellV2Command(getRootWrappedCommand("${ADBCommander.BB} tar -xzpf - -C ${p.extDataDirectoryOnDevice} ${extExcludes} 2>&1 || true").toString(), fExt, baosExt, 10, TimeUnit.MINUTES, 1)
                baosExt.flush()
                String tarOut = baosExt.toString().trim()
                if (tarOut) println tarOut
            } finally {
                baosExt.close()
            }
            String chownRes = commander.execAsRootForResult("chown -R ${id}:ext_data_rw ${p.extDataDirectoryOnDevice} 2>/dev/null && echo ok || true").trim()
            if (chownRes != "ok") {
                commander.execAsRoot("chown -R media_rw:media_rw ${p.extDataDirectoryOnDevice} 2>/dev/null || true")
            }
            commander.execAsRoot("restorecon -FRDv ${p.extDataDirectoryOnDevice} 2>/dev/null || true")
        }

        // Reapply granted runtime permissions if captured in permissions.txt
        if (p.runtimePermissions && !p.runtimePermissions.isEmpty()) {
            println "Restoring ${p.runtimePermissions.size()} runtime permissions for ${p.packageName} ..."
            for (String perm : p.runtimePermissions) {
                commander.execAsRoot("pm grant --user ${userId} ${p.packageName} ${perm} 2>/dev/null || true")
            }
        }

        commander.execAsRoot("am force-stop --user ${userId} ${p.packageName}")
        p.successful = true
    }

    /**
     * Restores full data or media archives.
     */
    void doTarRestore(String[] tarConfigs) {
        println "starting restore ..."
        if (graceful) {
            remoteUtils.stopAllApps()
        } else {
            stopRuntime()
        }
        try {
            for (String config : tarConfigs) {
                doTarRestore(config)
            }
            // Final SELinux label fix for restored /data directories
            commander.execAsRoot("restorecon -FRDv /data/data /data/user /data/user_de /data/app /data/system /data/system_ce /data/system_de /data/misc_ce /data/misc_de 2>/dev/null || true")
        } finally {
            if (!graceful) {
                startRuntime()
            }
        }
        println "... restore finished"
    }

    /**
     * Restores a tar archive to the /data partition.
     */
    void doTarRestore(String tarConfig) {
        if (tarConfig == "media") {
            File dataMediaFile = new File(localBackupDirectory, "data_media.tar.gz")
            if (dataMediaFile.exists()) {
                doTarRestore("data_media")
                File dataMediaDrmFile = new File(localBackupDirectory, "data_mediadrm.tar.gz")
                if (dataMediaDrmFile.exists()) {
                    doTarRestore("data_mediadrm")
                }
                return
            }
        }
        println "restoring ${tarConfig} to /data ..."
        File f = new File(localBackupDirectory, tarConfig + ".tar.gz")
        if (!f.exists()) {
            println "${f.absolutePath} not found!"
            return
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream()
        try {
            DeviceManager mgr = new DeviceManager()
            DeviceMonitorMultiplexer allocationMonitor = new DeviceMonitorMultiplexer()
            NativeDeviceStateMonitor stateMonitor = new NativeDeviceStateMonitor(mgr, commander.device, false)
            NativeDevice nd = new NativeDevice(commander.device, stateMonitor, allocationMonitor)
            String targetDir = "/data"
            String excludes = DATA_EXCLUDES.join(" ")
            if (tarConfig == "data_media") {
                commander.execAsRoot("mkdir -p /data/media")
                targetDir = "/data/media"
                excludes = "--exclude='./vendor/var/run'"
            } else if (tarConfig == "data_mediadrm") {
                commander.execAsRoot("mkdir -p /data/mediadrm")
                targetDir = "/data/mediadrm"
                excludes = "--exclude='./vendor/var/run'"
            } else if (tarConfig == "media") {
                excludes = "--exclude='./vendor/var/run'"
            }
            // Stream the archive into 'tar' on the device with a generous timeout for large /data or /data/media archives
            nd.executeShellV2Command(getRootWrappedCommand("${ADBCommander.BB} tar -xzpf - -C ${targetDir} ${excludes} 2>&1 || true").toString(), f, baos, 30, TimeUnit.MINUTES, 1)
            baos.flush()
            String tarOut = baos.toString().trim()
            if (tarOut) println tarOut
            if (tarConfig == "media" || tarConfig == "data_media") {
                commander.execAsRoot("chown -R media_rw:media_rw /data/media 2>/dev/null || true")
                commander.execAsRoot("restorecon -FRDv /data/media")
                if (tarConfig == "media") {
                    commander.execAsRoot("restorecon -FRDv /data/mediadrm 2>/dev/null || true")
                }
            } else if (tarConfig == "data_mediadrm") {
                commander.execAsRoot("restorecon -FRDv /data/mediadrm")
            }
            println "... finished"
        } finally {
            baos.close()
        }
    }
}
