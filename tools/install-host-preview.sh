#!/usr/bin/env bash
set -euo pipefail

if (( $# != 0 || EUID == 0 )) || [[ $(uname -m) != x86_64 ]]; then
    printf 'Run this installer without arguments as your regular x86_64 desktop user.\n' >&2
    exit 1
fi

if ! command -v pacman >/dev/null || ! command -v omarchy-shell >/dev/null; then
    printf 'This installer requires an Omarchy desktop. See the Linux host guide for other setups.\n' >&2
    exit 1
fi

stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
payload=$(awk '/^__OMAREMOTE_HOST_ARCHIVE__$/ {print NR + 1; exit}' "$0")
[[ -n $payload ]] || { printf 'Missing installer payload.\n' >&2; exit 1; }
tail -n +"$payload" -- "$0" | tar -xz -C "$stage"

python3 "$stage/tools/omaremote-session.py" --check
(cd -- "$stage" && sha256sum --strict --check SHA256SUMS)
omarchy-shell lock status | python3 -c '
import json, sys
state = json.load(sys.stdin)
if state.get("locked") is not False or state.get("secure") is not False:
    sys.exit("Unlock the Omarchy desktop locally, then rerun this installer.")
'

packages=(python-gobject gtk3 grim wtype wl-clipboard ydotool wf-recorder
          gst-plugins-good gst-plugins-bad libnice acl)
if ! pacman -Q -- "${packages[@]}" >/dev/null 2>&1; then
    printf 'Installing missing Omaremote runtime packages with pacman. Review its prompt to continue.\n'
    sudo pacman -S --needed -- "${packages[@]}"
fi

rule=/etc/udev/rules.d/70-omaremote-uinput.rules
legacy_rule='SUBSYSTEM=="misc", KERNEL=="uinput", TAG+="uaccess"'
if [[ ! -c /dev/uinput || ! -w /dev/uinput ]] ||
    [[ -f $rule && ! -L $rule && $(< "$rule") == "$legacy_rule" ]]; then
    printf 'Grant this desktop account persistent access to /dev/uinput for remote input? [y/N] '
    read -r answer
    case $answer in
        y|Y|yes|YES) ;;
        *) printf 'Input setup canceled.\n' >&2; exit 1 ;;
    esac

    modules=/etc/modules-load.d/omaremote-uinput.conf
    printf '%s\n' "uinput" > "$stage/uinput.conf"
    printf '%s\n' "SUBSYSTEM==\"misc\", KERNEL==\"uinput\", RUN+=\"/usr/bin/setfacl -m u:$UID:rw /dev/uinput\"" > "$stage/uinput.rules"

    # Keep owner-managed files intact. Replace only the earlier preview rule.
    if [[ -L $rule || -L $modules ]]; then
        printf 'Refusing to replace a symlink in the Omaremote input configuration.\n' >&2
        exit 1
    fi
    if [[ -e $rule ]] && ! cmp -s -- "$stage/uinput.rules" "$rule" &&
        [[ ! -f $rule || $(< "$rule") != "$legacy_rule" ]]; then
        printf 'Existing input rule differs: %s\n' "$rule" >&2
        exit 1
    fi
    if [[ -e $modules ]] && ! cmp -s -- "$stage/uinput.conf" "$modules"; then
        printf 'Existing module configuration differs: %s\n' "$modules" >&2
        exit 1
    fi
    sudo install -m 0644 -- "$stage/uinput.rules" "$rule"
    sudo install -m 0644 -- "$stage/uinput.conf" "$modules"
    sudo udevadm control --reload-rules
    if [[ ! -c /dev/uinput ]]; then
        sudo modprobe uinput
        udevadm settle
    fi
    sudo /usr/bin/setfacl -m "u:$UID:rw" /dev/uinput
fi
[[ -w /dev/uinput ]] || { printf 'This desktop account still cannot access /dev/uinput.\n' >&2; exit 1; }

systemctl --user daemon-reload
if systemctl --user is-failed --quiet ydotool.service; then
    systemctl --user reset-failed ydotool.service
fi
systemctl --user enable --now ydotool.service
# Probe from the user manager to match the environment of the installed host.
for attempt in {1..10}; do
    if systemd-run --user --quiet --wait --pipe timeout 2s ydotool mousemove -- 0 0 >/dev/null 2>&1; then
        break
    fi
    if (( attempt == 10 )); then
        printf 'The ydotool user service cannot send input. Check its journal and /dev/uinput access.\n' >&2
        exit 1
    fi
    sleep 0.2
