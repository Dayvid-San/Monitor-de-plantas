#!/bin/sh
# Monta o projeto do ESP32 virtual: uma cópia de firmware/plant-node mais as peças do simulador.
# Uso: montar.sh <pasta plant-node> <pasta de saída>
set -e
src=$1 out=$2
sim=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$out/main"
cp "$src/CMakeLists.txt" "$src/sdkconfig.defaults" "$out/"
cp "$src"/main/*.c "$src"/main/*.h "$src"/main/*.html "$src/main/CMakeLists.txt" "$src/main/Kconfig.projbuild" "$out/main/"
cp "$sim/sim.c" "$out/main/"
cat "$sim/sdkconfig.sim" >> "$out/sdkconfig.defaults"

# mesma fiação do exemplo; só as esperas são curtas para dar para assistir
sed -e 's/^#define PUMP_COOLDOWN_SEC .*/#define PUMP_COOLDOWN_SEC 45\n#define LAMP_RECHECK_SEC 60/' \
    "$out/main/plant_config.example.h" > "$out/main/plant_config.h"

sed -i -e 's/SRCS "main.c"/SRCS "sim.c" "main.c"/' -e 's/REQUIRES /REQUIRES esp_eth /' "$out/main/CMakeLists.txt"
wraps=""
for f in wifi_connect_start wifi_is_connected wifi_ap_start wifi_ap_stop wifi_ap_retry_station wifi_ap_has_clients \
         adc_oneshot_new_unit adc_oneshot_config_channel adc_oneshot_read dht22_read pump_set lamp_set; do
    wraps="$wraps \"-Wl,--wrap=$f\""
done
# -u puxa o sim.c para o programa mesmo que o linker ainda não o tenha visto
echo "target_link_libraries(\${COMPONENT_LIB} INTERFACE $wraps \"-u __wrap_pump_set\")" >> "$out/main/CMakeLists.txt"
