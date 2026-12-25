#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_task_wdt.h"
#include "esp_random.h"
#include "nvs.h"

#include "plant_config.h"
#include "wifi_connect.h"
#include "soil_sensor.h"
#include "dht22.h"
#include "pump.h"
#include "lamp.h"
#include "backend_client.h"

static const char *TAG = "plant_node";

// Trava contra reservatório vazio / mangueira solta: se a bomba já rodou
// PUMP_MAX_FAILED_CYCLES vezes seguidas sem a umidade voltar a ficar acima do
// mínimo, a rega AUTOMÁTICA daquele canal para (evita bomba rodando a seco a
// cada cooldown). Reabilita sozinha quando a umidade volta ao normal, ao receber
// "Regar agora" no dashboard ou ao reiniciar. Pode ser sobrescrito em plant_config.h.
#ifndef PUMP_MAX_FAILED_CYCLES
#define PUMP_MAX_FAILED_CYCLES 3
#endif

// Lâmpada: o LDR também enxerga a própria lâmpada, então, com ela acesa, a leitura não diz se
// ainda falta luz natural. A cada LAMP_RECHECK_SEC ela é apagada por um instante só para medir.
#ifndef LAMP_RECHECK_SEC
#define LAMP_RECHECK_SEC (30 * 60)
#endif
// Acesa na mão, a lâmpada volta ao modo anterior depois disso, mesmo sem rede (o backend faz igual).
#define LAMP_MANUAL_MAX_SEC (12 * 60 * 60)
#define LAMP_DARK_READINGS 3      // leituras escuras seguidas para acender (ignora nuvem ou sombra)
#define LAMP_HYSTERESIS_PCT 5     // folga acima do mínimo para apagar
#define LAMP_SETTLE_MS 1000       // tempo para o relé e o LDR estabilizarem

#define MAX_PENDING_COMMANDS 16

// Rega programada: se o ESP32 estava desligado ou ocupado na hora marcada, ainda rega até este
// atraso; depois disso pula para o próximo horário.
#define SCHEDULE_GRACE_MIN 120
#define MIN_PER_DAY (24 * 60)

// Regas ainda não confirmadas pelo backend: sobrevivem a quedas de rede (não a reinícios).
#define WATERING_QUEUE_SIZE 32

// Estado por canal, atualizado em runtime (a partir do dashboard, quando
// disponível; caindo para os defaults de plant_config.h quando offline).
static remote_plant_config_t s_effective[PLANT_CHANNEL_COUNT];
static int64_t s_last_water_us[PLANT_CHANNEL_COUNT];
static bool s_watered_since_last_report[PLANT_CHANNEL_COUNT];
static int s_failed_cycles[PLANT_CHANNEL_COUNT];
static bool s_lockout[PLANT_CHANNEL_COUNT];
static bool s_lamp_on[PLANT_CHANNEL_COUNT];
static int s_dark_readings[PLANT_CHANNEL_COUNT];
static int64_t s_lamp_checked_us[PLANT_CHANNEL_COUNT];
static bool s_lamp_manual[PLANT_CHANNEL_COUNT];
static int64_t s_lamp_manual_us[PLANT_CHANNEL_COUNT];

// Último horário programado já atendido (minuto local); fica também na flash (NVS) para um
// reinício logo após a rega não regar de novo.
static int32_t s_last_slot[PLANT_CHANNEL_COUNT];

static uint32_t s_boot_id;
static uint32_t s_watering_seq;
static watering_t s_waterings[WATERING_QUEUE_SIZE];
static size_t s_watering_count;

// Relógio: minuto local (desde 1970) informado pelo backend + tempo decorrido. -1 = nunca
// sincronizou: sem saber a hora, lâmpadas e regas programadas esperam; a rega por umidade não.
static int s_clock_base_min = -1;
static int64_t s_clock_base_us;

