#include "local_panel.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "cJSON.h"
#include "esp_http_server.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "history.h"

static const char *TAG = "local_panel";

#define MIN_VALID_CLOCK_MIN 28000000 // 2023: recusa um celular com o relógio zerado

extern const char panel_html_start[] asm("_binary_panel_html_start");

static httpd_handle_t s_server;
static SemaphoreHandle_t s_mutex; // protege tudo abaixo
static panel_plant_t s_plants[HISTORY_MAX_PLANTS];
static size_t s_count;
static bool s_clock_ok;
static panel_request_t s_requests[HISTORY_MAX_PLANTS];
static bool s_watering[HISTORY_MAX_PLANTS]; // pedida ou em andamento
static int s_clock_min = -1;

static esp_err_t page_handler(httpd_req_t *req)
{
    httpd_resp_set_type(req, "text/html; charset=utf-8");
    return httpd_resp_sendstr(req, panel_html_start);
}

static void add_pct(cJSON *obj, const char *name, int value)
{
    if (value < 0) cJSON_AddNullToObject(obj, name);
    else cJSON_AddNumberToObject(obj, name, value);
}

static esp_err_t status_handler(httpd_req_t *req)
{
    cJSON *root = cJSON_CreateObject();
    cJSON *plants = cJSON_AddArrayToObject(root, "plants");
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    cJSON_AddBoolToObject(root, "clock_ok", s_clock_ok);
    for (size_t i = 0; i < s_count; i++) {
        const panel_plant_t *p = &s_plants[i];
        cJSON *o = cJSON_CreateObject();
        cJSON_AddNumberToObject(o, "channel", p->channel);
        cJSON_AddStringToObject(o, "name", p->name);
        add_pct(o, "moisture_pct", p->moisture_pct);
        cJSON_AddNumberToObject(o, "moisture_min", p->moisture_min);
        add_pct(o, "light_pct", p->light_pct);
        cJSON_AddBoolToObject(o, "has_pump", p->has_pump);
        cJSON_AddBoolToObject(o, "has_lamp", p->has_lamp);
        cJSON_AddBoolToObject(o, "lamp_on", p->lamp_on);
        cJSON_AddBoolToObject(o, "lamp_by_hand", p->lamp_by_hand);
        cJSON_AddBoolToObject(o, "water_lockout", p->water_lockout);
        cJSON_AddBoolToObject(o, "watering", s_watering[i]);
        cJSON_AddItemToArray(plants, o);
    }
    xSemaphoreGive(s_mutex);

    char *json = cJSON_PrintUnformatted(root);
    cJSON_Delete(root);
    if (!json) return httpd_resp_send_err(req, HTTPD_500_INTERNAL_SERVER_ERROR, "sem memoria");
    httpd_resp_set_type(req, "application/json");
    esp_err_t err = httpd_resp_sendstr(req, json);
    free(json);
    return err;
}

// Valor inteiro de um campo "nome=numero" da query ou do corpo, ou -1.
static int int_param(const char *params, const char *name)
{
    char value[16];
    if (httpd_query_key_value(params, name, value, sizeof(value)) != ESP_OK) return -1;
    return atoi(value);
}

static int find_channel(int channel) // com o mutex
{
    for (size_t i = 0; i < s_count; i++) {
        if (s_plants[i].channel == channel) return (int)i;
    }
    return -1;
}

static esp_err_t history_handler(httpd_req_t *req)
{
    char query[32];
    int idx = -1;
    if (httpd_req_get_url_query_str(req, query, sizeof(query)) == ESP_OK) {
        xSemaphoreTake(s_mutex, portMAX_DELAY);
        idx = find_channel(int_param(query, "channel"));
        xSemaphoreGive(s_mutex);
    }
    if (idx < 0) return httpd_resp_send_err(req, HTTPD_404_NOT_FOUND, "vaso nao encontrado");

    int8_t soil[HISTORY_SIZE];
    size_t count = history_soil((size_t)idx, soil, HISTORY_SIZE);
    // montado à mão, em pedaços: um cJSON com 288 números gastaria memória demais
    char buf[256];
    size_t len = 0;
    httpd_resp_set_type(req, "application/json");
    buf[len++] = '[';
    for (size_t i = 0; i < count; i++) {
        if (i > 0) buf[len++] = ',';
        len += soil[i] < 0 ? sprintf(buf + len, "null") : sprintf(buf + len, "%d", soil[i]);
        if (len > sizeof(buf) - 8) {
            if (httpd_resp_send_chunk(req, buf, len) != ESP_OK) return ESP_FAIL;
            len = 0;
        }
    }
    buf[len++] = ']';
    if (httpd_resp_send_chunk(req, buf, len) != ESP_OK) return ESP_FAIL;
    return httpd_resp_send_chunk(req, NULL, 0);
}

