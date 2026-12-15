package de.anddisa.adb.entities

class BackupPackage {
    String packageName
    String appDirectoryOnDevice
    String dataDirectoryOnDevice
    String deDataDirectoryOnDevice
    String extDataDirectoryOnDevice
    String localAppPath
    String localDataPath
    String localDeDataPath
    String localExtDataPath
    boolean selected
    boolean successful
    String installer
    List<String> runtimePermissions = []

    public String toString() {
        packageName + " : " + appDirectoryOnDevice + " : " + dataDirectoryOnDevice + " : " + localAppPath + " : " + localDataPath + " : " + selected + " : " + successful + " : " + (installer ?: "null")
    }
}