static void init_effective_config(void)
{
    for (size_t i = 0; i < PLANT_CHANNEL_COUNT; i++) {
        s_effective[i].channel = PLANT_CHANNELS[i].channel;
        s_effective[i].moisture_min = PLANT_CHANNELS[i].moisture_min_pct;
        s_effective[i].moisture_max = PLANT_CHANNELS[i].moisture_max_pct;
        s_effective[i].has_soil_sensor = true; // canais NO_SENSOR já leem -1
        s_effective[i].has_light_sensor = true;
        s_effective[i].water_mode = WATER_MOISTURE;
        s_effective[i].lamp_mode = LAMP_OFF; // só o dashboard liga, e a hora também vem de lá
        s_effective[i].soil_raw_dry = PLANT_CHANNELS[i].soil_raw_dry;
        s_effective[i].soil_raw_wet = PLANT_CHANNELS[i].soil_raw_wet;
        s_effective[i].light_raw_dark = 0;
        s_effective[i].light_raw_bright = 4095;
        s_last_water_us[i] = 0;
        s_watered_since_last_report[i] = false;
        s_failed_cycles[i] = 0;
        s_lockout[i] = false;
    }
}

static void refresh_effective_config(void)
{
    remote_plant_config_t remote[PLANT_CHANNEL_COUNT];
    size_t count = 0;
    int now_min = -1;
    if (backend_fetch_config(CONFIG_PLANT_DEVICE_ID, remote, PLANT_CHANNEL_COUNT, &count, &now_min) != ESP_OK) {
        return; // mantém os valores atuais (locais ou do último fetch bem-sucedido)
    }
    if (now_min >= 0) {
        s_clock_base_min = now_min;
        s_clock_base_us = esp_timer_get_time();
    }
    for (size_t r = 0; r < count; r++) {
        for (size_t i = 0; i < PLANT_CHANNEL_COUNT; i++) {
            if (s_effective[i].channel == remote[r].channel) {
                // calibração incompleta no dashboard: usa a de plant_config.h
                if (remote[r].soil_raw_dry < 0 || remote[r].soil_raw_wet < 0) {
                    remote[r].soil_raw_dry = PLANT_CHANNELS[i].soil_raw_dry;
                    remote[r].soil_raw_wet = PLANT_CHANNELS[i].soil_raw_wet;
                }
                if (remote[r].light_raw_dark < 0 || remote[r].light_raw_bright < 0) {
                    remote[r].light_raw_dark = 0;
                    remote[r].light_raw_bright = 4095;
                }
                s_effective[i] = remote[r];
                break;
            }
        }
    }
}

static int find_channel_index(int channel)
{
    for (size_t i = 0; i < PLANT_CHANNEL_COUNT; i++) {
        if (PLANT_CHANNELS[i].channel == channel) return (int)i;
    }
    return -1;
}

static int local_minutes(void)
{
    if (s_clock_base_min < 0) return -1;
    return s_clock_base_min + (int)((esp_timer_get_time() - s_clock_base_us) / 60000000LL);
}

static int read_soil_raw(size_t idx)
{
    return s_effective[idx].has_soil_sensor ? sensor_read_raw(PLANT_CHANNELS[idx].soil_adc_channel) : -1;
}

static int read_light_raw(size_t idx)
{
    return s_effective[idx].has_light_sensor ? sensor_read_raw(PLANT_CHANNELS[idx].light_adc_channel) : -1;
}

static int soil_pct_from_raw(size_t idx, int raw)
{
    return sensor_raw_to_pct(raw, s_effective[idx].soil_raw_dry, s_effective[idx].soil_raw_wet);
}

static int read_soil_pct(size_t idx)
{
    return soil_pct_from_raw(idx, read_soil_raw(idx));
}

static int light_pct_from_raw(size_t idx, int raw)
{
    return sensor_raw_to_pct(raw, s_effective[idx].light_raw_dark, s_effective[idx].light_raw_bright);
}

