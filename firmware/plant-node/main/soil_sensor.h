#pragma once
#include "esp_err.h"
#include "esp_adc/adc_oneshot.h"

esp_err_t soil_sensor_init(void);

// Leitura bruta (0-4095, média de algumas amostras) de um sensor de umidade ou LDR, ou -1 em erro
// ou se o vaso não tem o sensor (NO_SENSOR).
int sensor_read_raw(adc_channel_t channel);

// Converte a leitura bruta em % (0-100) dados os brutos calibrados de 0% e de 100%.
// Funciona nos dois sentidos (sensor capacitivo: seco = bruto MAIOR). -1 se raw for inválido.
int sensor_raw_to_pct(int raw, int raw_0, int raw_100);
