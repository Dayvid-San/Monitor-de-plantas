#include "lamp.h"
#include "plant_config.h"

esp_err_t lamp_init_all(void)
{
    for (size_t i = 0; i < PLANT_CHANNEL_COUNT; i++) {
        gpio_num_t gpio = PLANT_CHANNELS[i].lamp_gpio;
        if (gpio == GPIO_NUM_NC) continue;
        // nível de "apagada" antes de virar saída, para o relé não piscar no boot
        gpio_set_level(gpio, !LAMP_ACTIVE_LEVEL);
        gpio_config_t cfg = {
            .pin_bit_mask = 1ULL << gpio,
            .mode = GPIO_MODE_OUTPUT,
        };
        esp_err_t err = gpio_config(&cfg);
        if (err != ESP_OK) return err;
    }
    return ESP_OK;
}

void lamp_set(gpio_num_t gpio, bool on)
{
    if (gpio == GPIO_NUM_NC) return;
    gpio_set_level(gpio, on ? LAMP_ACTIVE_LEVEL : !LAMP_ACTIVE_LEVEL);
}
