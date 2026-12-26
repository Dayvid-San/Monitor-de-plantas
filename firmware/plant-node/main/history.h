#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

// Últimas 48 h de leituras na RAM (uma a cada 10 min). Servem para o painel de emergência e para
// preencher o histórico do backend depois de uma queda. Perdem-se se o ESP32 ficar sem energia.
#define HISTORY_INTERVAL_SEC (10 * 60)
#define HISTORY_SIZE 288
#define HISTORY_MAX_PLANTS 16

typedef struct {
    uint32_t taken_s; // segundos desde o boot
    int8_t soil_pct[HISTORY_MAX_PLANTS];  // -1 = sem leitura
    int8_t light_pct[HISTORY_MAX_PLANTS];
    bool reported;    // o backend já recebeu a leitura deste momento
} history_sample_t;

void history_init(void);
void history_add(const history_sample_t *sample);

// Copia até max amostras ainda não enviadas, da mais antiga para a mais nova.
size_t history_unreported(history_sample_t *out, size_t max);
// Marca como enviadas as amostras até esse instante (inclusive).
void history_mark_reported(uint32_t until_s);

// Umidade de uma planta, da mais antiga para a mais nova. Pode ser chamada de outra task.
size_t history_soil(size_t plant_idx, int8_t *out, size_t max);
