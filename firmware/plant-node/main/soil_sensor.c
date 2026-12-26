#include "soil_sensor.h"
#include "plant_config.h"

#include <stdbool.h>
#include "esp_log.h"
#include "soc/soc_caps.h"

static const char *TAG = "soil_sensor";
static adc_oneshot_unit_handle_t s_adc1_handle = NULL;
static bool s_channel_configured[SOC_ADC_MAX_CHANNEL_NUM] = { 0 };

static esp_err_t ensure_channel_configured(adc_channel_t channel)
{
    if ((int)channel < 0) return ESP_OK; // NO_SENSOR
    if (s_channel_configured[channel]) return ESP_OK;

    adc_oneshot_chan_cfg_t chan_cfg = {
        .bitwidth = ADC_BITWIDTH_DEFAULT,
        .atten = ADC_ATTEN_DB_12, // faixa ~0-3.3V, adequada para os sensores usados aqui
    };
    esp_err_t err = adc_oneshot_config_channel(s_adc1_handle, channel, &chan_cfg);
    if (err == ESP_OK) s_channel_configured[channel] = true;
    return err;
}

esp_err_t soil_sensor_init(void)
{
    adc_oneshot_unit_init_cfg_t init_cfg = {
        .unit_id = ADC_UNIT_1,
    };
    esp_err_t err = adc_oneshot_new_unit(&init_cfg, &s_adc1_handle);
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Falha ao iniciar ADC1: %s", esp_err_to_name(err));
        return err;
    }

    for (size_t i = 0; i < PLANT_CHANNEL_COUNT; i++) {
        ESP_ERROR_CHECK(ensure_channel_configured(PLANT_CHANNELS[i].soil_adc_channel));
        ESP_ERROR_CHECK(ensure_channel_configured(PLANT_CHANNELS[i].light_adc_channel));
    }
    return ESP_OK;
}

#define ADC_SAMPLES 8 // média: o ADC do ESP32 oscila bastante de uma leitura para outra

int sensor_read_raw(adc_channel_t channel)
{
    if ((int)channel < 0) return -1; // NO_SENSOR
    int sum = 0;
    for (int i = 0; i < ADC_SAMPLES; i++) {
        int raw = 0;
        esp_err_t err = adc_oneshot_read(s_adc1_handle, channel, &raw);
        if (err != ESP_OK) {
            ESP_LOGW(TAG, "Falha ao ler canal ADC %d: %s", channel, esp_err_to_name(err));
            return -1;
        }
        sum += raw;
    }
    return sum / ADC_SAMPLES;
}

int sensor_raw_to_pct(int raw, int raw_0, int raw_100)
{
    if (raw < 0 || raw_0 == raw_100) return -1;
    int pct = ((raw - raw_0) * 100) / (raw_100 - raw_0);
    if (pct < 0) return 0;
    if (pct > 100) return 100;
    return pct;
}