done
python3 -c 'import gi; gi.require_version("GstWebRTC", "1.0"); gi.require_version("GstSdp", "1.0"); from gi.repository import GstWebRTC, GstSdp'
for plugin in webrtcbin nicesrc nicesink h264parse rtph264pay; do
    gst-inspect-1.0 "$plugin" >/dev/null
done

adapter_ready() {
    python3 "$stage/tools/omaremote-lock-adapter.py" --check-ready
}
if ! adapter_ready; then
    printf 'Enable the Omaremote lock integration? It preserves your previous locker and saves a configuration backup. [y/N] '
    read -r answer
    case $answer in
        y|Y|yes|YES) ;;
        *) printf 'Setup canceled before installing the Omaremote host.\n'; exit 1 ;;
    esac
fi

bash "$stage/bin/omaremote-host" install-prebuilt
if ! adapter_ready; then
    python3 "$HOME/.local/lib/omaremote/omaremote-lock-adapter.py" --install
fi
adapter_ready || { printf 'The native lock adapter did not become ready.\n' >&2; exit 1; }
for attempt in {1..15}; do
    if systemctl --user is-active --quiet omaremote-host.service &&
        systemctl --user is-active --quiet omaremote-auth.service &&
        ss -H -ltn 'sport = :47991' | awk '$4 == "0.0.0.0:47991" { found=1 } END { exit !found }'; then
        break
    fi
    if (( attempt == 15 )); then
        printf 'Omaremote did not start listening on port 47991. Open Omaremote Host or check its user service journal.\n' >&2
        exit 1
    fi
    sleep 1
done

printf '\nOmaremote is listening. In the Android app, enter an address the phone can reach:\n'
ip -o -4 addr show up scope global | awk '$2 !~ /^docker[0-9]*$/ { split($4, address, "/"); printf "  %s:47991 (%s)\n", address[1], $2 }'
printf 'Sign in with your Linux account (%s).\n' "$(id -un)"
printf '\nIf a firewall blocks the phone, allow inbound TCP 47991 on the trusted network.\n'
lan_interface=$(ip -4 route show table main default | awk '
    /^default/ { for (i=1; i<NF; i++) if ($i=="dev" && $(i+1)!="tailscale0") print $(i+1) }
' | sort -u)
if [[ -n $lan_interface && $lan_interface != *$'\n'* ]]; then
    mapfile -t lan_networks < <(ip -o -4 addr show dev "$lan_interface" scope global | python3 -c '
import ipaddress, sys
networks = {ipaddress.IPv4Interface(line.split()[3]).network for line in sys.stdin}
for network in sorted(networks):
    if 0 < network.prefixlen < 32:
        print(network)
')
    for network in "${lan_networks[@]}"; do
        printf 'Same LAN, if it is trusted and UFW is active (%s):\n' "$network"
        printf '  sudo ufw allow in on %q from %s to any port 47991 proto tcp\n' "$lan_interface" "$network"
    done
    if (( ${#lan_networks[@]} == 1 )) && [[ -t 0 ]] && command -v ufw >/dev/null; then
        network=${lan_networks[0]}
        printf 'Allow devices on %s (%s) to connect through active UFW? [y/N] ' "$network" "$lan_interface"
        if read -r answer; then
            case "$answer" in
                y|Y|yes|YES)
                    if status=$(sudo env LC_ALL=C ufw status) && [[ $status == "Status: active"$'\n'* || $status == "Status: active" ]]; then
                        if ! sudo ufw allow in on "$lan_interface" from "$network" to any port 47991 proto tcp; then
                            printf 'Could not add the UFW rule. Use the command above after reviewing your firewall.\n' >&2
                        fi
                    else
                        printf 'Could not confirm UFW is active. Firewall settings were left as they are.\n'
                    fi
                    ;;
            esac
        fi
    fi
fi
cat <<'FIREWALL'

Different subnet or VLAN: replace PHONE_SUBNET with the trusted network the
phone connects from. Allow the same traffic through the router if it filters
between VLANs.

  sudo ufw allow from PHONE_SUBNET to any port 47991 proto tcp

Tailscale: connect to the workstation's Tailscale IP (tailscale ip -4).
Allow the phone to reach TCP 47991 in your tailnet policy. If the host
firewall filters Tailscale traffic, scope its rule to the phone's Tailscale
IP and the tailscale0 interface.

  sudo ufw allow in on tailscale0 from PHONE_TAILSCALE_IP to any port 47991 proto tcp

On systems using another firewall, add the equivalent rule there.
FIREWALL
exit 0
