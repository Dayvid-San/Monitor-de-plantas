#pragma once
#include <stddef.h>
#include <stdbool.h>
#include <stdint.h>
#include "esp_err.h"
#include "history.h"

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

typedef enum { WATERING_AUTO, WATERING_SCHEDULE, WATERING_MANUAL } watering_reason_t;

typedef struct {
    uint32_t seq;       // com o boot_id forma o uid que evita gravar a mesma rega duas vezes
    int channel;
    watering_reason_t reason;
    int duration_s;
    int moisture_before; // -1 se a leitura falhou
    int moisture_after;  // -1 se a leitura falhou
    int64_t ended_us;    // esp_timer_get_time() no fim da rega
} watering_t;

typedef enum { WATER_MANUAL, WATER_MOISTURE, WATER_SCHEDULE } water_mode_t;

// AUTO = acende quando falta luz dentro do horário; SCHEDULE = acesa durante todo o horário.
typedef enum { LAMP_OFF, LAMP_AUTO, LAMP_SCHEDULE, LAMP_ON } lamp_mode_t;

typedef struct {
    int channel;
    bool water_now;
    bool refresh_config; // algo mudou no dashboard: buscar /config já
} pending_command_t;

typedef struct {
    int channel;
    char name[32];         // para o painel de emergência
    int moisture_min;
    int moisture_max;
    bool has_soil_sensor;  // sem o sensor no vaso, o pino solto daria leituras falsas
    bool has_light_sensor;
    bool has_pump;
    bool has_lamp;
    water_mode_t water_mode;
    int water_time_min;    // horários de rega em minutos desde a meia-noite; o segundo é -1 se não usado
    int water_time2_min;
    int water_every_days;
    int water_seconds;
    int water_since;       // minuto local em que a programação foi salva: horários anteriores não valem
    int water_start_day;   // dia local (desde 1970) em que começa a contagem de water_every_days
    lamp_mode_t lamp_mode;
    lamp_mode_t lamp_return_mode; // para onde volta depois do limite de acesa na mão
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

// Leituras feitas enquanto o backend estava fora. channels[] dá o canal de cada posição das amostras.
esp_err_t backend_send_history(const char *device_id, const int *channels, size_t channel_count,
                               const history_sample_t *samples, size_t count);

esp_err_t backend_fetch_commands(const char *device_id, pending_command_t *out_commands,
                                  size_t max_commands, size_t *out_count);

// Busca no backend os ajustes atuais feitos no dashboard
// para cada canal deste device_id. Se a chamada falhar (rede fora, backend
// indisponível), o chamador deve manter os valores padrão locais.
// out_now_min: hora local do servidor em minutos desde 1970-01-01 00:00 local, ou -1 se não veio.
esp_err_t backend_fetch_config(const char *device_id, remote_plant_config_t *out_configs,
                                size_t max_configs, size_t *out_count, int *out_now_min);
