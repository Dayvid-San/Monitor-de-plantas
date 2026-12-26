#!/usr/bin/env bash
# Rede Wi-Fi de emergência no computador do servidor.
#
# Com o monitor rodando, se o roteador de casa sumir (apagão, defeito), este computador cria
# sozinho uma rede com o MESMO nome, senha e IP que tinha em casa. Assim os ESP32 e os celulares
# entram nela sem mudar nada, e o painel continua no endereço de sempre. Quando o roteador volta,
# tudo volta ao normal. Se só a internet cair, nada muda: a rede de casa continua funcionando.
#
# Usa só o NetworkManager (Debian, Mint, Ubuntu, Arch e derivados). Roda como root, pelo
# horta-wifi.service. Guia: doc/sem-energia-ou-internet.md
#
# Opcional, em /etc/horta-wifi.env, para computador ligado ao roteador por cabo e que nunca
# usou o Wi-Fi de casa: HORTA_SSID e HORTA_SENHA.
set -uo pipefail

PORT="${PORT:-3000}"                       # porta do monitor
TICK="${HORTA_TICK:-10}"                   # segundos entre verificações
MISSES_TO_START="${HORTA_MISSES:-6}"       # ~1 min sem roteador; menos que os 3 min do ESP32
RETRY_HOME="${HORTA_RETRY_HOME:-600}"      # com a rede no ar, de quanto em quanto tempo procurar o roteador
STATE_DIR="${STATE_DIRECTORY:-/var/lib/horta-wifi}"
STATE="$STATE_DIR/casa"
HOTSPOT="horta-emergencia"

log() { echo "[horta-wifi] $*"; }

app_running() { (exec 3<>"/dev/tcp/127.0.0.1/$PORT") 2>/dev/null; }

wifi_device() { nmcli -t -f DEVICE,TYPE device | awk -F: '$2 == "wifi" { print $1; exit }'; }

hotspot_up() { grep -qx "$HOTSPOT" < <(nmcli -t -f NAME connection show --active); }

# Imprime "interface gateway" da rota padrão se o roteador responde. Vale também para cabo.
router() {
  local dev gw
  read -r gw dev < <(ip -4 route show default |
    awk '{ for (i = 1; i < NF; i++) { if ($i == "via") g = $(i+1); if ($i == "dev") d = $(i+1) } if (g && d) { print g, d; exit } }')
  [ -n "${gw:-}" ] && [ -n "${dev:-}" ] || return 1
  # há roteador que não responde ping: basta ele ter respondido ao ARP
  ping -c 1 -W 2 -I "$dev" "$gw" >/dev/null 2>&1 || grep -q lladdr < <(ip neigh show to "$gw" dev "$dev") || return 1
  echo "$dev $gw"
}

# Guarda como é a rede de casa enquanto ela funciona, para poder imitá-la (até depois de reiniciar).
remember_home() {
  local dev=$1 addr uuid old_uuid=""
  addr=$(ip -4 -o address show dev "$dev" scope global | awk '{ print $4; exit }')
  [ -n "$addr" ] || return
  [ -r "$STATE" ] && old_uuid=$(sed -n 2p "$STATE")
  uuid=$(nmcli -t -f UUID,TYPE connection show --active | awk -F: '$2 == "802-11-wireless" { print $1; exit }')
  printf '%s\n%s\n' "$addr" "${uuid:-$old_uuid}" >"$STATE.tmp" || return
  if cmp -s "$STATE.tmp" "$STATE"; then rm -f "$STATE.tmp"; else
    mv "$STATE.tmp" "$STATE"
    log "rede de casa: $addr"
  fi
}

