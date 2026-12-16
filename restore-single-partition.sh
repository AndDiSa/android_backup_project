#!/bin/bash
# License; Apache-2
# anddisa@gmail.com 2019/12

curr_dir="$(dirname "$0")"
# shellcheck source=functions.sh
. "$curr_dir/functions.sh"

set -e   # fail early
trap cleanup EXIT

graceful=false
POSITIONAL=()

while [[ $# -gt 0 ]]; do
    case "$1" in
        help|-h|--help)
            echo "Usage: $0 [--stop-runtime|--no-graceful|--graceful] [--rate-limit <rate>|--no-rate-limit] <path to image> <partition name>"
            exit 0
            ;;
        --graceful|--gracefull)
            graceful=true
            ;;
        --no-graceful|--no-gracefull|--stop-runtime)
            graceful=false
            ;;
        --rate-limit)
            shift
            RATE_LIMIT="$1"
            ;;
        --no-rate-limit)
            RATE_LIMIT=""
            ;;
        -*)
            echo "Unknown argument $1"
            exit 1
            ;;
        *)
            POSITIONAL+=("$1")
            ;;
    esac
    shift
done

if [[ ${#POSITIONAL[@]} -ne 2 ]]; then
    echo "Usage: $0 [--stop-runtime|--graceful] [--rate-limit <rate>|--no-rate-limit] <path to image> <partition name>"
    exit 1
fi

IMAGE_FILE="${POSITIONAL[0]}"
PART_NAME="${POSITIONAL[1]}"

if [[ ! -f "$IMAGE_FILE" ]]; then
    echo "Error: Image file '$IMAGE_FILE' does not exist!"
    exit 2
fi

checkPrerequisites

updateBusybox

lookForAdbDevice

checkRootType

pushBusybox

PARTITION="/dev/block/by-name/$PART_NAME"
if ! $AS "[ -e \"$PARTITION\" ]" 2>/dev/null; then
    echo "Error: Target partition '$PARTITION' not found on device!"
    exit 3
fi

if $graceful; then
    stopAllApps
    echo "WARNING: Partition image restore requested with --graceful."
    echo "Flashing a live mounted filesystem may result in severe corruption!"
    sleep 5
else
    stopRuntime
fi

echo "Restoring partition image ..."
echo "writing $IMAGE_FILE to $PARTITION ..."
PV_CMD="pv -trab"
rl_flag=$(getRateLimitPvFlag)
[[ -n "$rl_flag" ]] && PV_CMD="pv -trab $rl_flag"

if [[ "$IMAGE_FILE" == *.gz ]]; then
    zcat "$IMAGE_FILE" | $PV_CMD | $AS "$BB dd of=$PARTITION bs=4096 2>/dev/null"
else
    cat "$IMAGE_FILE" | $PV_CMD | $AS "$BB dd of=$PARTITION bs=4096 2>/dev/null"
fi

$AS "sync" 2>/dev/null || :

cleanup