// Corpo: "channel=N&do=water|lamp_on|lamp_off|lamp_auto" ou "clock=N".
static esp_err_t action_handler(httpd_req_t *req)
{
    char body[64];
    if (req->content_len == 0 || req->content_len >= sizeof(body)) {
        return httpd_resp_send_err(req, HTTPD_400_BAD_REQUEST, "pedido invalido");
    }
    size_t len = 0;
    while (len < req->content_len) {
        int n = httpd_req_recv(req, body + len, req->content_len - len);
        if (n <= 0) return ESP_FAIL;
        len += n;
    }
    body[len] = '\0';

    char action[16] = "";
    httpd_query_key_value(body, "do", action, sizeof(action));
    int clock_min = int_param(body, "clock");
    bool ok = false;

    xSemaphoreTake(s_mutex, portMAX_DELAY);
    int idx = find_channel(int_param(body, "channel"));
    if (clock_min >= MIN_VALID_CLOCK_MIN) {
        if (!s_clock_ok) s_clock_min = clock_min;
        ok = true;
    } else if (idx >= 0 && strcmp(action, "water") == 0 && s_plants[idx].has_pump) {
        if (!s_watering[idx]) s_requests[idx].water = true;
        s_watering[idx] = true;
        ok = true;
    } else if (idx >= 0 && s_plants[idx].has_lamp) {
        panel_lamp_t lamp = strcmp(action, "lamp_on") == 0 ? PANEL_LAMP_ON
                          : strcmp(action, "lamp_off") == 0 ? PANEL_LAMP_OFF
                          : strcmp(action, "lamp_auto") == 0 ? PANEL_LAMP_AUTO : PANEL_LAMP_NONE;
        if (lamp != PANEL_LAMP_NONE) {
            s_requests[idx].lamp = lamp;
            ok = true;
        }
    }
    xSemaphoreGive(s_mutex);

    if (!ok) return httpd_resp_send_err(req, HTTPD_400_BAD_REQUEST, "pedido invalido");
    httpd_resp_set_status(req, "202 Accepted");
    return httpd_resp_send(req, NULL, 0);
}

esp_err_t local_panel_start(void)
{
    if (s_server) return ESP_OK;
    if (!s_mutex) s_mutex = xSemaphoreCreateMutex();
    if (!s_mutex) return ESP_ERR_NO_MEM;

    httpd_config_t config = HTTPD_DEFAULT_CONFIG();
    config.stack_size = 6144;
    config.lru_purge_enable = true;
    esp_err_t err = httpd_start(&s_server, &config);
    if (err != ESP_OK) {
        s_server = NULL;
        ESP_LOGE(TAG, "Painel de emergência não abriu: %s", esp_err_to_name(err));
        return err;
    }
    const httpd_uri_t routes[] = {
        { .uri = "/", .method = HTTP_GET, .handler = page_handler },
        { .uri = "/status", .method = HTTP_GET, .handler = status_handler },
        { .uri = "/history", .method = HTTP_GET, .handler = history_handler },
        { .uri = "/action", .method = HTTP_POST, .handler = action_handler },
    };
    for (size_t i = 0; i < sizeof(routes) / sizeof(routes[0]); i++) {
        ESP_ERROR_CHECK(httpd_register_uri_handler(s_server, &routes[i]));
    }
    return ESP_OK;
}

void local_panel_stop(void)
{
    if (!s_server) return;
    httpd_stop(s_server); // espera o pedido em andamento terminar
    s_server = NULL;
    // um toque de última hora não pode virar rega na próxima queda
    memset(s_requests, 0, sizeof(s_requests));
    memset(s_watering, 0, sizeof(s_watering));
    s_clock_min = -1;
}

void local_panel_publish(const panel_plant_t *plants, size_t count, bool clock_ok)
{
    if (!s_mutex) return;
    if (count > HISTORY_MAX_PLANTS) count = HISTORY_MAX_PLANTS;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    memcpy(s_plants, plants, count * sizeof(plants[0]));
    s_count = count;
    s_clock_ok = clock_ok;
    xSemaphoreGive(s_mutex);
}

panel_request_t local_panel_take_request(size_t idx)
{
    panel_request_t request = { 0 };
    if (!s_mutex) return request;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    request = s_requests[idx];
    s_requests[idx] = (panel_request_t){ 0 };
    xSemaphoreGive(s_mutex);
    return request;
}

void local_panel_watering_done(size_t idx)
{
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_watering[idx] = false;
    xSemaphoreGive(s_mutex);
}

int local_panel_take_clock(void)
{
    if (!s_mutex) return -1;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    int minutes = s_clock_min;
    s_clock_min = -1;
    xSemaphoreGive(s_mutex);
    return minutes;
}
