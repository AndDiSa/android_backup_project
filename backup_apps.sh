#!/bin/bash
# License; Apache-2
# Originally from Raphael Moll
# Tested/Fixed for Android O by marc_soft@merlins.org 2017/12
# improved / completly reworked to play nice with Android 9 / 10 by anddisa@gmail.com 2019/12

curr_dir="$(dirname "$0")"
# shellcheck source=functions.sh
. "$curr_dir/functions.sh"

set -e
set -o pipefail
trap cleanup EXIT

SYSTEM_APPS=0
EXTERNAL_DATA=0
while [[ $# -gt 0 ]]; do
    case "$1" in
        --system-apps)
            SYSTEM_APPS=1
            shift
            ;;
        --external-data)
            EXTERNAL_DATA=1
            shift
            ;;
        --user)
            # Support for multi-user / work profiles
            # Usage: --user <ID> or --user <Name> (e.g. Island)
            shift
            resolveUserId "$1"
            shift
            ;;
        -h|--help)
            echo "Usage: $0 [--system-apps] [--external-data] [--user <ID|Name>]"
            exit 0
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

checkForCleanData

pushBusybox

resolveUserName
mkBackupDir
writeBackupMetadata
pushd "$DIR" > /dev/null

PM_FLAGS="-f"
if [[ "$SYSTEM_APPS" == "0" ]]; then
    PM_FLAGS="$PM_FLAGS -3"
fi

# Capture installer info first
echo "## Capturing installer metadata"
# We remove -f here to get clean package names without APK paths
# The --user flag is essential to see apps specifically installed in the work profile
$A shell "pm list packages --user $USER_ID -i ${PM_FLAGS/-f/}" | tr -d '\r' > "installers.txt"

# Get the list of packages with their APK paths (-f) and data directory names
PACKAGES=$($A shell "pm list packages --user $USER_ID $PM_FLAGS" | tr -d '\r')

echo "## Pull apps"
: > "permissions.txt"

systemDataDir=$(getSystemDataDir)
systemDeDataDir=$(getSystemDeDataDir)
extAppDataDir=$(getExternalAppDataDir)

# Use a separate file descriptor (3) for the loop input.
# This prevents 'adb shell' inside the loop from consuming the list of packages from stdin.
while IFS= read -r line <&3; do
    [[ -z "$line" ]] && continue

    clean_line="${line#package:}"
    appPath=$(echo "$clean_line" | rev | cut -d "=" -f2- | rev)
    dataDir=$(echo "$clean_line" | rev | cut -d "=" -f1 | rev)
    appDir="${appPath%/*}"

    echo "--- Processing: $dataDir ---"
    # 1. Gracefully terminate the app to commit databases to disk
    $AS "am force-stop --user $USER_ID $dataDir"

    # 2. Capture granted runtime permissions for this package
    dumpPackagePermissions "$dataDir" "permissions.txt"

    echo "Backing up APK..."
    { $AS "$BB tar -cz -C \"$appDir\" ${APP_APK_EXCLUDES[*]} . 2>/dev/null" || [[ $? -eq 1 ]]; } | pv -trab > "app_${dataDir}.tar.gz"
    echo "Backing up CE Data..."
    { $AS "$BB tar -cz -C \"$systemDataDir/$dataDir\" ${APP_DATA_EXCLUDES[*]} . 2>/dev/null" || [[ $? -eq 1 ]]; } | pv -trab > "data_${dataDir}.tar.gz"

    if $AS "[ -d \"$systemDeDataDir/$dataDir\" ] && [ -n \"\$($BB ls -A \"$systemDeDataDir/$dataDir\" 2>/dev/null)\" ]" 2>/dev/null; then
        echo "Backing up DE Data..."
        { $AS "$BB tar -cz -C \"$systemDeDataDir/$dataDir\" ${APP_DATA_EXCLUDES[*]} . 2>/dev/null" || [[ $? -eq 1 ]]; } | pv -trab > "data_de_${dataDir}.tar.gz"
    fi

    if [[ "$EXTERNAL_DATA" == "1" ]]; then
        if $AS "[ -d \"$extAppDataDir/$dataDir\" ] && [ -n \"\$($BB ls -A \"$extAppDataDir/$dataDir\" 2>/dev/null)\" ]" 2>/dev/null; then
            echo "Backing up External Data..."
            { $AS "$BB tar -cz -C \"$extAppDataDir/$dataDir\" ${EXT_DATA_EXCLUDES[*]} . 2>/dev/null" || [[ $? -eq 1 ]]; } | pv -trab > "extdata_${dataDir}.tar.gz"
        fi
    fi

done 3< <(printf '%s\n' "$PACKAGES")

cleanup

popd > /dev/null
