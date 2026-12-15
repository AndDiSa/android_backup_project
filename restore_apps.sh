#!/bin/bash
# License; Apache-2
# Originally from Raphael Moll
# Tested/Fixed for Android O by marc_soft@merlins.org 2017/12
# improved / completly reworked to play nice with Android 9 / 10 by anddisa@gmail.com 2019/12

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

echo "## Installing apps"
overall_error=0
for appPackage in $APPS
do
    [[ ! -f "$appPackage" ]] && continue

    echo "--- Restoring: $appPackage ---"

    temp_dir=$(mktemp -d -p "$LOCAL_TEMP" apkinstaller-XXXXXX)

    # Extract archive and locate APKs portably (works on both GNU and BSD tar)
    if ! tar xzf "$appPackage" -C "$temp_dir" 2>/dev/null; then
        echo "Error: Failed to extract $appPackage"
        rm -rf "$temp_dir"
        overall_error=1
        continue
    fi

    # Find all extracted APKs
    EXTRACTED_APKS=()
    while IFS= read -r -d '' apk_file; do
        EXTRACTED_APKS+=("$apk_file")
    done < <(find "$temp_dir" -type f -name "*.apk" -print0)

    if [ ${#EXTRACTED_APKS[@]} -eq 0 ]; then
        echo "No APK found in $appPackage"
        rm -rf "$temp_dir"
        continue
    fi

    pkgFile="$(basename "$appPackage")"
    appPrefix="${pkgFile#app_}"
    appPrefix="${appPrefix%.tar.gz}"
    echo "Package Name: $appPrefix"

    echo "Installing ${EXTRACTED_APKS[*]}"

    # Identify original installer to maintain attribution
    installer=$(getInstaller "$appPrefix")
    installer_flag=""
    if [[ -n "$installer" && "$installer" != "null" ]]; then
        echo "Spoofing installer: $installer"
        installer_flag="-i $installer"
    fi

    # install-multiple handles one or more APKs (-d allows version downgrade)
    if ! $A install-multiple --user $USER_ID $installer_flag -r -t -d "${EXTRACTED_APKS[@]}"; then
        echo "Error: Failed to install $appPrefix"
        rm -rf "$temp_dir"
        overall_error=1
        continue
    fi
    setInstaller "$appPrefix" "$installer"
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

echo "Finalizing permissions for the entire user data root..."
systemDataDir=$(getSystemDataDir)
systemDeDataDir=$(getSystemDeDataDir)
$AS "restorecon -FRDv $systemDataDir $systemDeDataDir"

popd > /dev/null

if [ $overall_error -ne 0 ]; then
    echo "Restore completed with some errors."
    exit 1
fi
exit 0