static void switch_lamp(size_t idx, bool on)
{
    lamp_set(PLANT_CHANNELS[idx].lamp_gpio, on);
    s_lamp_on[idx] = on;
    vTaskDelay(pdMS_TO_TICKS(LAMP_SETTLE_MS));
    esp_task_wdt_reset();
}

// Obedece ao modo escolhido no dashboard. No automático, complementa a luz natural: dentro do horário da planta, acende quando falta luz.
static void update_lamp(size_t idx)
{
    const plant_channel_t *cfg = &PLANT_CHANNELS[idx];
    const remote_plant_config_t *need = &s_effective[idx];
    if (cfg->lamp_gpio == GPIO_NUM_NC) return;

    lamp_mode_t mode = need->lamp_mode;
    if (mode == LAMP_ON) {
        if (!s_lamp_manual[idx]) {
            s_lamp_manual[idx] = true;
            s_lamp_manual_us[idx] = esp_timer_get_time();
        }
        if (esp_timer_get_time() - s_lamp_manual_us[idx] < LAMP_MANUAL_MAX_SEC * 1000000LL) {
            if (!s_lamp_on[idx]) {
                ESP_LOGI(TAG, "Canal %d: lâmpada acesa manualmente", cfg->channel);
                switch_lamp(idx, true);
            }
            // ao voltar para o automático, mede a luz natural na hora
            s_lamp_checked_us[idx] = -LAMP_RECHECK_SEC * 1000000LL;
            return;
        }
        mode = need->lamp_return_mode; // passou do limite
    } else {
        s_lamp_manual[idx] = false;
    }

    int now = local_minutes();
    int now_min = now % MIN_PER_DAY;
    bool in_window = now >= 0 && now_min >= need->light_start_min && now_min < need->light_end_min;
    if (mode == LAMP_OFF || !in_window) {
        s_dark_readings[idx] = 0;
        if (s_lamp_on[idx]) {
            ESP_LOGI(TAG, "Canal %d: lâmpada apagada (fora do horário ou desligada no dashboard)", cfg->channel);
            switch_lamp(idx, false);
        }
        return;
    }

    if (mode == LAMP_SCHEDULE) {
        if (!s_lamp_on[idx]) {
            ESP_LOGI(TAG, "Canal %d: lâmpada acesa no horário programado", cfg->channel);
            switch_lamp(idx, true);
        }
        s_lamp_checked_us[idx] = -LAMP_RECHECK_SEC * 1000000LL;
        return;
    }

    if (s_lamp_on[idx]) {
        if (esp_timer_get_time() - s_lamp_checked_us[idx] < LAMP_RECHECK_SEC * 1000000LL) return;
        switch_lamp(idx, false);
        int natural = light_pct_from_raw(idx, read_light_raw(idx));
        int enough = need->light_min + LAMP_HYSTERESIS_PCT;
        if (enough > 100) enough = 100;
        if (natural < enough) { // inclui falha de leitura (-1): segue acesa até o fim do horário
            switch_lamp(idx, true);
            s_lamp_checked_us[idx] = esp_timer_get_time();
        } else {
            ESP_LOGI(TAG, "Canal %d: lâmpada apagada, luz natural em %d%%", cfg->channel, natural);
        }
        return;
    }

    int light = light_pct_from_raw(idx, read_light_raw(idx));
    if (light < 0 || light >= need->light_min) {
        s_dark_readings[idx] = 0;
        return;
    }
    if (++s_dark_readings[idx] >= LAMP_DARK_READINGS) {
        ESP_LOGI(TAG, "Canal %d: lâmpada acesa, luz em %d%% (mínimo %d%%)", cfg->channel, light, need->light_min);
        s_dark_readings[idx] = 0;
        switch_lamp(idx, true);
        s_lamp_checked_us[idx] = esp_timer_get_time();
    }
}

