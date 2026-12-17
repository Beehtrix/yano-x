# Yano X app-chain commands (ADR-064 D8): the JVM distribution adds these to Yano's launcher.
appchain_usage() {
    cat <<'EOF'
Usage: ./yano.sh appchain <command> [args...]

App-chain commands come from the app-chain tooling in the Yano X
distribution, which was not found here. Install the release-matched Yano X
JVM distribution; advanced users may set YANO_APPCHAIN_CLI.
EOF
}

appchain_cli() {
    local configured="${YANO_APPCHAIN_CLI:-}"
    local candidate

    if [ -n "$configured" ]; then
        case "$configured" in
            /*) ;;
            *) configured="$CALLER_DIR/$configured" ;;
        esac
        if [ ! -x "$configured" ]; then
            echo "Error: YANO_APPCHAIN_CLI is not executable: $configured" >&2
            exit 1
        fi
        printf '%s\n' "$configured"
        return
    fi

    candidate="$YANO_ROOT/tools/yano-appchain/bin/yano-appchain"
    if [ ! -x "$candidate" ]; then
        echo "Error: This app-chain command requires version-matched app-chain tooling." >&2
        echo "Install the release-matched Yano X JVM distribution/tooling archive." >&2
        echo "Advanced users may set YANO_APPCHAIN_CLI." >&2
        exit 1
    fi
    printf '%s\n' "$candidate"
}

# The tooling owns the command list, so help always matches the installed
# commands; without the tooling, explain where the commands come from. An
# explicit YANO_APPCHAIN_CLI that cannot run reports its own error.
appchain_help() {
    local cli
    if [ -n "${YANO_APPCHAIN_CLI:-}" ]; then
        cli="$(appchain_cli)" || exit 1
        cd "$CALLER_DIR"
        exec "$cli" help
    fi
    if cli="$(appchain_cli 2>/dev/null)"; then
        cd "$CALLER_DIR"
        exec "$cli" help
    fi
    appchain_usage
    exit 0
}

# ADR-068 D7: the offline cutover tool runs from the node's own yano.jar, so a report, a plan and a marker name
# the build the node will start with.
appchain_cutover() {
    shift
    if [ ! -f "$YANO_ROOT/yano.jar" ]; then
        echo "Error: yano.jar not found under $YANO_ROOT; the cutover tool runs from it." >&2
        exit 1
    fi
    cd "$CALLER_DIR"
    exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" ${JAVA_OPTS:-} -cp "$YANO_ROOT/yano.jar" \
        org.yanoproject.x.framework.runtime.appchain.AppChainCutover "$@"
}

# ADR-076 D8: appchain history runs the app-chain tooling with the node's own yano.jar after it on the classpath:
# RocksDB and the MPF RocksDB store ship once, in yano.jar; the archive's pure-Java ZSTD codec is in tools/lib. D7:
# the s3 and file store bundles, installed or optional, come last, so an archive can be read from a bucket
# (--store s3) or a file store (--store-dir).
appchain_history() {
    local lib="$YANO_ROOT/tools/lib"
    if [ ! -f "$YANO_ROOT/yano.jar" ] || [ ! -d "$lib" ]; then
        echo "Error: appchain history needs the Yano X JVM distribution (yano.jar and tools/lib under $YANO_ROOT)." >&2
        exit 1
    fi
    local classpath="$lib/*:$YANO_ROOT/yano.jar" store bundle
    for store in yano-x-objectstore-s3 yano-x-publication-file; do
        for bundle in "$YANO_ROOT"/plugins/"$store"-bundle-*.jar "$YANO_ROOT"/optional-plugins/"$store"-bundle-*.jar; do
            if [ -f "$bundle" ]; then
                classpath="$classpath:$bundle"
                break
            fi
        done
    done
    cd "$CALLER_DIR"
    exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" ${JAVA_OPTS:--Xmx4g} -cp "$classpath" \
        org.yanoproject.x.appchain.cli.AppChainCli "$@"
}

dispatch_appchain() {
    shift
    if [ "$#" -eq 0 ]; then
        appchain_help
    fi
    case "$1" in
        help|-h|--help)
            appchain_help
            ;;
        cutover)
            appchain_cutover "$@"
            ;;
        history)
            appchain_history "$@"
            ;;
    esac
    local cli
    cli="$(appchain_cli)"
    cd "$CALLER_DIR"
    exec "$cli" "$@"
}
