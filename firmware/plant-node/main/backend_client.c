#include "backend_client.h"

#include <math.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include "esp_http_client.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "cJSON.h"
#include "sdkconfig.h"

static const char *TAG = "backend_client";

#define RESPONSE_BUF_SIZE 8192 // /config usa ~700 bytes por planta
static char s_response_buf[RESPONSE_BUF_SIZE];
static int s_response_len;

static esp_err_t http_event_handler(esp_http_client_event_t *evt)
{
    if (evt->event_id == HTTP_EVENT_ON_DATA) {
        int remaining = RESPONSE_BUF_SIZE - 1 - s_response_len;
        if (remaining > 0) {
            int to_copy = evt->data_len < remaining ? evt->data_len : remaining;
            memcpy(s_response_buf + s_response_len, evt->data, to_copy);
            s_response_len += to_copy;
            s_response_buf[s_response_len] = '\0';
        }
    }
    return ESP_OK;
}

// Só envia o header se uma chave foi configurada (backend sem DEVICE_API_KEY não exige nada).
static void add_api_key(esp_http_client_handle_t client)
{
    if (CONFIG_PLANT_API_KEY[0] != '\0') {
        esp_http_client_set_header(client, "X-API-Key", CONFIG_PLANT_API_KEY);
    }
}

static void add_int_or_null(cJSON *obj, const char *name, int value)
{
    if (value < 0) cJSON_AddNullToObject(obj, name);
    else cJSON_AddNumberToObject(obj, name, value);
}

// -1 quando o campo não veio (backend antigo ou calibração ainda não feita).
static int get_int(const cJSON *obj, const char *name)
{
    const cJSON *item = cJSON_GetObjectItem(obj, name);
    return cJSON_IsNumber(item) ? item->valueint : -1;
}

// Copia sem cortar um caractere acentuado (UTF-8) no meio.
static void copy_name(char *out, size_t out_size, const cJSON *item)
{
    size_t len = cJSON_IsString(item) ? strlen(item->valuestring) : 0;
    if (len >= out_size) {
        len = out_size - 1;
        while (len > 0 && (item->valuestring[len] & 0xC0) == 0x80) len--;
    }
    memset(out, 0, out_size);
    if (len > 0) memcpy(out, item->valuestring, len);
}

static lamp_mode_t get_lamp_mode(const cJSON *obj, const char *name)
{
    const cJSON *item = cJSON_GetObjectItem(obj, name);
    if (!cJSON_IsString(item)) return LAMP_OFF;
    if (strcmp(item->valuestring, "on") == 0) return LAMP_ON;
    if (strcmp(item->valuestring, "auto") == 0) return LAMP_AUTO;
    if (strcmp(item->valuestring, "schedule") == 0) return LAMP_SCHEDULE;
    return LAMP_OFF;
}

static water_mode_t get_water_mode(const cJSON *obj)
{
    const cJSON *item = cJSON_GetObjectItem(obj, "water_mode");
    if (!cJSON_IsString(item)) { // backend antigo só manda auto_water
        return cJSON_IsTrue(cJSON_GetObjectItem(obj, "auto_water")) ? WATER_MOISTURE : WATER_MANUAL;
    }
    if (strcmp(item->valuestring, "moisture") == 0) return WATER_MOISTURE;
    if (strcmp(item->valuestring, "schedule") == 0) return WATER_SCHEDULE;
    return WATER_MANUAL;
}

static void build_url(char *out, size_t out_size, const char *path)
{
    snprintf(out, out_size, "http://%s:%d%s", CONFIG_PLANT_BACKEND_HOST, CONFIG_PLANT_BACKEND_PORT, path);
}

// Envia e libera root.
static esp_err_t post_json(const char *path, cJSON *root)
{
    char *json_str = cJSON_PrintUnformatted(root);
    cJSON_Delete(root);
    if (!json_str) return ESP_ERR_NO_MEM;

    char url[128];
    build_url(url, sizeof(url), path);

    esp_http_client_config_t config = {
        .url = url,
        .method = HTTP_METHOD_POST,
        .timeout_ms = 5000,
    };
    esp_http_client_handle_t client = esp_http_client_init(&config);
    add_api_key(client);
    esp_http_client_set_header(client, "Content-Type", "application/json");
    esp_http_client_set_post_field(client, json_str, strlen(json_str));

    esp_err_t err = esp_http_client_perform(client);
    if (err == ESP_OK) {
        int status = esp_http_client_get_status_code(client);
        if (status >= 300) {
            ESP_LOGW(TAG, "Backend respondeu status %d em %s", status, path);
            err = ESP_FAIL;
        }
    } else {
        ESP_LOGW(TAG, "Falha ao enviar %s: %s", path, esp_err_to_name(err));
    }

    esp_http_client_cleanup(client);
    free(json_str);
    return err;
}