static void record_watering(watering_t w)
{
    if (s_watering_count == WATERING_QUEUE_SIZE) { // cheia: perde a mais antiga
        memmove(&s_waterings[0], &s_waterings[1], (WATERING_QUEUE_SIZE - 1) * sizeof(watering_t));
        s_watering_count--;
    }
    w.seq = s_watering_seq++;
    s_waterings[s_watering_count++] = w;
}

// Liga a bomba do canal até atingir moisture_max, até pump_max_seconds (o
// que vier primeiro) — trava de segurança contra encharcar o vaso caso a
// leitura de umidade fique presa ou o sensor seja removido da terra.
static void run_pump_cycle(size_t idx, watering_reason_t reason, int max_seconds)
{
    const plant_channel_t *cfg = &PLANT_CHANNELS[idx];
    if (cfg->pump_gpio == GPIO_NUM_NC) return;
    if (max_seconds > cfg->pump_max_seconds) max_seconds = cfg->pump_max_seconds;
    ESP_LOGI(TAG, "Regando canal %d por até %ds", cfg->channel, max_seconds);

    int before = read_soil_pct(idx);
    int seconds = 0;
    pump_set(cfg->pump_gpio, true);
    while (seconds < max_seconds) {
        vTaskDelay(pdMS_TO_TICKS(1000));
        seconds++;
        esp_task_wdt_reset();
        int pct = read_soil_pct(idx);
        if (pct >= 0 && pct >= s_effective[idx].moisture_max) break;
    }
    pump_set(cfg->pump_gpio, false);

    s_last_water_us[idx] = esp_timer_get_time();
    s_watered_since_last_report[idx] = true;
    record_watering((watering_t){
        .channel = cfg->channel,
        .reason = reason,
        .duration_s = seconds,
        .moisture_before = before,
        .moisture_after = read_soil_pct(idx),
        .ended_us = s_last_water_us[idx],
    });
}

static void handle_pending_commands(void)
{
    // o backend entrega cada comando uma vez só: o que não couber aqui se perde
    pending_command_t commands[MAX_PENDING_COMMANDS];
    bool refresh = false;
    size_t count = 0;
    if (backend_fetch_commands(CONFIG_PLANT_DEVICE_ID, commands, MAX_PENDING_COMMANDS, &count) != ESP_OK) {
        return;
    }
    for (size_t i = 0; i < count; i++) {
        if (commands[i].refresh_config) refresh = true;
        if (!commands[i].water_now) continue;
        int idx = find_channel_index(commands[i].channel);
        if (idx >= 0) {
            // Rega manual = o usuário está de olho (ex.: reabasteceu o reservatório): reabilita a rega automática.
            s_failed_cycles[idx] = 0;
            s_lockout[idx] = false;
            run_pump_cycle((size_t)idx, WATERING_MANUAL, PLANT_CHANNELS[idx].pump_max_seconds);
        }
    }
    if (refresh) {
        refresh_effective_config();
        for (size_t i = 0; i < PLANT_CHANNEL_COUNT; i++) {
            if (s_effective[i].lamp_mode != LAMP_AUTO) update_lamp(i); // o automático segue o ciclo de leitura
        }
    }
}

static void load_last_slots(void)
{
    nvs_handle_t nvs;
    if (nvs_open("plant_node", NVS_READONLY, &nvs) != ESP_OK) return; // nunca gravou
    for (size_t i = 0; i < PLANT_CHANNEL_COUNT; i++) {
        char key[16];
        snprintf(key, sizeof(key), "slot%d", PLANT_CHANNELS[i].channel);
        nvs_get_i32(nvs, key, &s_last_slot[i]); // chave ausente: mantém 0
    }
    nvs_close(nvs);
}

