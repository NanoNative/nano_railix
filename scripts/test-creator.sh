#!/bin/sh
set -eu

usage() {
    echo "Usage: $0 ClassName[#method]" >&2
    exit 2
}

[ "$#" -eq 1 ] || usage
case "$1" in
    ''|'#'*|*#|*#*#*|*[!a-zA-Z0-9_.#$]*) usage ;;
esac

CDPATH='' cd -- "$(dirname -- "$0")/.."
# Select upstream smoke tests and keep Maven's missing-test check enabled.
exec ./mvnw -pl modules/railix-creator -am test \
    "-Dtest=RailixValueNullContractTest,PeerFramesTest,PeerChannelTest,PrimitiveStepsCreatorProjectE2eTest,$1"
