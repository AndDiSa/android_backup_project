#!/bin/bash
# This script automates the multi-APK installation on an Android device using ADB and PM commands.
# It extracts APKs from a tar file, calculates their combined size, creates an installation session,
# writes each APK into the session with its specific size, and commits the session.

curr_dir="$(dirname "$0")"
# shellcheck source=functions.sh
. "$curr_dir/functions.sh"

set -e   # fail early

cat <<EOF
WARNING: restoring random system apps is quite likely to make things worse
unless you are copying between 2 identical devices.
You probably want to mv backupdir/app_{com.android,com.google}* /backup/location
This will cause this script not to try and restore system app data

EOF
sleep 5

DIR="$1"

if [[ ! -d "$DIR" ]]; then
    echo "Usage: $0 <data-dir> [--user <ID|Name>] [--rate-limit <rate>|--no-rate-limit] [apps...]"
    echo "Must be created with ./backup_apps.sh"
    exit 2
fi
shift

# Default context from metadata if available
readBackupMetadata

while [[ $# -gt 0 ]]; do
    case "$1" in
        --user)
            shift
            resolveUserId "$1"
            shift
            ;;
        --rate-limit)
            shift
            RATE_LIMIT="$1"
            shift
            ;;
        --no-rate-limit)
            RATE_LIMIT=""
            shift
            ;;
        *)
            break
            ;;
    esac
done

checkPrerequisites

updateBusybox

lookForAdbDevice

checkRootType

pushBusybox

# Create a local temporary directory for APK extraction
LOCAL_TEMP=$(mktemp -d)
function cleanup_local() {
    rm -rf "$LOCAL_TEMP"
    cleanup
}
trap cleanup_local EXIT

pushd "$DIR" > /dev/null

if [ $# -gt 0 ]; then
    APPS="$*"
    echo "## Push apps: $APPS"
else
    APPS=$(echo app_*)
    echo "## Push all apps in $DIR: $APPS"
fi

overall_error=0
for appPackage in $APPS
do
    [[ ! -f "$appPackage" ]] && continue
    echo "--- Restoring: $appPackage ---"

    # Create a sub-temp directory for this specific app
    temp_dir=$(mktemp -d -p "$LOCAL_TEMP" apkinstaller-XXXXXX)

    # Extract the tar file of the app into the temporary directory (portable across GNU & BSD tar)
    if ! tar xzf "$appPackage" -C "$temp_dir" 2>/dev/null; then
        echo "Error: Failed to extract $appPackage"
        rm -rf "$temp_dir"
        overall_error=1
        continue
    fi

    # Initialize total size of APKs portably (works on both Linux and macOS)
    total_size=0
    while IFS= read -r -d '' apk_file; do
        apk_sz=$(wc -c < "$apk_file" | tr -d ' ')
        total_size=$((total_size + apk_sz))
    done < <(find "$temp_dir" -type f -name "*.apk" -print0)

    if [ "$total_size" -eq 0 ]; then
        echo "No APKs found in $appPackage"
        rm -rf "$temp_dir"
        continue
    fi

    pkgFile="$(basename "$appPackage")"
    appPrefix="${pkgFile#app_}"
    appPrefix="${appPrefix%.tar.gz}"

    # Identify original installer to maintain attribution
    installer=$(getInstaller "$appPrefix")
    installer_flag=""
    if [[ -n "$installer" && "$installer" != "null" ]]; then
        echo "Spoofing installer: $installer"
        installer_flag="-i $installer"
    fi

    # Create a new installation session with the calculated total size
    create_cmd="pm install-create --user ${USER_ID} $installer_flag -r -t -d -S ${total_size}"
    echo "Executing: $create_cmd"
    session=$($AS "$create_cmd" | tr -d '\r')
    session_id=$(echo "$session" | grep -o '[0-9]\+')

    if [ -z "$session_id" ]; then
        echo "Failed to create installation session. Output: $session"
        rm -rf "$temp_dir"
        overall_error=1
        continue
    fi
    echo "session_id=$session_id"

    # Write each APK into the session in order
    index=0
    error=0
    # Use dedicated file descriptor 3 to prevent adb from consuming the file list from stdin.
    # This is critical when running 'adb shell' inside a loop that reads from a process substitution.
    while IFS= read -r -d '' file_path <&3; do
        size=$(wc -c < "$file_path" | tr -d ' ')

        echo "Installing APK: $file_path with expected size $size"

        # Stream bytes from Host to Device using Input Redirection (<)
        if ! < "$file_path" $AS "pm install-write -S ${size} ${session_id} ${index} -"; then
            echo "Error during installation of APK: $file_path"
            error=1
            break
        fi
        index=$((index + 1))
    done 3< <(find "$temp_dir" -type f -name "*.apk" -print0)

    if [ "$error" -eq 1 ]; then
        echo "Abandoning session ${session_id} due to write errors."
        $AS "pm install-abandon ${session_id}"
        rm -rf "$temp_dir"
        overall_error=1
        continue
    fi

    # Commit the session to complete the installation
    echo "Committing session ${session_id}..."
    if ! $AS "pm install-commit ${session_id}"; then
        echo "Failed to commit installation."
        rm -rf "$temp_dir"
        overall_error=1
        continue
    fi
    setInstaller "$appPrefix" "$installer"

    # Clean up the temporary directory
    rm -rf "$temp_dir"

    pkgDir="$(dirname "$appPackage")"
    dataPackage="${pkgDir}/data_${appPrefix}.tar.gz"
    dataDePackage="${pkgDir}/data_de_${appPrefix}.tar.gz"
    extDataPackage="${pkgDir}/extdata_${appPrefix}.tar.gz"
    if ! restorePackageData "$appPrefix" "$dataPackage" "$dataDePackage" "$extDataPackage"; then
        overall_error=1
        continue
    fi
done

echo "Finalizing permissions..."
systemDataDir=$(getSystemDataDir)
systemDeDataDir=$(getSystemDeDataDir)
$AS "restorecon -FRDv $systemDataDir $systemDeDataDir"

popd > /dev/null

if [ $overall_error -ne 0 ]; then
    echo "Restore completed with some errors."
    exit 1
fi
exit 0
