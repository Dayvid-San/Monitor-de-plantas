# ESP32 virtual: compila o firmware/plant-node de verdade com o ESP-IDF e o roda no emulador QEMU
# da Espressif. Build a partir da raiz do repositório.
FROM espressif/idf:v5.3.2
RUN apt-get update \
 && apt-get install -y --no-install-recommends libslirp0 libpixman-1-0 libsdl2-2.0-0 libglib2.0-0 socat \
 && rm -rf /var/lib/apt/lists/* \
 && . $IDF_PATH/export.sh && python $IDF_PATH/tools/idf_tools.py install qemu-xtensa
COPY firmware/plant-node /src/plant-node
COPY simulador/esp32 /src/sim
RUN sh /src/sim/montar.sh /src/plant-node /build \
 && . $IDF_PATH/export.sh && cd /build && idf.py build \
 && cd build && esptool.py --chip esp32 merge_bin --fill-flash-size 4MB -o /build/flash.bin @flash_args
CMD ["sh", "/src/sim/ligar.sh"]
