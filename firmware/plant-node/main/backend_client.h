#pragma once
#include <stddef.h>
#include <stdbool.h>
#include <stdint.h>
#include "esp_err.h"

typedef struct {
    int channel;
    float moisture_pct; // NAN se a leitura falhou
    bool pump_active;
    int soil_raw;       // -1 se a leitura falhou (usado na calibração pelo dashboard)
    int light_pct;      // -1 se a leitura falhou
    int light_raw;      // -1 se a leitura falhou
    bool lamp_on;
    bool water_lockout; // rega automática suspensa por não surtir efeito
} plant_reading_t;

typedef struct {
    uint32_t seq;       // com o boot_id forma o uid que evita gravar a mesma rega duas vezes
    int channel;
    bool manual;
    int duration_s;
    int moisture_before; // -1 se a leitura falhou
    int moisture_after;  // -1 se a leitura falhou
    int64_t ended_us;    // esp_timer_get_time() no fim da rega
} watering_t;

typedef struct {
    int channel;
    bool water_now;
} pending_command_t;

typedef struct {
    int channel;
    int moisture_min;
    int moisture_max;
    bool auto_water;
    bool auto_light;
    int light_min;
    int light_start_min; // minutos desde a meia-noite
    int light_end_min;
    // calibração feita no dashboard; -1 = não feita
    int soil_raw_dry;
    int soil_raw_wet;
    int light_raw_dark;
    int light_raw_bright;
} remote_plant_config_t;

// temp_c / humidity_pct: passe NAN quando a leitura não estiver disponível.
esp_err_t backend_send_readings(const char *device_id, float temp_c, float humidity_pct,
                                 const plant_reading_t *readings, size_t count,
                                 uint32_t boot_id, const watering_t *waterings, size_t watering_count);

esp_err_t backend_fetch_commands(const char *device_id, pending_command_t *out_commands,
                                  size_t max_commands, size_t *out_count);

// Busca no backend os limiares/auto_water atuais configurados no dashboard
// para cada canal deste device_id. Se a chamada falhar (rede fora, backend
// indisponível), o chamador deve manter os valores padrão locais.
// out_now_min: hora local do servidor em minutos desde a meia-noite, ou -1 se não veio.
esp_err_t backend_fetch_config(const char *device_id, remote_plant_config_t *out_configs,
                                size_t max_configs, size_t *out_count, int *out_now_min);
