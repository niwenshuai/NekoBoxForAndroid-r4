#!/system/bin/sh
set -eu
umask 077

binary=$1
remote=$2
remote_port=$3
local_port=$4
app_pid=$5
lease=$6
iface=$7
source_port=$8

# Read the key from stdin so it is kept out of the process arguments.
IFS= read -r key
[ "$(id -u)" = 0 ] || { printf 'ERROR ROOT\n'; exit 1; }
if [ -z "$iface" ]; then
    iface=$(dumpsys connectivity | awk '
    /^Active default network: / { network = "network{" $4 "}" }
    !found && network && index($0, network) && match($0, /InterfaceName: [A-Za-z0-9_.-]+/) {
        print substr($0, RSTART + 15, RLENGTH - 15)
        found = 1
    }')
fi
case "$iface" in ''|tun*|dummy*|lo|*[!A-Za-z0-9_.-]*) printf 'ERROR NETWORK\n'; exit 1 ;; esac
case "$remote" in
    *:*)
        family=-6
        firewall=/system/bin/ip6tables
        endpoint="[$remote]:$remote_port"
        ;;
    *)
        family=-4
        firewall=/system/bin/iptables
        endpoint="$remote:$remote_port"
        ;;
esac
source_ip=$(ip "$family" route get "$remote" oif "$iface" |
    awk '{for(i=1;i<NF;i++) if($i=="src"){print $(i+1);exit}}')
[ -n "$source_ip" ] || { printf 'ERROR NETWORK\n'; exit 1; }

parent=/data/nekobox-udp2raw
mkdir -p "$parent"
chmod 700 "$parent"
session=$(mktemp -d "$parent/session.XXXXXXXX")
child=
reaped=false
cleanup() {
    if [ -n "$child" ]; then
        if ! "$reaped"; then
            kill "$child" 2>/dev/null || true
            wait "$child" 2>/dev/null || true
        fi
        # Also remove the child's exact rule when SIGKILL prevented its native cleanup.
        "$firewall" -w 5 -D INPUT -i "$iface" -p tcp -s "$remote" \
            --sport "$remote_port" --dport "$source_port" \
            -m comment --comment "nekobox-udp2raw-$child" -j DROP 2>/dev/null || true
    fi
    rm -f "$session/config" "$session/log"
    rmdir "$session" 2>/dev/null || true
}
trap cleanup EXIT
trap 'exit 0' TERM HUP INT
{
    printf '%s\n' '-c' "-l 127.0.0.1:$local_port" "-r $endpoint" "-k $key"
    printf '%s\n' '--raw-mode faketcp' '--cipher-mode aes128cfb' '--auth-mode hmac_sha1'
    printf '%s\n' '--fix-gro' '--disable-color' "--dev $iface"
    printf '%s\n' "--source-ip $source_ip" "--source-port $source_port"
} >"$session/config"
unset key
NEKO_UDP2RAW_OWNER_PID="$app_pid" NEKO_UDP2RAW_SESSION="$session" NEKO_UDP2RAW_LEASE="$lease" \
    "$binary" --conf-file "$session/config" >"$session/log" 2>&1 </dev/null &
child=$!
check=0
while [ "$check" -lt 120 ]; do
    if ! kill -0 "$child" 2>/dev/null; then
        printf 'ERROR PROCESS\n'
        exit 1
    fi
    if grep -q 'to client_ready' "$session/log"; then
        printf 'READY\n'
        # Android closes the readiness pipe after reading READY.
        exec >/dev/null 2>&1
        status=0
        wait "$child" || status=$?
        reaped=true
        cleanup
        trap - EXIT
        exit "$status"
    fi
    check=$((check + 1))
    sleep 0.1
done
printf 'ERROR HANDSHAKE\n'
exit 1
