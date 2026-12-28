#!/bin/sh
set -eu

CDPATH='' cd -- "$(dirname -- "$0")/.."
ROOT=$PWD

case "${1-}" in
    --suite)
        suite=${2:?Expected java, editor, journeys or mobile}
        shift 2
        # Run these desktop classes alongside the shorter mobile suite.
        moved='**/RailixCreatorDataFlowBrowserIT.java,**/RailixCreatorRoutingBrowserIT.java'
        case "$suite" in
            java) exec ./mvnw "$@" clean test ;;
            editor) set -- "$@" '-Drailix.desktop.tests=**/Creator*BrowserIT.java' ;;
            journeys) set -- "$@" "-Dfailsafe.excludes=**/Creator*BrowserIT.java,$moved" ;;
            mobile)
                # Build the actual launcher once. Keep the package and soak tests serial.
                ./mvnw "$@" clean package -DskipTests
                exec ./mvnw "$@" test-compile "-Drailix.desktop.tests=$moved" \
                    failsafe:integration-test@package-and-soak failsafe:verify@package-and-soak \
                    failsafe:integration-test@mobile-browser failsafe:verify@mobile-browser \
                    failsafe:integration-test@desktop-browser failsafe:verify@desktop-browser
                ;;
            *) echo "Unknown suite: $suite" >&2; exit 2 ;;
        esac
        exec ./mvnw "$@" clean test-compile \
            failsafe:integration-test@desktop-browser failsafe:verify@desktop-browser
        ;;
    --aggregate)
        shift
        for suite in java editor journeys mobile; do
            part="modules/railix-creator/target/coverage-parts/coverage-$suite"
            if [ ! -d "$part" ] || [ -z "$(find "$part" -name 'jacoco*.exec' -type f -size +0c -print)" ]; then
                echo "Missing coverage for $suite" >&2
                exit 1
            fi
        done
        ./mvnw "$@" process-classes jacoco:report-aggregate@coverage-aggregate
        ;;
    *) ./mvnw "$@" clean verify ;;
esac

REPORT="$ROOT/modules/railix-creator/target/site/jacoco-aggregate/jacoco.csv"
COVERAGE_SUMMARY=$(awk -F, '
NR > 1 { lm += $8; lc += $9; bm += $6; bc += $7 }
END {
    printf "Authored Java coverage: lines %.2f%% (%d/%d), branches %.2f%% (%d/%d)\n", \
        100 * lc / (lm + lc), lc, lm + lc, 100 * bc / (bm + bc), bc, bm + bc
}
' "$REPORT")
printf '%s\n' "$COVERAGE_SUMMARY"
printf 'Report: %s\n' "$ROOT/modules/railix-creator/target/site/jacoco-aggregate/index.html"

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    {
        printf '## Coverage (advisory)\n\n%s\n\n' "$COVERAGE_SUMMARY"
        printf '%s\n\n' 'Standard-library coverage is underreported because runtime-pruned provider classes differ from the originals analysed by JaCoCo.'
        printf '%s\n' 'Download the coverage-report artifact for the full HTML report.'
    } >> "$GITHUB_STEP_SUMMARY"
fi