start_hotspot() {
  local dev addr uuid ssid pass
  dev=$(wifi_device)
  [ -n "$dev" ] || { log "este computador não tem placa Wi-Fi"; return 1; }
  [ "$(nmcli -g WIFI-PROPERTIES.AP device show "$dev")" = yes ] || { log "a placa $dev não consegue criar redes"; return 1; }
  command -v dnsmasq >/dev/null || [ -x /usr/sbin/dnsmasq ] || { log "falta o dnsmasq (Debian e Mint: dnsmasq-base; Arch: dnsmasq)"; return 1; }
  [ -r "$STATE" ] || { log "ainda não conheço a rede de casa; ligue o computador a ela uma vez"; return 1; }
  addr=$(sed -n 1p "$STATE")
  uuid=$(sed -n 2p "$STATE")
  ssid="${HORTA_SSID:-}"
  pass="${HORTA_SENHA:-}"
  if [ -z "$ssid" ] && [ -n "$uuid" ]; then
    ssid=$(nmcli -e no -g 802-11-wireless.ssid connection show "$uuid" 2>/dev/null)
    pass=$(nmcli -e no -s -g 802-11-wireless-security.psk connection show "$uuid" 2>/dev/null)
  fi
  [ -n "$ssid" ] && [ ${#pass} -ge 8 ] || { log "não sei o nome ou a senha do Wi-Fi de casa; preencha /etc/horta-wifi.env"; return 1; }

  log "roteador fora do ar: criando a rede \"$ssid\" em $addr"
  nmcli connection delete "$HOTSPOT" >/dev/null 2>&1
  # banda bg (2,4 GHz) e WPA2: é o que o ESP32 enxerga
  if ! nmcli connection add type wifi con-name "$HOTSPOT" ifname "$dev" autoconnect no ssid "$ssid" \
    802-11-wireless.mode ap 802-11-wireless.band bg \
    802-11-wireless-security.key-mgmt wpa-psk 802-11-wireless-security.proto rsn \
    802-11-wireless-security.pairwise ccmp 802-11-wireless-security.group ccmp \
    802-11-wireless-security.psk "$pass" \
    ipv4.method shared ipv4.addresses "$addr" ipv6.method disabled >/dev/null ||
    ! nmcli connection up "$HOTSPOT" >/dev/null; then
    stop_hotspot
    return 1
  fi
}

# Apaga também o perfil: a senha não fica guardada duas vezes.
stop_hotspot() {
  nmcli connection down "$HOTSPOT" >/dev/null 2>&1
  nmcli connection delete "$HOTSPOT" >/dev/null 2>&1
}

# A placa não procura redes enquanto cria uma, e o roteador tem o mesmo nome: para saber se ele
# voltou é preciso sair do ar por alguns segundos. Os ESP32 reconectam sozinhos.
home_is_back() {
  local uuid
  uuid=$(sed -n 2p "$STATE")
  stop_hotspot
  if [ -n "$uuid" ]; then
    sleep "${HORTA_SCAN_WAIT:-3}"
    nmcli device wifi rescan >/dev/null 2>&1
    sleep "${HORTA_SCAN_WAIT:-3}"
    nmcli --wait 20 connection up "$uuid" >/dev/null 2>&1
  fi
  router >/dev/null
}

main() {
  local misses=0 next_try=0 found
  mkdir -p "$STATE_DIR"
  trap 'hotspot_up && stop_hotspot; exit 0' TERM INT
  stop_hotspot # sobra de uma queda de energia
  while true; do
    if hotspot_up; then
      if ! app_running; then
        misses=$((misses + 1)) # uma reinicialização rápida do monitor não derruba a rede
        if [ "$misses" -ge "$MISSES_TO_START" ]; then
          log "monitor parado: fechando a rede de emergência"
          stop_hotspot
          misses=0
        fi
      elif router >/dev/null; then
        log "rede de casa de volta pelo cabo"
        stop_hotspot
        misses=0
      elif [ "$SECONDS" -ge "$next_try" ]; then
        misses=0
        if home_is_back; then log "roteador de volta"; else start_hotspot; fi
        next_try=$((SECONDS + RETRY_HOME))
      else
        misses=0
      fi
    elif found=$(router); then
      misses=0
      remember_home "${found% *}"
    elif app_running; then
      misses=$((misses + 1))
      if [ "$misses" -ge "$MISSES_TO_START" ]; then
        start_hotspot
        misses=0
        next_try=$((SECONDS + RETRY_HOME))
      fi
    else
      misses=0
    fi
    sleep "$TICK" &
    wait $! # assim o systemd consegue parar o serviço na hora
  done
}

main
