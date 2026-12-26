#!/bin/sh
# Liga o ESP32 virtual. A memória flash fica em /dados, então os ajustes sobrevivem a "apagões"
# (docker compose restart esp32), como no aparelho.
set -e
BACKEND=${BACKEND:-backend:3000}
MUNDO=${MUNDO:-mundo:8090}
socat TCP-LISTEN:3000,fork,reuseaddr "TCP:$BACKEND" 2>/dev/null &
socat TCP-LISTEN:8090,fork,reuseaddr "TCP:$MUNDO" 2>/dev/null &

mkdir -p /dados
new=$(sha256sum /build/flash.bin | cut -d' ' -f1)
if [ "$new" != "$(cat /dados/versao 2>/dev/null)" ]; then # programa novo: regrava do zero
    cp /build/flash.bin /dados/flash.bin
    echo "$new" > /dados/versao
fi
exec qemu-system-xtensa -nographic -machine esp32 \
    -drive file=/dados/flash.bin,if=mtd,format=raw \
    -nic user,model=open_eth,hostfwd=tcp::8081-:80
