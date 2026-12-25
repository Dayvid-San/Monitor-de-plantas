// Copie este arquivo para "plant_config.h" (gitignored) e ajuste para o seu
// hardware. Cada entrada de PLANT_CHANNELS corresponde a UMA planta cadastrada
// no dashboard com o mesmo device_id (Kconfig PLANT_DEVICE_ID) e o mesmo
// "channel" number.
#pragma once

#include "driver/gpio.h"
#include "esp_adc/adc_oneshot.h"

typedef struct {
    int channel;                 // precisa bater com o "channel" cadastrado no dashboard
    adc_channel_t soil_adc_channel;
    adc_channel_t light_adc_channel; // LDR desta planta; repita o canal para plantas que dividem um sensor
    gpio_num_t pump_gpio;
    gpio_num_t lamp_gpio;        // relé da lâmpada desta planta; GPIO_NUM_NC = sem lâmpada
    int moisture_min_pct;        // abaixo disso, liga a bomba (se auto_water estiver ativo)
    int moisture_max_pct;        // ao atingir isso (ou o tempo máximo), desliga a bomba
    int pump_max_seconds;        // trava de segurança: nunca rega mais que isso de uma vez
    int soil_raw_dry;            // calibração inicial do sensor de umidade (leitura bruta 0-4095):
    int soil_raw_wet;            // seco ao ar e em água. A calibração feita no dashboard tem prioridade.
} plant_channel_t;

// 1 = relé aciona em nível alto, 0 = módulo relé ativo em nível baixo (comum em módulos baratos)
#define PUMP_ACTIVE_LEVEL 0
#define LAMP_ACTIVE_LEVEL 0

static const plant_channel_t PLANT_CHANNELS[] = {
    {
        .channel = 0,
        .soil_adc_channel = ADC_CHANNEL_0,   // GPIO36 (VP) no devkit ESP32 típico
        .light_adc_channel = ADC_CHANNEL_6,  // GPIO34
        .pump_gpio = GPIO_NUM_25,
        .lamp_gpio = GPIO_NUM_18,
        .moisture_min_pct = 30,
        .moisture_max_pct = 60,
        .pump_max_seconds = 8,
        .soil_raw_dry = 2800,
        .soil_raw_wet = 1200,
    },
    {
        .channel = 1,
        .soil_adc_channel = ADC_CHANNEL_3,   // GPIO39 (VN)
        .light_adc_channel = ADC_CHANNEL_7,  // GPIO35
        .pump_gpio = GPIO_NUM_26,
        .lamp_gpio = GPIO_NUM_19,
        .moisture_min_pct = 30,
        .moisture_max_pct = 60,
        .pump_max_seconds = 8,
        .soil_raw_dry = 2800,
        .soil_raw_wet = 1200,
    },
    // Adicione mais plantas aqui. Há 6 pinos ADC1 (GPIO32-36 e 39): com umidade e luz
    // próprias cabem 3 plantas por ESP32; dividindo um único LDR, cabem 5.
};
#define PLANT_CHANNEL_COUNT (sizeof(PLANT_CHANNELS) / sizeof(PLANT_CHANNELS[0]))

// Sensor compartilhado por todas as plantas deste nó.
#define DHT22_GPIO       GPIO_NUM_4

// Intervalo mínimo entre regas de uma mesma planta, mesmo que a umidade
// volte a cair rápido — evita encharcar o vaso.
#define PUMP_COOLDOWN_SEC (15 * 60)
