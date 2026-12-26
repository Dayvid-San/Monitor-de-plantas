// Só existe no simulador. O programa da horta é o mesmo que vai para o ESP32 de verdade; aqui o
// linker (-Wl,--wrap) troca o que o emulador QEMU não tem: Wi-Fi (vira Ethernet), sensores, bomba e
// lâmpada. Tudo isso conversa com o "mundo" simulado (simulador/mundo/mundo.py).
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "driver/gpio.h"
#include "esp_adc/adc_oneshot.h"
#include "esp_eth.h"
#include "esp_event.h"
#include "esp_http_client.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs_flash.h"
#include "dht22.h"

static const char *TAG = "simulador";

#define WORLD_URL "http://10.0.2.2:8090/esp" // 10.0.2.2 = o computador, visto de dentro do QEMU
#define ADC_CHANNELS 8

static volatile bool s_wifi = true, s_ap, s_world_seen;
static volatile int s_adc[ADC_CHANNELS];
static volatile float s_temp = 23, s_hum = 55;
static volatile uint64_t s_outputs; // um bit por GPIO ligado

static void set_output(gpio_num_t gpio, bool on)
{
    if (gpio == GPIO_NUM_NC) return;
    if (on) s_outputs |= 1ULL << gpio;
    else s_outputs &= ~(1ULL << gpio);
}

// Conta o que está ligado e recebe de volta: "wifi temp umidade adc0 ... adc7".
static void sync_world(void)
{
    char url[96];
    snprintf(url, sizeof(url), WORLD_URL "?on=%llu&ap=%d", (unsigned long long)s_outputs, s_ap);
    esp_http_client_config_t config = { .url = url, .timeout_ms = 2000 };
    esp_http_client_handle_t client = esp_http_client_init(&config);
    char body[128] = "";
    if (esp_http_client_open(client, 0) == ESP_OK && esp_http_client_fetch_headers(client) >= 0 &&
        esp_http_client_read_response(client, body, sizeof(body) - 1) > 0) {
        int wifi, a[ADC_CHANNELS];
        float temp, hum;
        if (sscanf(body, "%d %f %f %d %d %d %d %d %d %d %d", &wifi, &temp, &hum,
                   &a[0], &a[1], &a[2], &a[3], &a[4], &a[5], &a[6], &a[7]) == 11) {
            s_wifi = wifi != 0;
            s_temp = temp;
            s_hum = hum;
            for (int i = 0; i < ADC_CHANNELS; i++) s_adc[i] = a[i];
            s_world_seen = true;
        }
    }
    esp_http_client_cleanup(client);
}

static void world_task(void *arg)
{
    while (1) {
        sync_world();
        vTaskDelay(pdMS_TO_TICKS(400));
    }
}

esp_err_t __wrap_wifi_connect_start(const char *ssid, const char *password)
{
    esp_err_t err = nvs_flash_init(); // o wifi_connect.c de verdade também faz isto
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        err = nvs_flash_init();
    }
    ESP_ERROR_CHECK(err);
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());

    esp_netif_config_t netif_config = ESP_NETIF_DEFAULT_ETH();
    esp_netif_t *netif = esp_netif_new(&netif_config);
    eth_mac_config_t mac_config = ETH_MAC_DEFAULT_CONFIG();
    eth_phy_config_t phy_config = ETH_PHY_DEFAULT_CONFIG();
    phy_config.autonego_timeout_ms = 100;
    esp_eth_config_t eth_config = ETH_DEFAULT_CONFIG(esp_eth_mac_new_openeth(&mac_config),
                                                     esp_eth_phy_new_dp83848(&phy_config));
    esp_eth_handle_t eth = NULL;
    ESP_ERROR_CHECK(esp_eth_driver_install(&eth_config, &eth));
    ESP_ERROR_CHECK(esp_netif_attach(netif, esp_eth_new_netif_glue(eth)));
    ESP_ERROR_CHECK(esp_eth_start(eth));

    // espera o mundo responder, para a primeira leitura já ter valores
    for (int i = 0; i < 60 && !s_world_seen; i++) {
        vTaskDelay(pdMS_TO_TICKS(500));
        sync_world();
    }
    if (!s_world_seen) ESP_LOGE(TAG, "O mundo simulado não respondeu em %s", WORLD_URL);
    xTaskCreate(world_task, "mundo", 4096, NULL, 5, NULL);
    return s_world_seen ? ESP_OK : ESP_ERR_TIMEOUT;
}

bool __wrap_wifi_is_connected(void) { return s_wifi; }

esp_err_t __wrap_wifi_ap_start(const char *password)
{
    s_ap = true;
    ESP_LOGW(TAG, "Rede de emergência \"Horta-SIM\" no ar (no simulador: http://localhost:8081)");
    return ESP_OK;
}

void __wrap_wifi_ap_stop(void) { s_ap = false; }
void __wrap_wifi_ap_retry_station(void) {}
bool __wrap_wifi_ap_has_clients(void) { return false; }

esp_err_t __wrap_adc_oneshot_new_unit(const adc_oneshot_unit_init_cfg_t *config, adc_oneshot_unit_handle_t *unit)
{
    static int dummy;
    *unit = (adc_oneshot_unit_handle_t)&dummy;
    return ESP_OK;
}

esp_err_t __wrap_adc_oneshot_config_channel(adc_oneshot_unit_handle_t unit, adc_channel_t channel,
                                            const adc_oneshot_chan_cfg_t *config)
{
    return ESP_OK;
}

esp_err_t __wrap_adc_oneshot_read(adc_oneshot_unit_handle_t unit, adc_channel_t channel, int *raw)
{
    if ((int)channel < 0 || (int)channel >= ADC_CHANNELS) return ESP_ERR_INVALID_ARG;
    *raw = s_adc[channel];
    return ESP_OK;
}

esp_err_t __wrap_dht22_read(gpio_num_t gpio, dht22_reading_t *out)
{
    out->temperature_c = s_temp;
    out->humidity_pct = s_hum;
    return ESP_OK;
}

void __wrap_pump_set(gpio_num_t gpio, bool active) { set_output(gpio, active); }
void __wrap_lamp_set(gpio_num_t gpio, bool on) { set_output(gpio, on); }
