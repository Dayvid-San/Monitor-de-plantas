#include "history.h"

#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

static history_sample_t s_samples[HISTORY_SIZE];
static size_t s_next;  // posição da próxima gravação
static size_t s_count;
static SemaphoreHandle_t s_mutex; // o servidor do painel lê de outra task

static history_sample_t *nth_oldest(size_t n)
{
    return &s_samples[(s_next + HISTORY_SIZE - s_count + n) % HISTORY_SIZE];
}

void history_init(void)
{
    s_mutex = xSemaphoreCreateMutex();
    configASSERT(s_mutex);
}

void history_add(const history_sample_t *sample)
{
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_samples[s_next] = *sample;
    s_next = (s_next + 1) % HISTORY_SIZE;
    if (s_count < HISTORY_SIZE) s_count++;
    xSemaphoreGive(s_mutex);
}

size_t history_unreported(history_sample_t *out, size_t max)
{
    size_t n = 0;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    for (size_t i = 0; i < s_count && n < max; i++) {
        if (!nth_oldest(i)->reported) out[n++] = *nth_oldest(i);
    }
    xSemaphoreGive(s_mutex);
    return n;
}

void history_mark_reported(uint32_t until_s)
{
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    for (size_t i = 0; i < s_count && nth_oldest(i)->taken_s <= until_s; i++) nth_oldest(i)->reported = true;
    xSemaphoreGive(s_mutex);
}

size_t history_soil(size_t plant_idx, int8_t *out, size_t max)
{
    size_t n = 0;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    for (size_t i = 0; i < s_count && n < max; i++) out[n++] = nth_oldest(i)->soil_pct[plant_idx];
    xSemaphoreGive(s_mutex);
    return n;
}