static void save_last_slot(size_t idx, int slot)
{
    s_last_slot[idx] = slot;
    nvs_handle_t nvs;
    esp_err_t err = nvs_open("plant_node", NVS_READWRITE, &nvs);
    if (err == ESP_OK) {
        char key[16];
        snprintf(key, sizeof(key), "slot%d", PLANT_CHANNELS[idx].channel);
        err = nvs_set_i32(nvs, key, slot);
        if (err == ESP_OK) err = nvs_commit(nvs);
        nvs_close(nvs);
    }
    if (err != ESP_OK) ESP_LOGW(TAG, "Não gravou o horário da rega: %s", esp_err_to_name(err));
}

// Horário programado mais recente que está valendo agora e ainda não foi atendido, ou -1.
static int due_slot(size_t idx)
{
    const remote_plant_config_t *need = &s_effective[idx];
    int now = local_minutes();
    if (now < 0 || need->water_every_days < 1) return -1;

    int due = -1;
    int times[] = { need->water_time_min, need->water_time2_min };
    for (int day = now / MIN_PER_DAY - 1; day <= now / MIN_PER_DAY; day++) { // ontem: horário perto da meia-noite
        int elapsed = day - need->water_start_day;
        if (elapsed < 0 || elapsed % need->water_every_days != 0) continue;
        for (size_t t = 0; t < 2; t++) {
            if (times[t] < 0) continue;
            int slot = day * MIN_PER_DAY + times[t];
            if (slot <= now && now - slot < SCHEDULE_GRACE_MIN && slot >= need->water_since &&
                slot > s_last_slot[idx] && slot > due) {
                due = slot;
            }
        }
    }
    return due;
}

static void water_on_schedule(size_t idx, int soil_pct)
{
    int slot = due_slot(idx);
    if (slot < 0) return;
    // grava antes de regar: se faltar luz no meio, é melhor pular do que encharcar
    save_last_slot(idx, slot);
    if (soil_pct >= 0 && soil_pct >= s_effective[idx].moisture_max) {
        ESP_LOGI(TAG, "Canal %d: rega programada pulada, a terra já está com %d%%", PLANT_CHANNELS[idx].channel, soil_pct);
        return;
    }
    run_pump_cycle(idx, WATERING_SCHEDULE, s_effective[idx].water_seconds);
}

static void read_and_report(void)
{
    dht22_reading_t dht = { .temperature_c = NAN, .humidity_pct = NAN };
    if (dht22_read(DHT22_GPIO, &dht) != ESP_OK) {
        ESP_LOGW(TAG, "Falha na leitura do DHT22");
        dht.temperature_c = NAN;
        dht.humidity_pct = NAN;
    }

    plant_reading_t readings[PLANT_CHANNEL_COUNT];
    for (size_t i = 0; i < PLANT_CHANNEL_COUNT; i++) {
        const plant_channel_t *cfg = &PLANT_CHANNELS[i];
        int soil_raw = read_soil_raw(i);
        int soil_pct = soil_pct_from_raw(i, soil_raw);
        int64_t watered_before = s_last_water_us[i];

        bool cooldown_elapsed =
            (esp_timer_get_time() - s_last_water_us[i]) >= ((int64_t)PUMP_COOLDOWN_SEC * 1000000LL);

        if (soil_pct >= s_effective[i].moisture_min || s_effective[i].water_mode != WATER_MOISTURE) {
            // Voltou ao normal (a rega funcionou ou alguém regou) ou não rega mais por umidade: zera as falhas.
            s_failed_cycles[i] = 0;
            s_lockout[i] = false;
        }

        if (s_effective[i].water_mode == WATER_SCHEDULE) {
            water_on_schedule(i, soil_pct);
        } else if (s_effective[i].water_mode == WATER_MOISTURE && cfg->pump_gpio != GPIO_NUM_NC && soil_pct >= 0 && soil_pct < s_effective[i].moisture_min &&
            cooldown_elapsed) {
            if (s_failed_cycles[i] >= PUMP_MAX_FAILED_CYCLES) {
                if (!s_lockout[i]) {
                    ESP_LOGE(TAG, "Canal %d: %d regas seguidas sem a umidade subir — rega automática suspensa. "
                                  "Verifique reservatório/mangueira e use \"Regar agora\" para reabilitar.",
                             cfg->channel, PUMP_MAX_FAILED_CYCLES);
                    s_lockout[i] = true;
                }
            } else {
                s_failed_cycles[i]++;
                run_pump_cycle(i, WATERING_AUTO, cfg->pump_max_seconds);
            }
        }
        if (s_last_water_us[i] != watered_before) {
            soil_raw = read_soil_raw(i);
            soil_pct = soil_pct_from_raw(i, soil_raw);
        }

        update_lamp(i);
        int light_raw = read_light_raw(i);

        readings[i].channel = cfg->channel;
        readings[i].moisture_pct = soil_pct >= 0 ? (float)soil_pct : NAN;
        readings[i].pump_active = s_watered_since_last_report[i];
        readings[i].soil_raw = soil_raw;
        readings[i].light_raw = light_raw;
        readings[i].light_pct = light_pct_from_raw(i, light_raw);
        readings[i].lamp_on = s_lamp_on[i];
        readings[i].water_lockout = s_lockout[i];
    }

    esp_err_t err = backend_send_readings(
        CONFIG_PLANT_DEVICE_ID, dht.temperature_c, dht.humidity_pct,
        readings, PLANT_CHANNEL_COUNT, s_boot_id, s_waterings, s_watering_count);
    if (err != ESP_OK) {
        ESP_LOGW(TAG, "Não foi possível enviar leituras ao backend agora (%d rega(s) na fila)", (int)s_watering_count);
        return; // as regas ficam na fila para o próximo envio
    }
    s_watering_count = 0;
    for (size_t i = 0; i < PLANT_CHANNEL_COUNT; i++) s_watered_since_last_report[i] = false;
}

