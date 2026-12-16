package de.anddisa.adb

import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.text.SimpleDateFormat

import de.anddisa.adb.entities.BackupPackage

/**
 * BackupHandler implements the backup logic for apps, images, and full data archives.
 * It uses ADBCommander to execute 'tar' or 'dd' commands on the device and
 * streams the output back to the local machine using FileReceiver.
 * 
 * New features:
 * - Metadata generation (backup_info.txt)
 * - Dynamic backup directory naming (Hardware_Date_Build)
 * - Automatic discovery and backup of all partitions
 */
class BackupHandler extends BackupRestoreHandler {

    public BackupHandler(ADBCommander commander) {
        super(commander)
    }

    static String calculateSha256(File file) {
        MessageDigest digest = MessageDigest.getInstance("SHA-256")
        file.withInputStream { is ->
            byte[] buffer = new byte[65536]
            int read
            while ((read = is.read(buffer)) != -1) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().encodeHex().toString()
    }

    /**
     * Orchestrates backing up multiple partition images.
     */
    void doImageBackup(String[] blockDevices) {
        if (blockDevices != null) {
            if (graceful) {
                remoteUtils.stopAllApps()
                println "WARNING: Partition image backup requested with --graceful."
                println "A live backup of a mounted filesystem may result in corruption!"
            } else {
                stopRuntime()
            }
            try {
                blockDevices.each { doImageBackup( it ) }
            } finally {
                if (!graceful) {
                    startRuntime()
                }
            }
        }
    }

    /**
     * Backs up a raw partition image using 'dd'.
     */
    void doImageBackup(String blockDevice) {
        new File(localBackupDirectory).mkdirs()
        String[] parts = blockDevice.split("/")
        File localImg = new File(localBackupDirectory, "${parts[parts.length - 1]}.img")
        FileReceiver frImg = new FileReceiver(localImg.path)
        commander.execAsRootForResult("${ADBCommander.BB} dd if=${blockDevice} bs=4096 2>/dev/null", frImg, 15, TimeUnit.MINUTES)
        frImg.flush()
        if (frImg.isCancelled()) {
            println "error while transferring file ..."
        } else {
            println "image transfer successful"

            // Checksum verification
            println "Verifying image backup..."
            String deviceChecksum = commander.execAsRootForResult("${ADBCommander.BB} sha256sum ${blockDevice}").trim().split("\\s+")[0].trim()
            println "  Device checksum: ${deviceChecksum}"
            String localChecksum = calculateSha256(localImg)
            println "  Local checksum:  ${localChecksum}"
            if (localChecksum == deviceChecksum) {
                println "Checksums match."
            } else {
                println "Checksums don't match! ${localChecksum} != ${deviceChecksum}"
            }
        }
    }

    /**
     * Backs up all named partitions found in /dev/block/by-name/
     */
    void doAllPartitionsBackup() {
        println "Querying partitions from /dev/block/by-name/..."
        String result = commander.execAsRootForResult("ls /dev/block/by-name/")
        String[] partitions = result.split("\\s+")
        println "Found ${partitions.length} partitions."

        if (graceful) {
            remoteUtils.stopAllApps()
            println "WARNING: Partition image backup requested with --graceful."
            println "A live backup of a mounted filesystem may result in corruption!"
        } else {
            stopRuntime()
        }
        try {
            for (String p : partitions) {
                if (p.trim()) {
                    println "Backing up partition: ${p}..."
                    doImageBackup("/dev/block/by-name/${p}")
                }
            }
        } finally {
            if (!graceful) {
                startRuntime()
            }
        }
    }

    /**
     * Backs up selected application packages (APK and data).
     * Does NOT stop the runtime, only force-stops individual apps during their backup.
     */
    void doPackageBackup() {
        File f = new File(localBackupDirectory)
        if (!f.exists()) {
            f.mkdirs()
        } else {
            if (f.isDirectory()) {
                if (f.list().length != 0) {
                    println "$localBackupDirectory is not empty exiting files may be overwritten"
                }
            } else {
                println "$localBackupDirectory exists but is no directory ... bailing out"
                System.exit(-1)
            }
        }
        println "starting backup ..."
        File permsFile = new File(localBackupDirectory, "permissions.txt")
        permsFile.text = ""
        for (BackupPackage p : packages) {
            if (p.selected) {
                doPackageBackup(p, permsFile)
            }
        }
        println "... backup finished"
    }

    /**
     * Extracts granted runtime permissions for a package and user from dumpsys package.
     */
    List<String> getGrantedRuntimePermissions(String packageName) {
        List<String> granted = []
        String output = commander.execAsRootForResult("dumpsys package ${packageName}") ?: ""
        boolean inUser = false
        boolean inRuntime = false
        String userPrefix = "User ${userId}:"
        output.split("\\r?\\n").each { rawLine ->
            String trimmed = rawLine.trim()
            if (trimmed.startsWith(userPrefix)) {
                inUser = true
                inRuntime = false
                return
            }
            if (inUser && trimmed ==~ /^User \d+:.*/) {
                inUser = false
                inRuntime = false
                return
            }
            if (inUser && trimmed == "runtime permissions:") {
                inRuntime = true
                return
            }
            if (inRuntime) {
                def m = (rawLine =~ /^\s+([a-zA-Z0-9_.-]+):\s+granted=(true|false)/)
                if (m.find()) {
                    if (m.group(2) == "true") {
                        granted.add(m.group(1))
                    }
                } else {
                    inRuntime = false
                }
            }
        }
        return granted
    }

    /**
     * Backs up a single package by creating tar archives of its APK, CE data, DE data,
     * and optionally external app data, plus recording granted runtime permissions.
     */
    void doPackageBackup(BackupPackage p, File permsFile = null) {
        println "--- Processing: ${p.packageName} ---"
        p.successful = true
        // 1. Gracefully terminate the app to commit databases to disk
        commander.execAsRoot("am force-stop --user ${userId} ${p.packageName}")

        // 2. Record granted runtime permissions
        if (permsFile != null) {
            List<String> perms = getGrantedRuntimePermissions(p.packageName)
            if (!perms.isEmpty()) {
                permsFile.withWriterAppend { writer ->
                    perms.each { perm ->
                        writer.writeLine("package:${p.packageName} permission:${perm}")
                    }
                }
            }
        }

        String apkExcludes = APP_APK_EXCLUDES.join(" ")
        String dataExcludes = APP_DATA_EXCLUDES.join(" ")
        String extExcludes = EXT_DATA_EXCLUDES.join(" ")

        // Backup APK (excluding stale OAT/lib regenerated on install)
        FileReceiver frApp = new FileReceiver(new File(localBackupDirectory, "app_${p.packageName}.tar.gz").path)
        commander.execAsRootForResult("${ADBCommander.BB} tar -cz -C \"${p.appDirectoryOnDevice}\" ${apkExcludes} . 2>/dev/null", frApp, 15, TimeUnit.MINUTES)
        frApp.flush()
        if (frApp.isCancelled()) {
            p.successful &= false
            println "error while transferring app file"
        } else {
            p.successful &= true
            println "app package transfer successful"
        }

        // Backup CE Data (excluding ./lib, caches, and compiled OAT/CompactDex files)
        FileReceiver frData = new FileReceiver(new File(localBackupDirectory, "data_${p.packageName}.tar.gz").path)
        commander.execAsRootForResult("${ADBCommander.BB} tar -cz -C \"${p.dataDirectoryOnDevice}\" ${dataExcludes} . 2>/dev/null", frData, 15, TimeUnit.MINUTES)
        frData.flush()
        if (frData.isCancelled()) {
            p.successful &= false
            println "error while transferring CE data file"
        } else {
            p.successful &= true
            println "CE data package transfer successful"
        }

        // Backup DE Data (/data/user_de/<userId>/<pkg>) if present and non-empty
        String deDir = p.deDataDirectoryOnDevice ?: "/data/user_de/${userId}/${p.packageName}"
        String hasDe = commander.execAsRootForResult("[ -d \"${deDir}\" ] && [ -n \"\$(${ADBCommander.BB} ls -A \"${deDir}\" 2>/dev/null)\" ] && echo yes || true").trim()
        if (hasDe == "yes") {
            FileReceiver frDe = new FileReceiver(new File(localBackupDirectory, "data_de_${p.packageName}.tar.gz").path)
            commander.execAsRootForResult("${ADBCommander.BB} tar -cz -C \"${deDir}\" ${dataExcludes} . 2>/dev/null", frDe, 15, TimeUnit.MINUTES)
            frDe.flush()
            if (frDe.isCancelled()) {
                p.successful &= false
                println "error while transferring DE data file"
            } else {
                println "DE data package transfer successful"
            }
        }

        // Optionally backup External App Data (/data/media/<userId>/Android/data/<pkg>)
        if (includeExternalData) {
            String extDir = p.extDataDirectoryOnDevice ?: "/data/media/${userId}/Android/data/${p.packageName}"
            String hasExt = commander.execAsRootForResult("[ -d \"${extDir}\" ] && [ -n \"\$(${ADBCommander.BB} ls -A \"${extDir}\" 2>/dev/null)\" ] && echo yes || true").trim()
            if (hasExt == "yes") {
                FileReceiver frExt = new FileReceiver(new File(localBackupDirectory, "extdata_${p.packageName}.tar.gz").path)
                commander.execAsRootForResult("${ADBCommander.BB} tar -cz -C \"${extDir}\" ${extExcludes} . 2>/dev/null", frExt, 15, TimeUnit.MINUTES)
                frExt.flush()
                if (frExt.isCancelled()) {
                    p.successful &= false
                    println "error while transferring external data file"
                } else {
                    println "external data package transfer successful"
                }
            }
        }
    }

    /**
     * Backs up partitions or directories as tar archives.
     */
    void doTarBackup(String[] tarConfigs) {
        println "starting backup ..."
        if (graceful) {
            remoteUtils.stopAllApps()
        } else {
            stopRuntime()
        }
        try {
            if (tarConfigs != null) {
                tarConfigs.each { doTarBackup( it ) }
            }
        } finally {
            if (!graceful) {
                startRuntime()
            }
        }
        println "... backup finished"
    }

    /**
     * Specifically handles backing up /data (excluding media) or /data/media and /data/mediadrm.
     */
    void doTarBackup(String tarConfig) {
        new File(localBackupDirectory).mkdirs()
        if (tarConfig.equals("media")) {
            doTarBackup("data_media")
            String hasMediaDrm = commander.execAsRootForResult("[ -d /data/mediadrm ] && echo yes || true").trim()
            if (hasMediaDrm == "yes") {
                doTarBackup("data_mediadrm")
            }
            return
        }

        FileReceiver frTar = new FileReceiver(new File(localBackupDirectory, "${tarConfig}.tar.gz").path)
        if (tarConfig.equals("data")) {
            // Avoid backing up duplicate User 0 app data while preserving the real directory
            String excludeDup = "--exclude='./user/0'"
            String symlinkCheck = commander.execAsRootForResult("[ -L /data/data ] && [ ! -L /data/user/0 ] && echo symlink_data || true").trim()
            if (symlinkCheck == "symlink_data") {
                excludeDup = "--exclude='./data'"
            }
            // Back up /data excluding media, mediadrm, FBE/keystore dirs, and duplicate User 0 dir
            String excludeArgs = DATA_EXCLUDES.join(" ")
            commander.execAsRootForResult("${ADBCommander.BB} tar -cz -C /data ${excludeArgs} ${excludeDup} . 2>/dev/null", frTar, 15, TimeUnit.MINUTES)
        } else if (tarConfig.equals("data_media")) {
            commander.execAsRootForResult("${ADBCommander.BB} tar -cz -C /data/media . 2>/dev/null", frTar, 15, TimeUnit.MINUTES)
        } else if (tarConfig.equals("data_mediadrm")) {
            commander.execAsRootForResult("${ADBCommander.BB} tar -cz -C /data/mediadrm . 2>/dev/null", frTar, 15, TimeUnit.MINUTES)
        }
        frTar.flush()
        if (frTar.isCancelled()) {
            println "error while transferring file ..."
        } else {
            println "transfer successful"
        }
    }

    /**
     * Writes backup metadata to a file.
     */
    void writeBackupMetadata() {
        File dir = new File(localBackupDirectory)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        File metaFile = new File(dir, "backup_info.txt")
        println "Creating metadata file: ${metaFile.absolutePath}"
        
        String hw = commander.execForResult("getprop ro.hardware").trim()
        String build = commander.execForResult("getprop ro.build.id").trim()
        String date = new SimpleDateFormat("yyyy-MM-dd").format(new Date())
        String userName = commander.resolveUserName(userId)

        metaFile.withWriter { writer ->
            writer.writeLine("HW=${hw}")
            writer.writeLine("BUILD=${build}")
            writer.writeLine("DATE=${date}")
            writer.writeLine("BACKUP_USER_ID=${userId}")
            writer.writeLine("USER_NAME=${userName}")
        }

        // Also write installers list if apps are being backed up
        File installersFile = new File(localBackupDirectory, "installers.txt")
        installersFile.withWriter { writer ->
            packages.each { p ->
                if (p.selected) {
                    writer.writeLine("package:${p.packageName}  installer=${p.installer ?: "null"}")
                }
            }
        }
    }

    /**
     * Generates a backup directory name based on device info.
     */
    String generateBackupDirName() {
        String hw = commander.execForResult("getprop ro.hardware").trim()
        String build = commander.execForResult("getprop ro.build.id").trim()
        String date = new SimpleDateFormat("yyyy-MM-dd").format(new Date())
        String userName = commander.resolveUserName(userId)

        String dirName = "${hw}_${date}_${build}"
        if (userId != 0) {
            dirName += "_${userName}"
        }
        return dirName
    }
}
