#pragma once
#include <stdbool.h>
#include "esp_err.h"
#include "driver/gpio.h"

// Lâmpadas são opcionais: canais com lamp_gpio = GPIO_NUM_NC são ignorados.
esp_err_t lamp_init_all(void);
void lamp_set(gpio_num_t gpio, bool on);