esp_err_t backend_send_readings(const char *device_id, float temp_c, float humidity_pct,
                                 const plant_reading_t *readings, size_t count,
                                 uint32_t boot_id, const watering_t *waterings, size_t watering_count)
{
    cJSON *root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "device_id", device_id);

    if (isnan(temp_c)) cJSON_AddNullToObject(root, "temp_c");
    else cJSON_AddNumberToObject(root, "temp_c", temp_c);

    if (isnan(humidity_pct)) cJSON_AddNullToObject(root, "humidity_pct");
    else cJSON_AddNumberToObject(root, "humidity_pct", humidity_pct);

    cJSON *plants = cJSON_AddArrayToObject(root, "plants");
    for (size_t i = 0; i < count; i++) {
        cJSON *p = cJSON_CreateObject();
        cJSON_AddNumberToObject(p, "channel", readings[i].channel);
        if (isnan(readings[i].moisture_pct)) cJSON_AddNullToObject(p, "moisture_pct");
        else cJSON_AddNumberToObject(p, "moisture_pct", readings[i].moisture_pct);
        cJSON_AddBoolToObject(p, "pump_active", readings[i].pump_active);
        add_int_or_null(p, "soil_raw", readings[i].soil_raw);
        add_int_or_null(p, "light_pct", readings[i].light_pct);
        add_int_or_null(p, "light_raw", readings[i].light_raw);
        cJSON_AddBoolToObject(p, "lamp_on", readings[i].lamp_on);
        cJSON_AddBoolToObject(p, "water_lockout", readings[i].water_lockout);
        cJSON_AddItemToArray(plants, p);
    }

    cJSON *water = cJSON_AddArrayToObject(root, "waterings");
    for (size_t i = 0; i < watering_count; i++) {
        const watering_t *w = &waterings[i];
        char uid[32];
        snprintf(uid, sizeof(uid), "%08lx-%lu", (unsigned long)boot_id, (unsigned long)w->seq);
        cJSON *o = cJSON_CreateObject();
        cJSON_AddStringToObject(o, "uid", uid);
        cJSON_AddNumberToObject(o, "channel", w->channel);
        cJSON_AddStringToObject(o, "reason", w->reason == WATERING_MANUAL ? "manual"
                                         : w->reason == WATERING_SCHEDULE ? "schedule" : "auto");
        cJSON_AddNumberToObject(o, "duration_s", w->duration_s);
        add_int_or_null(o, "moisture_before", w->moisture_before);
        add_int_or_null(o, "moisture_after", w->moisture_after);
        cJSON_AddNumberToObject(o, "age_s", (double)((esp_timer_get_time() - w->ended_us) / 1000000));
        cJSON_AddItemToArray(water, o);
    }

    return post_json("/api/ingest/sensors", root);
}

esp_err_t backend_send_history(const char *device_id, const int *channels, size_t channel_count,
                               const history_sample_t *samples, size_t count)
{
    uint32_t now_s = (uint32_t)(esp_timer_get_time() / 1000000);
    cJSON *root = cJSON_CreateObject();
    cJSON_AddStringToObject(root, "device_id", device_id);
    cJSON *list = cJSON_AddArrayToObject(root, "samples");
    for (size_t i = 0; i < count; i++) {
        cJSON *o = cJSON_CreateObject();
        cJSON_AddNumberToObject(o, "age_s", now_s - samples[i].taken_s);
        cJSON *plants = cJSON_AddArrayToObject(o, "plants");
        for (size_t c = 0; c < channel_count; c++) {
            cJSON *p = cJSON_CreateObject();
            cJSON_AddNumberToObject(p, "channel", channels[c]);
            add_int_or_null(p, "moisture_pct", samples[i].soil_pct[c]);
            add_int_or_null(p, "light_pct", samples[i].light_pct[c]);
            cJSON_AddItemToArray(plants, p);
        }
        cJSON_AddItemToArray(list, o);
    }
    return post_json("/api/ingest/history", root);
}

esp_err_t backend_fetch_commands(const char *device_id, pending_command_t *out_commands,
                                  size_t max_commands, size_t *out_count)
{
    *out_count = 0;
    s_response_len = 0;
    s_response_buf[0] = '\0';

    char path[128];
    snprintf(path, sizeof(path), "/api/devices/%s/commands", device_id);
    char url[160];
    build_url(url, sizeof(url), path);

    esp_http_client_config_t config = {
        .url = url,
        .method = HTTP_METHOD_GET,
        .timeout_ms = 5000,
        .event_handler = http_event_handler,
    };
    esp_http_client_handle_t client = esp_http_client_init(&config);
    add_api_key(client);
    esp_err_t err = esp_http_client_perform(client);
    int status = esp_http_client_get_status_code(client);
    esp_http_client_cleanup(client);

    if (err != ESP_OK) {
        ESP_LOGW(TAG, "Falha ao buscar comandos: %s", esp_err_to_name(err));
        return err;
    }
    if (status >= 300) {
        ESP_LOGW(TAG, "Backend respondeu status %d ao buscar comandos", status);
        return ESP_FAIL;
    }

    cJSON *arr = cJSON_Parse(s_response_buf);
    if (!arr || !cJSON_IsArray(arr)) {
        if (arr) cJSON_Delete(arr);
        return ESP_OK; // sem comandos válidos, não é erro fatal
    }

    int n = cJSON_GetArraySize(arr);
    for (int i = 0; i < n && (size_t)*out_count < max_commands; i++) {
        cJSON *item = cJSON_GetArrayItem(arr, i);
        cJSON *channel = cJSON_GetObjectItem(item, "channel");
        cJSON *action = cJSON_GetObjectItem(item, "action");
        if (!cJSON_IsNumber(channel) || !cJSON_IsString(action)) continue;

        out_commands[*out_count].channel = channel->valueint;
        out_commands[*out_count].water_now = strcmp(action->valuestring, "water_now") == 0;
        out_commands[*out_count].refresh_config = strcmp(action->valuestring, "refresh_config") == 0;
        (*out_count)++;
    }

    cJSON_Delete(arr);
    return ESP_OK;
}