void app_main(void)
{
    init_effective_config();
    s_boot_id = esp_random();

    // Sem Wi-Fi no boot não aborta: a rega automática roda offline e as leituras
    // passam a ser enviadas assim que a reconexão em segundo plano funcionar.
    if (wifi_connect_start(CONFIG_PLANT_WIFI_SSID, CONFIG_PLANT_WIFI_PASSWORD) != ESP_OK) {
        ESP_LOGW(TAG, "Iniciando sem Wi-Fi; regra de rega local continua ativa");
    }
    load_last_slots(); // depois do Wi-Fi, que inicializa a NVS
    ESP_ERROR_CHECK(soil_sensor_init());
    ESP_ERROR_CHECK(pump_init_all());
    ESP_ERROR_CHECK(lamp_init_all());

    ESP_LOGI(TAG, "Plant node \"%s\" pronto, %d canal(is) configurado(s)",
             CONFIG_PLANT_DEVICE_ID, (int)PLANT_CHANNEL_COUNT);

    // Watchdog: se este laço travar (por exemplo preso numa chamada de rede), o chip
    // reinicia em vez de deixar um relé ligado indefinidamente. Timeout em sdkconfig.defaults (30 s).
    if (esp_task_wdt_add(NULL) != ESP_OK) {
        ESP_LOGW(TAG, "Watchdog de tarefa indisponível (apague o sdkconfig e rode 'idf.py reconfigure' para aplicar o sdkconfig.defaults)");
    }

    int64_t next_read_s = 0;
    int64_t next_poll_s = 0;

    while (1) {
        esp_task_wdt_reset();
        int64_t now_s = esp_timer_get_time() / 1000000;

        if (now_s >= next_poll_s) {
            handle_pending_commands();
            next_poll_s = now_s + CONFIG_PLANT_COMMAND_POLL_INTERVAL_SEC;
        }

        esp_task_wdt_reset();
        if (now_s >= next_read_s) {
            refresh_effective_config();
            esp_task_wdt_reset();
            read_and_report();
            next_read_s = now_s + CONFIG_PLANT_READ_INTERVAL_SEC;
        }

        vTaskDelay(pdMS_TO_TICKS(1000));
    }
}
