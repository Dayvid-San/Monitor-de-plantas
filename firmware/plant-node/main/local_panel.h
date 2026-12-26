#pragma once
#include <stdbool.h>
#include <stddef.h>
#include "esp_err.h"

// Painel de emergência: página servida pelo próprio ESP32 quando o backend some.
// O servidor HTTP roda em outra task; ele só lê o que foi publicado e anota pedidos,
// e quem aciona relés continua sendo o laço principal.

typedef struct {
    int channel;
    char name[32];    // vazio se o dashboard nunca informou
    int moisture_pct; // -1 = sem leitura
    int moisture_min;
    int light_pct;    // -1 = sem leitura
    bool has_pump;
    bool has_lamp;
    bool lamp_on;
    bool lamp_by_hand; // ligada ou desligada por aqui
    bool water_lockout;
} panel_plant_t;

typedef enum { PANEL_LAMP_NONE, PANEL_LAMP_ON, PANEL_LAMP_OFF, PANEL_LAMP_AUTO } panel_lamp_t;

typedef struct {
    bool water;
    panel_lamp_t lamp;
} panel_request_t;

esp_err_t local_panel_start(void);
void local_panel_stop(void);

void local_panel_publish(const panel_plant_t *plants, size_t count, bool clock_ok);

// Retira o pedido pendente da planta. Se water vier true, chame local_panel_watering_done()
// ao terminar: até lá novos toques em "Regar" são ignorados.
panel_request_t local_panel_take_request(size_t idx);
void local_panel_watering_done(size_t idx);

// Minuto local (desde 1970) informado pelo celular quando o ESP32 está sem hora; -1 = nada novo.
int local_panel_take_clock(void);