esp_err_t backend_fetch_config(const char *device_id, remote_plant_config_t *out_configs,
                                size_t max_configs, size_t *out_count, int *out_now_min)
{
    *out_count = 0;
    *out_now_min = -1;
    s_response_len = 0;
    s_response_buf[0] = '\0';

    char path[128];
    snprintf(path, sizeof(path), "/api/devices/%s/config", device_id);
    char url[160];
    build_url(url, sizeof(url), path);

    esp_http_client_config_t config = {
        .url = url,
        .method = HTTP_METHOD_GET,
        .timeout_ms = 5000,
        .event_handler = http_event_handler,
    };
    esp_http_client_handle_t client = esp_http_client_init(&config);
    add_api_key(client);
    esp_err_t err = esp_http_client_perform(client);
    int status = esp_http_client_get_status_code(client);
    esp_http_client_cleanup(client);

    if (err != ESP_OK || status >= 300) {
        ESP_LOGW(TAG, "Falha ao buscar config remota (err=%s, status=%d)", esp_err_to_name(err), status);
        return ESP_FAIL;
    }

    cJSON *arr = cJSON_Parse(s_response_buf);
    if (!arr || !cJSON_IsArray(arr)) {
        if (arr) cJSON_Delete(arr);
        return ESP_FAIL;
    }

    int n = cJSON_GetArraySize(arr);
    for (int i = 0; i < n && (size_t)*out_count < max_configs; i++) {
        cJSON *item = cJSON_GetArrayItem(arr, i);
        cJSON *channel = cJSON_GetObjectItem(item, "channel");
        cJSON *min = cJSON_GetObjectItem(item, "moisture_min");
        cJSON *max = cJSON_GetObjectItem(item, "moisture_max");
        if (!cJSON_IsNumber(channel) || !cJSON_IsNumber(min) || !cJSON_IsNumber(max)) continue;

        out_configs[*out_count].channel = channel->valueint;
        copy_name(out_configs[*out_count].name, sizeof(out_configs[0].name), cJSON_GetObjectItem(item, "name"));
        out_configs[*out_count].moisture_min = min->valueint;
        out_configs[*out_count].moisture_max = max->valueint;
        out_configs[*out_count].has_soil_sensor = !cJSON_IsFalse(cJSON_GetObjectItem(item, "has_soil_sensor"));
        out_configs[*out_count].has_light_sensor = !cJSON_IsFalse(cJSON_GetObjectItem(item, "has_light_sensor"));
        out_configs[*out_count].has_pump = !cJSON_IsFalse(cJSON_GetObjectItem(item, "has_pump"));
        out_configs[*out_count].has_lamp = !cJSON_IsFalse(cJSON_GetObjectItem(item, "has_lamp"));
        out_configs[*out_count].water_mode = get_water_mode(item);
        out_configs[*out_count].water_time_min = get_int(item, "water_time_min");
        out_configs[*out_count].water_time2_min = get_int(item, "water_time2_min");
        out_configs[*out_count].water_every_days = get_int(item, "water_every_days");
        out_configs[*out_count].water_seconds = get_int(item, "water_seconds");
        out_configs[*out_count].water_since = get_int(item, "water_since");
        out_configs[*out_count].water_start_day = get_int(item, "water_start_day");
        out_configs[*out_count].lamp_mode = get_lamp_mode(item, "lamp_mode");
        out_configs[*out_count].lamp_return_mode = get_lamp_mode(item, "lamp_return_mode");
        out_configs[*out_count].light_min = get_int(item, "light_min");
        out_configs[*out_count].light_start_min = get_int(item, "light_start_min");
        out_configs[*out_count].light_end_min = get_int(item, "light_end_min");
        out_configs[*out_count].soil_raw_dry = get_int(item, "soil_raw_dry");
        out_configs[*out_count].soil_raw_wet = get_int(item, "soil_raw_wet");
        out_configs[*out_count].light_raw_dark = get_int(item, "light_raw_dark");
        out_configs[*out_count].light_raw_bright = get_int(item, "light_raw_bright");
        *out_now_min = get_int(item, "now_local_min");
        (*out_count)++;
    }

    cJSON_Delete(arr);
    return ESP_OK;
}
